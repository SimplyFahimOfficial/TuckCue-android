package dev.tuckcue.app

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.FetchRules
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.SourceClient
import dev.tuckcue.app.network.UrlRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/** A local server stands in for a public site; every other address is judged by the real rules. */
class SourceClientTest {
    private lateinit var server: HttpServer
    private val hits = ConcurrentHashMap<String, Int>()
    private val headers = ConcurrentHashMap<String, Map<String, String>>()
    private val pages = ConcurrentHashMap<String, (HttpExchange) -> Unit>()

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            hits.merge(path, 1, Int::plus)
            headers[path] = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() }
            (pages[path] ?: { it.sendResponseHeaders(404, -1) })(exchange)
            exchange.close()
        }
        server.start()
    }

    @After fun stop() = server.stop(0)

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

    private val testRules = FetchRules(
        parse = { it.toHttpUrlOrNull() },
        unsafe = { if (it.host == "127.0.0.1" && it.port == server.address.port) null else UrlRules.unsafe(it) },
        publicAddress = { it.isLoopbackAddress || UrlRules.isPublicAddress(it) },
    )

    private var gate = Gate.OPEN
    private fun client() = SourceClient({ gate }, testRules)

    private fun fetch(path: String, accept: Accept = Accept.HTML, manual: Boolean = false, allowed: () -> Boolean = { true }) =
        runBlocking { client().fetch(url(path), accept, manual) { allowed() } }

    private fun page(path: String, type: String = "text/html; charset=utf-8", status: Int = 200, body: ByteArray, extra: Map<String, String> = emptyMap()) {
        pages[path] = { exchange ->
            exchange.responseHeaders.add("Content-Type", type)
            extra.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
            exchange.sendResponseHeaders(status, body.size.toLong().coerceAtLeast(1))
            exchange.responseBody.write(body)
        }
    }

    private fun redirect(path: String, to: String) {
        pages[path] = { exchange ->
            exchange.responseHeaders.add("Location", to)
            exchange.responseHeaders.add("Set-Cookie", "session=1")
            exchange.sendResponseHeaders(302, -1)
        }
    }

    @Test
    fun fetchesWithoutCookiesCredentialsOrReferrer() {
        redirect("/start", "/end")
        page("/end", body = "<title>ok</title>".toByteArray())
        val result = fetch("/start") as Fetch.Ok
        assertEquals("<title>ok</title>", result.bytes.decodeToString())
        val sent = headers.getValue("/end")
        assertTrue(sent.keys.none { it in setOf("cookie", "authorization", "referer", "proxy-authorization") })
    }

    @Test
    fun redirectsAreBoundedAndEachHopIsChecked() {
        redirect("/loop", "/loop")
        assertTrue(fetch("/loop") is Fetch.Refused)
        assertEquals(SourceClient.MAX_REDIRECTS + 1, hits["/loop"])

        redirect("/private", "https://192.168.1.1/admin")
        assertTrue((fetch("/private") as Fetch.Refused).reason.contains("numeric"))
        redirect("/metadata", "http://169.254.169.254/latest")
        assertTrue(fetch("/metadata") is Fetch.Refused)
        redirect("/file", "file:///etc/passwd")
        assertTrue(fetch("/file") is Fetch.Refused)
        redirect("/signed", "/next?token=abc")
        page("/next", body = "secret".toByteArray())
        assertTrue(fetch("/signed") is Fetch.Refused)
        assertEquals(null, hits["/next"])
        // Asking for a link allows that link only, not a signed one the site sends it to.
        assertTrue(fetch("/signed", manual = true) is Fetch.Refused)
        assertEquals(null, hits["/next"])
        assertTrue(fetch("/next?token=abc", manual = true) is Fetch.Ok)

        redirect("/members", "/accounts/login/?next=/members")
        assertEquals(401, (fetch("/members") as Fetch.Status).code)
    }

    @Test
    fun aNameResolvingToAPrivateAddressIsNeverConnected() {
        val answers = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("93.184.215.14"), InetAddress.getByName("10.0.0.1"))
        }
        val result = runBlocking { SourceClient({ Gate.OPEN }, dns = answers).fetch("https://rebind.example.com/", Accept.HTML, false) { true } }
        assertTrue(result.toString(), (result as Fetch.Refused).reason.contains("private network"))
    }

    @Test
    fun theGateAndThePermissionAreAskedBeforeAnyRequest() {
        page("/page", body = "x".toByteArray())
        gate = Gate.OFFLINE_MODE
        assertEquals(Fetch.Closed(Gate.OFFLINE_MODE), fetch("/page"))
        gate = Gate.OPEN
        assertTrue(fetch("/page", allowed = { false }) is Fetch.Refused)
        assertEquals(null, hits["/page"])

        // Closing part way through a redirect chain stops the next hop.
        redirect("/hop", "/page")
        assertTrue(fetch("/hop", allowed = { hits["/hop"] == null }) is Fetch.Refused)
        assertEquals(1, hits["/hop"])
        assertEquals(null, hits["/page"])
    }

    @Test
    fun sizeTypeAndDecompressionAreLimited() {
        val large = ByteArray((3 shl 20) + 100) { 'a'.code.toByte() }
        page("/large", body = large)
        (fetch("/large") as Fetch.Ok).let {
            assertEquals(Accept.HTML.maxBytes, it.bytes.size)
            assertTrue(it.truncated)
        }
        page("/big.json", type = "application/json", body = ByteArray((256 shl 10) + 1) { '1'.code.toByte() })
        assertTrue(fetch("/big.json", Accept.JSON) is Fetch.Refused)

        // 64 MB of zeros in a small gzip body stops at the limit.
        val bomb = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { zip -> repeat(1024) { zip.write(ByteArray(1 shl 16)) } } }
        page("/bomb", body = bomb.toByteArray(), extra = mapOf("Content-Encoding" to "gzip"))
        (fetch("/bomb") as Fetch.Ok).let { assertTrue(it.truncated && it.bytes.size == Accept.HTML.maxBytes) }

        page("/doc.pdf", type = "application/pdf", body = "%PDF".toByteArray())
        assertEquals(Fetch.Unsupported("application/pdf"), fetch("/doc.pdf"))
        page("/busy", status = 429, body = "x".toByteArray(), extra = mapOf("Retry-After" to "120"))
        assertEquals(120L, (fetch("/busy") as Fetch.Status).retryAfterSeconds)
    }

    /** The item is made private, say, while the name is being resolved: nothing may then be requested. */
    @Test
    fun anApprovalWithdrawnWhileConnectingSendsNoRequest() {
        page("/page", body = "<title>x</title>".toByteArray())
        var allowed = true
        val rules = FetchRules(testRules.parse, { null }, { true })
        // The lookup runs after the first check and before the connection: a fixed point between the two.
        val dns = Dns { allowed = false; listOf(InetAddress.getByName("127.0.0.1")) }
        val address = "http://site.example.com:${server.address.port}/page"
        val result = runBlocking { SourceClient({ Gate.OPEN }, rules, dns).fetch(address, Accept.HTML, false) { allowed } }
        assertEquals(null, hits["/page"])
        assertTrue(result is Fetch.Failed)
    }

    @Test
    fun aGateClosedWhileConnectingSendsNoRequest() {
        page("/page", body = "<title>x</title>".toByteArray())
        var open = Gate.OPEN
        val rules = FetchRules(testRules.parse, { null }, { true })
        val dns = Dns { open = Gate.OFFLINE_MODE; listOf(InetAddress.getByName("127.0.0.1")) }
        val address = "http://site.example.com:${server.address.port}/page"
        val result = runBlocking { SourceClient({ open }, rules, dns).fetch(address, Accept.HTML, false) { true } }
        assertEquals(null, hits["/page"])
        assertEquals(Fetch.Closed(Gate.OFFLINE_MODE), result)
    }

    @Test
    fun cancellingStopsAHangingRequest() {
        val release = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        pages["/hang"] = { arrived.countDown(); release.await(20, TimeUnit.SECONDS) }
        runBlocking {
            val job = launch(Dispatchers.IO) { client().fetch(url("/hang"), Accept.HTML, false) { true } }
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            withTimeout(3_000) { job.cancelAndJoin() }
        }
        release.countDown()
    }

    @Test
    fun anUnreachableHostIsWorthRetrying() {
        val closed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = closed.address.port
        closed.stop(0)
        val rules = FetchRules({ it.toHttpUrlOrNull() }, { null }, { true })
        val result = runBlocking { SourceClient({ Gate.OPEN }, rules).fetch("http://127.0.0.1:$port/", Accept.HTML, false) { true } }
        assertTrue(result is Fetch.Failed)
    }

    @Test
    fun theExemptionForALinkAskedForDoesNotFollowItsRedirects() {
        redirect("/start", url("/reset-password?token=0123456789abcdef"))
        page("/reset-password", body = "<title>secret</title>".toByteArray())
        val result = fetch("/start", manual = true) as Fetch.Refused
        assertTrue(result.reason, "127.0.0.1" in result.reason)
        assertEquals(null, hits["/reset-password"])
    }
}
