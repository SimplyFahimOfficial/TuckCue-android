package dev.tuckcue.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.HttpTransport
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Connection
import dev.tuckcue.app.network.Credentials
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Vault
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

const val PROSE = "This synthetic paragraph is long enough to count as article text for the offline reader. "
const val SYNTHETIC_KEY = "gsk_synthetic_key_0123456789abcdef"
val SYNTHETIC_ACCOUNT = "0".repeat(32)

fun html(title: String, body: String = PROSE.repeat(4), head: String = "") =
    "<html><head><title>$title</title>$head</head><body><article><p>$body</p></article></body></html>"

fun page(url: String, markup: String) = Fetch.Ok(url, markup.toByteArray(), "utf-8", false)

fun picture(): ByteArray = ByteArrayOutputStream().also { out ->
    Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
}.toByteArray()

class FakeFetcher : Fetcher {
    val pages = mutableMapOf<String, Fetch>()
    val requested = mutableListOf<String>()
    /** Every request made, with whether it was let past the sensitive-link check. */
    val manualFlags = mutableMapOf<String, Boolean>()
    var during: suspend (String) -> Unit = {}
    /** Runs where the real client is still connecting, between its two checks. */
    var connecting: suspend (String) -> Unit = {}

    override suspend fun fetch(url: String, accept: Accept, manual: Boolean, allowed: suspend () -> Boolean): Fetch {
        if (!allowed()) return Fetch.Refused("No longer allowed to fetch this item.")
        connecting(url)
        if (!allowed()) return Fetch.Failed("Stopped before anything was sent.")
        synchronized(requested) {
            requested += url
            manualFlags[url] = manual
        }
        during(url)
        return pages[url] ?: Fetch.Status(404, url)
    }
}

/** A mocked provider. Nothing here is evidence of live API behaviour. */
class FakeTransport : HttpTransport {
    val bodies = mutableListOf<String>()
    val replies = ArrayDeque<HttpReply>()
    var during: suspend () -> Unit = {}
    /** Runs where a real transport is still connecting: after every check made before the call. */
    var connecting: suspend () -> Unit = {}
    /** Media requests, which are sent as bytes: where each went and what it carried. */
    val uploads = mutableListOf<Pair<String, ByteArray>>()
    val mediaReplies = ArrayDeque<HttpReply>()

    override suspend fun post(url: String, apiKey: String, body: String): HttpReply {
        connecting()
        transmit { bodies += body }
        during()
        return replies.removeFirstOrNull() ?: reply()
    }

    override suspend fun post(url: String, apiKey: String, body: ByteArray, contentType: String): HttpReply {
        connecting()
        transmit { uploads += url to body }
        during()
        return mediaReplies.removeFirstOrNull() ?: HttpReply(500, "")
    }

    /** As the real transport does: the sender's check is the last thing before anything leaves. */
    private suspend fun transmit(record: () -> Unit) {
        checkNotNull(currentCoroutineContext()[SendCheck]).send { begin -> if (begin()) record() else null }
    }

    /** The text that was actually sent in request [index]. */
    fun sent(index: Int = bodies.lastIndex): String =
        JSONObject(JSONObject(bodies[index]).getJSONArray("messages").getJSONObject(1).getString("content")).getString("content")
}

fun reply(vararg facts: JSONObject, title: String = "Suggested title", summary: String = "A synthetic summary."): HttpReply {
    val content = JSONObject()
        .put("version", 2).put("title", title).put("shortSummary", summary).put("detailedSummary", JSONObject.NULL)
        .put("language", "en").put("category", "article").put("tags", JSONArray(listOf("synthetic")))
        .put("facts", JSONArray(facts.toList())).put("unresolved", JSONArray())
    val body = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content.toString()))))
        .put("usage", JSONObject().put("prompt_tokens", 200).put("completion_tokens", 100))
    return HttpReply(200, body.toString())
}

fun fact(type: String, text: String, quote: String): JSONObject = JSONObject()
    .put("type", type).put("text", text).put("quote", quote)
    .put("value", JSONObject.NULL).put("currency", JSONObject.NULL).put("date", JSONObject.NULL).put("time", JSONObject.NULL)

/** An isolated library with its own settings, keys and a fake network. */
class OnlineFixture(val library: TestLibrary = TestLibrary()) : AutoCloseable {
    private val id = UUID.randomUUID().toString().take(8)
    private val prefsName = "online-test-$id"
    val settings = OnlineSettings(targetContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE))
    val credentialDir = File(library.vaultDir.parentFile, "credentials")
    val credentials = Credentials(Vault(credentialDir, alias = "tuckcue.test.provider.$id"))
    /** Called whenever the network gate is read, to act between a check and the write after it. */
    var onConnection: (() -> Unit)? = null
    var connection = Connection.UNMETERED
    var time = System.currentTimeMillis()
    val fetcher = FakeFetcher()
    val transport = FakeTransport()
    val repository get() = library.repository
    lateinit var online: Online
        private set

    init {
        restart()
    }

    /** What a new process has: the same database, settings and keys, and nothing in memory. */
    fun restart() {
        online = Online(
            targetContext, repository, settings, credentials, fetcher, transport, { onConnection?.invoke(); connection }, schedule = false, now = { time },
        )
    }

    val importer
        get() = Importer(
            targetContext, repository, {}, now = { time }, publicLink = { settings.publicLinks && !UrlRules.sensitive(it) },
            linkSaved = { online.retriever.captured(it) },
        )

    fun cloud(mode: NetworkMode = NetworkMode.CLOUD) {
        settings.mode = mode
        settings.provider = ProviderId.GROQ
        check(credentials.put(ProviderId.GROQ, "", SYNTHETIC_KEY) == null)
    }

    /** Allows automatic analysis of public pages from now on. */
    fun consent() {
        cloud()
        settings.publicLinks = true
        settings.allowAutomatic(ProviderId.GROQ, time - 1)
    }

    /** Saves a link and lets the grace periods for fetching and sending pass. */
    suspend fun link(url: String): Item {
        val saved = importer.saveText(url).item.id
        time += AiQueue.AUTOMATIC_DELAY + 1
        return repository.items.get(saved)!!
    }

    suspend fun item(id: Long) = repository.items.get(id)!!

    suspend fun source(id: Long) = repository.online.source(id)

    suspend fun job(id: Long) = repository.online.job(id)

    suspend fun result(id: Long) = repository.online.result(id)

    suspend fun titles(query: String) = repository.search(query).second.map { it.title }

    suspend fun setPrivacy(id: Long, privacy: Privacy) {
        repository.choosePrivacy(id, privacy)
        repository.writePrivacy(id)
    }

    override fun close() {
        targetContext.deleteSharedPreferences(prefsName)
        library.close()
    }
}
