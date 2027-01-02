package dev.tuckcue.app.network

import dev.tuckcue.app.analysis.GateClosedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

enum class Accept(val header: String, val maxBytes: Int, val types: Regex) {
    HTML("text/html,application/xhtml+xml", 3 shl 20, Regex("text/html|application/xhtml\\+xml")),
    JSON("application/json", 256 shl 10, Regex("application/json|text/json")),
    IMAGE("image/jpeg,image/png,image/webp", 4 shl 20, Regex("image/(jpeg|png|webp|gif)")),
}

sealed interface Fetch {
    class Ok(val url: String, val bytes: ByteArray, val charset: String?, val truncated: Boolean) : Fetch
    data class Status(val code: Int, val url: String, val retryAfterSeconds: Long? = null) : Fetch

    /** Refused by TuckCue's own rules; asking again gives the same answer. */
    data class Refused(val reason: String) : Fetch

    /** The network gate is closed; the request was not sent. */
    data class Closed(val gate: Gate) : Fetch
    data class Unsupported(val contentType: String) : Fetch

    /** Could not be reached; worth another try. */
    data class Failed(val reason: String) : Fetch
}

fun interface Fetcher {
    /** [manual] is the owner asking for this link, which allows it, not its redirects, to be signed or private-looking. */
    suspend fun fetch(url: String, accept: Accept, manual: Boolean, allowed: suspend () -> Boolean): Fetch
}

/** What the client will request. Only tests change these, to let a local server stand in for a public host. */
class FetchRules(
    val parse: (String) -> HttpUrl? = UrlRules::parse,
    val unsafe: (HttpUrl) -> String? = UrlRules::unsafe,
    val publicAddress: (InetAddress) -> Boolean = UrlRules::isPublicAddress,
)

/**
 * Fetches public pages and images, and nothing else. No cookies, credentials or referrer are sent.
 * Redirects are followed here, so each hop is checked again; every address a name resolves to must be
 * public, checked by the client's own lookup so the checked address is the one connected to.
 */
class SourceClient(
    private val gate: (Purpose) -> Gate,
    private val rules: FetchRules = FetchRules(),
    dns: Dns = Dns.SYSTEM,
) : Fetcher {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        // A proxy would resolve names itself, out of reach of the address check.
        .proxy(Proxy.NO_PROXY)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = dns.lookup(hostname)
                if (addresses.isEmpty() || !addresses.all(rules.publicAddress)) {
                    throw PrivateAddressException(hostname)
                }
                return addresses
            }
        })
        // Runs for every attempt and hop, once connected and before anything is written.
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val purpose = request.tag(Purpose::class.java)!!
            fun open() = gate(purpose).let { if (it != Gate.OPEN) throw GateClosedException(it) }
            try {
                runBlocking {
                    request.tag(SendCheck::class.java)!!.send { begin ->
                        open()
                        if (begin()) chain.proceed(request) else null
                    }
                }
            } catch (e: RuntimeException) {
                // Anything but an IOException would crash OkHttp's thread.
                throw IOException("The send check failed (${e.javaClass.simpleName})")
            }
        }
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    override suspend fun fetch(url: String, accept: Accept, manual: Boolean, allowed: suspend () -> Boolean): Fetch {
        var target: HttpUrl = rules.parse(url) ?: return Fetch.Refused("This is not a web link.")
        val purpose = when (accept) {
            Accept.HTML -> Purpose.PAGE
            Accept.JSON -> Purpose.METADATA
            Accept.IMAGE -> Purpose.IMAGE
        }
        repeat(MAX_REDIRECTS + 1) { hop ->
            rules.unsafe(target)?.let { return Fetch.Refused(it) }
            // The owner asked for the link they saved, not for wherever the site sends it.
            if (UrlRules.sensitive(target)) {
                if (hop > 0) return Fetch.Refused("The site redirected to a signed or private link at ${target.host}, so it was not fetched.")
                if (!manual) return Fetch.Refused("This looks like a signed or private link. Use Retrieve on the item if you want it fetched.")
            }
            val open = gate(purpose)
            if (open != Gate.OPEN) return Fetch.Closed(open)
            if (!allowed()) return Fetch.Refused("No longer allowed to fetch this item.")
            val request = Request.Builder().url(target)
                .tag(Purpose::class.java, purpose)
                .tag(SendCheck::class.java, SendCheck(allowed))
                .header("User-Agent", USER_AGENT)
                .header("Accept", accept.header)
                .build()
            val step = try {
                send(request, accept)
            } catch (e: GateClosedException) {
                return Fetch.Closed(e.gate)
            } catch (e: WithdrawnException) {
                return Fetch.Failed("Stopped before anything was sent.")
            } catch (e: PrivateAddressException) {
                return Fetch.Refused("The address is on a private network, so it was not fetched.")
            } catch (e: IOException) {
                // Type only: messages can contain the link.
                return Fetch.Failed("Could not reach the site (${e.javaClass.simpleName}).")
            }
            when (step) {
                is Step.Done -> return step.result
                is Step.Redirect -> {
                    val next = target.resolve(step.location) ?: return Fetch.Refused("The site redirected to an unreadable address.")
                    // A downgrade to clear text is upgraded again rather than followed.
                    target = rules.parse(next.toString()) ?: return Fetch.Refused("The site redirected to an unreadable address.")
                    if (LOGIN.containsMatchIn(target.encodedPath)) return Fetch.Status(401, target.toString())
                }
            }
        }
        return Fetch.Refused("The site redirected too many times.")
    }

    private sealed interface Step {
        class Done(val result: Fetch) : Step
        class Redirect(val location: String) : Step
    }

    private suspend fun send(request: Request, accept: Accept): Step = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    // The body is read here, off the caller's thread; cancelling the call ends the read.
                    continuation.resumeWith(runCatching { response.use { read(it, accept) } })
                }
            },
        )
    }

    private fun read(response: Response, accept: Accept): Step {
        val url = response.request.url.toString()
        val location = response.header("Location")
        if (response.code in 300..399 && location != null) return Step.Redirect(location)
        if (!response.isSuccessful) {
            return Step.Done(Fetch.Status(response.code, url, response.header("Retry-After")?.toLongOrNull()))
        }
        val type = response.body.contentType()
        val name = type?.let { "${it.type}/${it.subtype}" }?.lowercase().orEmpty()
        if (!accept.types.matches(name)) return Step.Done(Fetch.Unsupported(name.take(80).ifEmpty { "unknown" }))
        // The source decompresses as it is read, so the limit bounds the decompressed size too.
        val source = response.body.source()
        source.request(accept.maxBytes + 1L)
        val truncated = source.buffer.size > accept.maxBytes
        // Half a page still has its title; half a picture or JSON document is useless.
        if (truncated && accept != Accept.HTML) return Step.Done(Fetch.Refused("The response is too large."))
        val bytes = source.buffer.readByteArray(minOf(source.buffer.size, accept.maxBytes.toLong()))
        return Step.Done(Fetch.Ok(url, bytes, type?.charset()?.name(), truncated))
    }

    private class PrivateAddressException(host: String) : UnknownHostException(host)

    companion object {
        const val MAX_REDIRECTS = 5
        private const val USER_AGENT = "TuckCue/0.4 (personal link preview)"
        private val LOGIN = Regex("(?i)/(accounts/)?(login|log-in|signin|sign-in|authwall|checkpoint)(/|$)")
    }
}
