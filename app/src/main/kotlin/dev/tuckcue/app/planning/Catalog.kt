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
    /** Running time in whole minutes, for a film whose record gives one. */
    val runtime: String = "",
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
    // Wikidata matches anything by name, so more are asked for than are shown.
    private const val MAX_MATCHES = 10

    // Wikidata "instance of" (P31) classes; films and series are kept apart.
    private val FILMS = setOf(
        "Q11424", "Q202866", "Q24862", "Q93204", "Q506240", "Q226730", "Q29168811", "Q20650540", "Q229390",
    )
    private val SERIES = setOf("Q5398426", "Q1259759", "Q63952888", "Q581714", "Q526877", "Q117467246")
    private val ENTITY = Regex("Q\\d{1,12}")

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
                "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&limit=$MAX_MATCHES&search=$words"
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
                    val about = text(row["description"])
                    Candidate(
                        title = text(row["label"]),
                        creator = BY.find(about)?.groupValues?.get(1)?.trim().orEmpty(),
                        year = YEAR.find(about)?.value.orEmpty(),
                        about = about,
                        url = if (ENTITY.matches(id)) "https://www.wikidata.org/wiki/$id" else "",
                    )
                }
            }.takeIf { it.title.isNotEmpty() }
        }.take(if (catalog == Catalog.WIKIDATA) MAX_MATCHES else MAX_RESULTS).toList()
    }

    // The description is the catalog's own sentence, such as "2010 film directed by A. Person".
    private val YEAR = Regex("\\b(?:18|19|20)\\d\\d\\b")
    // Not a bare "by": "based on the novel by X" names the novelist.
    private val BY = Regex("\\b(?:directed|created) by ([^,;()]+)$")

    private fun claimsUrl(id: String, property: String) =
        "https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&property=$property&entity=$id"

    /** The statements of one property. Null if the reply is unreadable. */
    private fun claims(bytes: ByteArray, property: String): List<JsonObject>? {
        if (bytes.size > Accept.JSON.maxBytes) return null
        val root = runCatching { Json.parseToJsonElement(bytes.decodeToString()) }.getOrNull() as? JsonObject ?: return null
        val claims = root["claims"] as? JsonObject ?: return null
        return (claims[property] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
    }

    private fun value(claim: JsonObject): JsonObject? =
        ((claim["mainsnak"] as? JsonObject)?.get("datavalue") as? JsonObject)?.get("value") as? JsonObject

    /** The classes an entity is an instance of. */
    private fun classes(bytes: ByteArray): Set<String>? =
        claims(bytes, "P31")?.mapNotNull { claim -> text(value(claim)?.get("id")).takeIf(ENTITY::matches) }?.toSet()

    /** The preferred running time (P2047) given in minutes (Q7727), or "". Other units are not converted. */
    private fun minutes(bytes: ByteArray): String = claims(bytes, "P2047").orEmpty()
        .filter { text(it["rank"]) != "deprecated" }
        .sortedByDescending { text(it["rank"]) == "preferred" }
        .firstNotNullOfOrNull { claim ->
            value(claim)?.takeIf { text(it["unit"]).endsWith("/Q7727") }
                ?.let { text(it["amount"]).removePrefix("+") }?.takeIf { Regex("[1-9]\\d{0,3}").matches(it) }
        }.orEmpty()

    private fun text(value: JsonElement?, string: Boolean = true): String =
        (value as? JsonPrimitive)?.takeIf { it.isString == string }?.content?.let { clean(it) }.orEmpty()

    // Control and direction characters are dropped, so a result cannot disguise itself. Joiners stay:
    // Indian scripts need them.
    private fun clean(value: String, max: Int = MAX_FIELD): String =
        value.replace(Regex("\\s+"), " ").replace(Regex("[\\p{Cc}\u200E\u200F\u202A-\u202E\u2066-\u2069]"), "").trim().take(max)

    private class Stopped(val failure: Lookup.Failed) : Exception()

    /**
     * For Wikidata, each match is then asked what it is an instance of, and only films are kept for a film
     * and only series for a series. Kept films are then asked their running time, which is left blank if
     * that fails. Only the catalog's own identifiers are sent in those requests.
     */
    suspend fun search(
        fetcher: Fetcher,
        catalog: Catalog,
        query: String,
        type: EntryType = EntryType.MOVIE,
        allowed: suspend () -> Boolean,
    ): Lookup {
        if (query(query).isEmpty()) return Lookup.Failed("Type what to search for.")
        suspend fun <T> get(url: String, read: (ByteArray) -> T?): T =
            when (val result = fetcher.fetch(url, Accept.JSON, manual = false, allowed = allowed)) {
                is Fetch.Ok -> read(result.bytes) ?: throw Stopped(Lookup.Failed("${catalog.label} sent an unreadable reply."))
                else -> throw Stopped(failure(catalog, result))
            }
        return try {
            val found = get(url(catalog, query)) { parse(catalog, it) }
            if (catalog != Catalog.WIKIDATA) return Lookup.Found(found)
            val wanted = if (type == EntryType.SERIES) SERIES else FILMS
            val kept = mutableListOf<Candidate>()
            for (candidate in found) {
                if (kept.size == MAX_RESULTS) break
                val id = candidate.url.substringAfterLast('/').takeIf(ENTITY::matches) ?: continue
                if (get(claimsUrl(id, "P31"), ::classes).any { it in wanted }) kept += candidate
            }
            if (type != EntryType.MOVIE) return Lookup.Found(kept)
            Lookup.Found(
                kept.map {
                    val url = claimsUrl(it.url.substringAfterLast('/'), "P2047")
                    val reply = fetcher.fetch(url, Accept.JSON, manual = false, allowed = allowed) as? Fetch.Ok
                    it.copy(runtime = reply?.let { ok -> minutes(ok.bytes) }.orEmpty())
                },
            )
        } catch (e: Stopped) {
            e.failure
        }
    }

    private fun failure(catalog: Catalog, result: Fetch): Lookup.Failed =
        when (result) {
            is Fetch.Ok -> Lookup.Failed("${catalog.label} sent an unreadable reply.")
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

    /**
     * [search] for one item: the words were confirmed for it as private as it is now, so trashing it,
     * deleting it or changing its privacy stops a request that has not started.
     */
    suspend fun searchFor(
        repository: Repository, settings: OnlineSettings, fetcher: Fetcher, itemId: Long, catalog: Catalog, query: String,
        type: EntryType = EntryType.MOVIE,
    ): Lookup {
        val confirmed = repository.items.get(itemId)?.let { repository.privacyToSend(it) }
        return search(fetcher, catalog, query, type) {
            repository.db.withWriteTransaction {
                settings.mode != NetworkMode.OFFLINE && repository.items.get(itemId)?.let {
                    it.deletedAt == null && repository.privacyToSend(it) == confirmed
                } == true
            }
        }
    }

    /** Only details still blank are filled; what the owner typed stays. */
    fun fill(fields: Map<String, String>, candidate: Candidate): Map<String, String> {
        val offered = mapOf(
            "creator" to candidate.creator, "year" to candidate.year, "runtime" to candidate.runtime,
            "about" to candidate.about, "url" to candidate.url,
        )
        return fields + offered.filter { (key, value) -> value.isNotEmpty() && fields[key].isNullOrBlank() }
    }
}
