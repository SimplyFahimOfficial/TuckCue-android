package dev.tuckcue.app.planning

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Repository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder

enum class Catalog(val label: String, val host: String) {
    OPEN_LIBRARY("Open Library", "openlibrary.org"),
    WIKIDATA("Wikidata", "www.wikidata.org"),
}

data class Candidate(
    val title: String,
    val creator: String = "",
    val year: String = "",
    /** The catalog's one-line description. */
    val about: String = "",
    val url: String = "",
)

sealed interface Lookup {
    data class Found(val candidates: List<Candidate>) : Lookup
    data class Failed(val reason: String) : Lookup
}

/** An optional public catalog search, sent only when the owner confirms the words. */
object Catalogs {
    private const val MAX_QUERY = 200
    private const val MAX_FIELD = 200
    private const val MAX_RESULTS = 5

    fun of(type: EntryType): Catalog? = when (type) {
        EntryType.BOOK -> Catalog.OPEN_LIBRARY
        EntryType.MOVIE, EntryType.SERIES -> Catalog.WIKIDATA
        else -> null
    }

    /** The words exactly as they will be sent. */
    fun query(text: String): String = clean(text, MAX_QUERY)

    fun url(catalog: Catalog, query: String): String {
        val words = URLEncoder.encode(query(query), "UTF-8")
        return when (catalog) {
            Catalog.OPEN_LIBRARY ->
                "https://openlibrary.org/search.json?q=$words&limit=$MAX_RESULTS&fields=key,title,author_name,first_publish_year"
            Catalog.WIKIDATA ->
                "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&limit=$MAX_RESULTS&search=$words"
        }
    }

    /** The response is untrusted: wrong types are skipped and text is cut short. Null if unreadable. */
    fun parse(catalog: Catalog, bytes: ByteArray): List<Candidate>? {
        if (bytes.size > Accept.JSON.maxBytes) return null
        // Also catches the stack overflow a deeply nested document can cause.
        val root = runCatching { Json.parseToJsonElement(bytes.decodeToString()) }.getOrNull() as? JsonObject ?: return null
        val rows = root[if (catalog == Catalog.OPEN_LIBRARY) "docs" else "search"] as? JsonArray ?: return null
        return rows.asSequence().filterIsInstance<JsonObject>().mapNotNull { row ->
            when (catalog) {
                Catalog.OPEN_LIBRARY -> {
                    val key = text(row["key"])
                    Candidate(
                        title = text(row["title"]),
                        creator = clean((row["author_name"] as? JsonArray)?.take(3)?.map(::text)?.filter { it.isNotEmpty() }?.joinToString().orEmpty()),
                        year = text(row["first_publish_year"], string = false).takeIf { Regex("\\d{1,4}").matches(it) }.orEmpty(),
                        url = if (Regex("/works/OL\\d{1,12}W").matches(key)) "https://openlibrary.org$key" else "",
                    )
                }
                Catalog.WIKIDATA -> {
                    val id = text(row["id"])
                    Candidate(
                        title = text(row["label"]),
                        about = text(row["description"]),
                        url = if (Regex("Q\\d{1,12}").matches(id)) "https://www.wikidata.org/wiki/$id" else "",
                    )
                }
            }.takeIf { it.title.isNotEmpty() }
        }.take(MAX_RESULTS).toList()
    }

    private fun text(value: JsonElement?, string: Boolean = true): String =
        (value as? JsonPrimitive)?.takeIf { it.isString == string }?.content?.let { clean(it) }.orEmpty()

    // Control and direction characters are dropped, so a result cannot disguise itself. Joiners stay:
    // Indian scripts need them.
    private fun clean(value: String, max: Int = MAX_FIELD): String =
        value.replace(Regex("\\s+"), " ").replace(Regex("[\\p{Cc}\u200E\u200F\u202A-\u202E\u2066-\u2069]"), "").trim().take(max)

    suspend fun search(fetcher: Fetcher, catalog: Catalog, query: String, allowed: suspend () -> Boolean): Lookup {
        if (query(query).isEmpty()) return Lookup.Failed("Type what to search for.")
        return when (val result = fetcher.fetch(url(catalog, query), Accept.JSON, manual = false, allowed = allowed)) {
            is Fetch.Ok -> parse(catalog, result.bytes)?.let(Lookup::Found) ?: Lookup.Failed("${catalog.label} sent an unreadable reply.")
            is Fetch.Status -> Lookup.Failed("${catalog.label} answered with error ${result.code}. Try later or type the details.")
            is Fetch.Refused -> Lookup.Failed(result.reason)
            is Fetch.Closed -> Lookup.Failed(
                when (result.gate) {
                    Gate.OFFLINE_MODE -> "Offline mode: nothing was sent."
                    Gate.METERED -> "Waiting for Wi-Fi is on, so nothing was sent."
                    else -> "No network, so nothing was sent."
                },
            )
            is Fetch.Unsupported -> Lookup.Failed("${catalog.label} sent an unexpected kind of reply.")
            is Fetch.Failed -> Lookup.Failed(result.reason)
        }
    }

    /**
     * [search] for one item: the words were confirmed for it as private as it is now, so trashing it,
     * deleting it or changing its privacy stops a request that has not started.
     */
    suspend fun searchFor(
        repository: Repository, settings: OnlineSettings, fetcher: Fetcher, itemId: Long, catalog: Catalog, query: String,
    ): Lookup {
        val confirmed = repository.items.get(itemId)?.let { repository.privacyToSend(it) }
        return search(fetcher, catalog, query) {
            repository.db.withWriteTransaction {
                settings.mode != NetworkMode.OFFLINE && repository.items.get(itemId)?.let {
                    it.deletedAt == null && repository.privacyToSend(it) == confirmed
                } == true
            }
        }
    }

    /** Only details still blank are filled; what the owner typed stays. */
    fun fill(fields: Map<String, String>, candidate: Candidate): Map<String, String> {
        val offered = mapOf("creator" to candidate.creator, "year" to candidate.year, "about" to candidate.about, "url" to candidate.url)
        return fields + offered.filter { (key, value) -> value.isNotEmpty() && fields[key].isNullOrBlank() }
    }
}
