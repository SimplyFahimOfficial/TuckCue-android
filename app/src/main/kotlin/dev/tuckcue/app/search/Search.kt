package dev.tuckcue.app.search

import androidx.room3.RoomRawQuery
import androidx.room3.useReaderConnection
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.TuckCueDatabase
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * Parsed search box input. Filters: `type:url`, `amount<1000`, `amount>500`, `date:2027-01-01`,
 * `before:2027-01-31`, `after:2027-01-01` (dates written in the item), `savedafter:`, `savedbefore:`,
 * `tag:home`, `is:favorite`, `is:archived`, `entry:movie`, `status:want`, `sort:newest|oldest|title`.
 * Everything else is a prefix-matched word.
 */
data class SearchQuery(
    val terms: List<String>,
    val kind: Kind? = null,
    val minAmount: Long? = null,
    val maxAmount: Long? = null,
    /** Amount filters compare one currency only; INR unless the value says otherwise (`amount<20usd`). */
    val currency: String = "INR",
    val fromDay: Long? = null,
    val toDay: Long? = null,
    val savedFromDay: Long? = null,
    val savedToDay: Long? = null,
    val tags: List<String> = emptyList(),
    val favorite: Boolean = false,
    /** Archived items are left out unless asked for. */
    val archived: Boolean = false,
    /** What the owner says the item is, and how far they are with it. */
    val entryType: EntryType? = null,
    val status: EntryStatus? = null,
    val sort: Sort = Sort.RELEVANCE,
    /** The terms, their other forms and spelling corrections actually searched, for highlighting. */
    val matched: List<String> = terms,
    /** The host of the saved link, "site:example.com"; subdomains count. */
    val site: String? = null,
    /** How well the results answer the words. */
    val match: Match = Match.ALL,
) {
    enum class Sort { RELEVANCE, NEWEST, OLDEST, TITLE }

    /** Every word; narrower words standing in for some; or only items with most of them. */
    enum class Match { ALL, RELATED, CLOSEST }

    /** False when there is nothing to search or filter by. */
    val isEmpty get() = terms.isEmpty() && copy(sort = Sort.RELEVANCE) == SearchQuery(emptyList())

    /** Human-readable filters so a misread filter is visible to the user. */
    fun describe(): String = listOfNotNull(
        kind?.let { "type ${it.name.lowercase()}" },
        minAmount?.let { "amount ≥ ${major(it)} $currency" },
        maxAmount?.let { "amount ≤ ${major(it)} $currency" },
        fromDay?.let { "date from ${LocalDate.ofEpochDay(it)}" },
        toDay?.let { "date to ${LocalDate.ofEpochDay(it)}" },
        savedFromDay?.let { "saved from ${LocalDate.ofEpochDay(it)}" },
        savedToDay?.let { "saved to ${LocalDate.ofEpochDay(it)}" },
        tags.takeIf { it.isNotEmpty() }?.joinToString(" ") { "#$it" },
        site?.let { "from $it" },
        "favourites".takeIf { favorite },
        "archived".takeIf { archived },
        entryType?.label?.lowercase(),
        status?.let { "status ${it.name.lowercase()}" },
        sort.takeIf { it != Sort.RELEVANCE }?.let { "${it.name.lowercase()} first" },
    ).joinToString(" · ")

    /** Minor units back to the exact value typed, without rounding: 1999 is 19.99, 50 is 0.5. */
    private fun major(minor: Long) =
        // Older stripTrailingZeros implementations keep the scale of zero ("0.00").
        if (minor == 0L) "0" else BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString()

    fun toSql(
        limit: Int,
        termGroups: List<List<String>> = terms.map { listOf(it) },
        folderId: Long? = null,
        collectionId: Long? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        /** Further conditions written by TuckCue itself, never from typed text, with their bound values. */
        extra: List<Pair<String, List<Any>>> = emptyList(),
        /** Only the ids, in no order, for weighing partial matches. */
        idsOnly: Boolean = false,
    ): RoomRawQuery {
        val where = mutableListOf("items.deletedAt IS NULL", "items.archivedAt IS ${if (archived) "NOT " else ""}NULL")
        val args = mutableListOf<Any>()
        if (termGroups.isNotEmpty()) {
            where += "search_doc MATCH ?"
            args += matchExpression(termGroups)
        }
        kind?.let { where += "items.kind = ?"; args += it.name }
        if (favorite) where += "items.favorite = 1"
        entryType?.let { where += "items.id IN (SELECT itemId FROM entries WHERE type = ?)"; args += it.name }
        status?.let { where += "items.id IN (SELECT itemId FROM entries WHERE status = ?)"; args += it.name }
        tags.forEach {
            // The wildcard characters are literal in a tag.
            where += "items.userTags LIKE ? ESCAPE '!'"
            args += "% " + it.replace("!", "!!").replace("%", "!%").replace("_", "!_") + " %"
        }
        fun startOf(day: Long) = LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()
        savedFromDay?.let { where += "items.createdAt >= ?"; args += startOf(it) }
        savedToDay?.let { where += "items.createdAt < ?"; args += startOf(it + 1) }
        // A folder includes its subfolders.
        folderId?.let {
            where += "items.folderId IN (WITH RECURSIVE tree(id) AS (SELECT ? UNION " +
                "SELECT folders.id FROM folders JOIN tree ON folders.parentId = tree.id) SELECT id FROM tree)"
            args += it
        }
        collectionId?.let {
            where += "items.id IN (SELECT itemId FROM memberships WHERE collectionId = ?)"
            args += it
        }
        site?.let {
            // The link's host: what follows "://" up to the next "/", "?" or "#".
            val rest = "substr(items.sourceUrl, instr(items.sourceUrl, '://') + 3)"
            val host = "lower(substr($rest, 1, min(instr($rest || '/', '/'), instr($rest || '?', '?'), instr($rest || '#', '#')) - 1))"
            where += "items.sourceUrl IS NOT NULL AND ($host = ? OR $host LIKE ?)"
            args += it
            args += "%.$it"
        }
        // Both ends of a range must hold for the same fact, or the same typed detail of an entry. The matching
        // ids are gathered once rather than looked up for every item.
        fun bounds(value: String, from: Long?, to: Long?) = buildList {
            from?.let { add("$value >= ?"); args += it }
            to?.let { add("$value <= ?"); args += it }
        }
        fun fact(type: String, from: Long?, to: Long?, currency: String?): String {
            val conditions = listOf("type = '$type'", "state != 'DISMISSED'") + bounds("value", from, to) +
                listOfNotNull(currency?.let { args += it; "currency = ?" })
            return "SELECT itemId FROM facts WHERE ${conditions.joinToString(" AND ")}"
        }
        fun entry(present: String, conditions: () -> List<String>) =
            "SELECT itemId FROM entries WHERE json_valid(entries.fields) AND $present AND ${conditions().joinToString(" AND ")}"
        if (minAmount != null || maxAmount != null) {
            // Each part binds its values as it is written, so the order here is the order in the SQL.
            val found = fact("AMOUNT", minAmount, maxAmount, currency)
            val price = field("price")
            val typed = entry("$price != ''") {
                bounds("CAST(round($price * 100) AS INTEGER)", minAmount, maxAmount) +
                    "upper(coalesce(nullif(${field("currency")}, ''), 'INR')) = ?".also { args += currency }
            }
            where += "items.id IN ($found UNION ALL $typed)"
        }
        if (fromDay != null || toDay != null) {
            val found = fact("DATE", fromDay, toDay, null)
            val typed = listOf("date", "paidOn").map { key ->
                val day = "CAST(julianday(${field(key)}) - 2440587.5 AS INTEGER)"
                entry("${field(key)} != ''") { bounds(day, fromDay, toDay) }
            }
            where += "items.id IN (${(listOf(found) + typed).joinToString(" UNION ALL ")})"
        }
        extra.forEach { (condition, values) ->
            where += condition
            args.addAll(values)
        }

        val from = if (termGroups.isEmpty()) "items" else "search_doc JOIN items ON items.id = search_doc.rowid"
        val order = when {
            idsOnly -> null
            sort == Sort.OLDEST -> "items.createdAt"
            sort == Sort.TITLE -> "items.title COLLATE NOCASE, items.createdAt DESC"
            sort == Sort.NEWEST || termGroups.isEmpty() -> "items.createdAt DESC"
            else -> "bm25(search_doc), items.createdAt DESC"
        }
        val condition = " WHERE ${where.joinToString(" AND ")}"
        val sql = if (order == null) "SELECT items.id FROM $from$condition" else "SELECT items.* FROM $from$condition ORDER BY $order LIMIT $limit"
        return RoomRawQuery(sql) { statement ->
            args.forEachIndexed { i, arg ->
                if (arg is Long) statement.bindLong(i + 1, arg) else statement.bindText(i + 1, arg as String)
            }
        }
    }

    private fun field(key: String) = "coalesce(json_extract(entries.fields, '$.$key'), '')"

    companion object {
        /** A filter typed into the search box. */
        val FILTER = Regex("(?i)^(type:|amount<|amount>|date:|before:|after:|savedafter:|savedbefore:|tag:|is:|entry:|status:|sort:|site:)(.+)$")

        /**
         * Quoting every term keeps user input from being read as FTS5 query syntax. Terms match as
         * prefixes, except whole-word synonyms and sound keys of three letters or fewer, which would also
         * find unrelated words ("book" and "bukhar").
         */
        fun matchExpression(termGroups: List<List<String>>): String = termGroups.joinToString(" AND ") { group ->
            group.joinToString(" OR ", "(", ")") {
                val word = it.removeSuffix(Multilingual.EXACT.toString())
                val prefix = word == it && !(word.startsWith(Multilingual.MARK) && word.length <= 4)
                "\"${word.replace("\"", "\"\"")}\"" + if (prefix) "*" else ""
            }
        }

        fun parse(input: String): SearchQuery {
            var query = SearchQuery(emptyList())
            val terms = mutableListOf<String>()
            for (token in LocalAnalyzer.normalize(input).split(Regex("\\s+")).filter { it.isNotBlank() }) {
                val filter = FILTER.find(token)
                val (name, value) = filter?.destructured ?: run {
                    // Split the way unicode61 does, so "e-mail" or "youtu.be" become separate prefixes.
                    terms += token.split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }
                    null
                } ?: continue
                val day = { try { LocalDate.parse(value).toEpochDay() } catch (_: DateTimeParseException) { null } }
                val money = Regex("(?i)^₹?(\\d+(?:\\.\\d{1,2})?)([a-z]{3})?$").find(value)
                val amount = { money?.groupValues?.get(1)?.toBigDecimalOrNull()?.movePointRight(2)?.toLong() }
                val code = money?.groupValues?.get(2)?.uppercase()?.ifEmpty { null } ?: query.currency
                val updated = when (name.lowercase()) {
                    "type:" -> Kind.entries.find { it.name.equals(value, true) }?.let { query.copy(kind = it) }
                    "amount<" -> amount()?.let { query.copy(maxAmount = it, currency = code) }
                    "amount>" -> amount()?.let { query.copy(minAmount = it, currency = code) }
                    "date:" -> day()?.let { query.copy(fromDay = it, toDay = it) }
                    "before:" -> day()?.let { query.copy(toDay = it) }
                    "savedafter:" -> day()?.let { query.copy(savedFromDay = it) }
                    "savedbefore:" -> day()?.let { query.copy(savedToDay = it) }
                    "tag:" -> query.copy(tags = query.tags + value.removePrefix("#").lowercase())
                    "site:" -> query.copy(site = value.lowercase().substringAfter("://").substringBefore('/').removePrefix("www."))
                    "is:" -> when (value.lowercase()) {
                        "favorite", "favourite" -> query.copy(favorite = true)
                        "archived" -> query.copy(archived = true)
                        else -> null
                    }
                    "entry:" -> EntryType.entries.find { it.name.equals(value, true) }?.let { query.copy(entryType = it) }
                    "status:" -> EntryStatus.entries.find { it.name.equals(value, true) }?.let { query.copy(status = it) }
                    "sort:" -> Sort.entries.find { it.name.equals(value, true) }?.let { query.copy(sort = it) }
                    else -> day()?.let { query.copy(fromDay = it) }
                }
                if (updated != null) query = updated else terms += value
            }
            return query.copy(terms = terms, matched = terms)
        }

        /** Damerau-Levenshtein (adjacent swaps) over code points, returning `max + 1` once exceeded. */
        fun editDistance(a: String, b: String, max: Int): Int {
            val s = a.codePoints().toArray()
            val t = b.codePoints().toArray()
            if (kotlin.math.abs(s.size - t.size) > max) return max + 1
            var twoBack = IntArray(t.size + 1)
            var previous = IntArray(t.size + 1) { it }
            var current = IntArray(t.size + 1)
            for (i in 1..s.size) {
                current[0] = i
                var best = i
                for (j in 1..t.size) {
                    var d = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (s[i - 1] == t[j - 1]) 0 else 1)
                    if (i > 1 && j > 1 && s[i - 1] == t[j - 2] && s[i - 2] == t[j - 1]) d = minOf(d, twoBack[j - 2] + 1)
                    current[j] = d
                    best = minOf(best, d)
                }
                if (best > max) return max + 1
                val spare = twoBack
                twoBack = previous
                previous = current
                current = spare
            }
            return previous[t.size]
        }
    }
}

/** What a search asks of the database, so its tiers can be tested without a device. */
interface SearchIndex {
    suspend fun items(query: RoomRawQuery): List<Item>
    suspend fun ids(query: RoomRawQuery): List<Long>
    suspend fun byIds(ids: List<Long>): List<Item>
    suspend fun size(): Int

    /** True if some item matches the full-text [expression]. */
    suspend fun present(expression: String): Boolean

    /** Indexed words of these lengths, without sound keys or anything with a digit. */
    suspend fun vocabulary(from: Int, to: Int): List<String>
}

private class DatabaseIndex(private val db: TuckCueDatabase) : SearchIndex {
    override suspend fun items(query: RoomRawQuery) = db.items().search(query)
    override suspend fun ids(query: RoomRawQuery) = db.items().ids(query)
    override suspend fun byIds(ids: List<Long>) = ids.chunked(900).flatMap { db.items().byIds(it) }
    override suspend fun size() = db.items().indexed()

    override suspend fun present(expression: String): Boolean = db.useReaderConnection { connection ->
        connection.usePrepared("SELECT 1 FROM search_doc WHERE search_doc MATCH ? LIMIT 1") {
            it.bindText(1, expression)
            it.step()
        }
    }

    override suspend fun vocabulary(from: Int, to: Int): List<String> = db.useReaderConnection { connection ->
        // Terms containing digits are codes and amounts, not spellings worth correcting towards.
        // Sound keys are not words anyone typed.
        val sql = "SELECT term FROM search_vocab WHERE length(term) BETWEEN ? AND ? AND term NOT GLOB '*[0-9]*' " +
            "AND term NOT GLOB '${Multilingual.MARK}*'"
        connection.usePrepared(sql) { statement ->
            statement.bindLong(1, from.toLong())
            statement.bindLong(2, to.toLong())
            buildList { while (statement.step()) add(statement.getText(0)) }
        }
    }
}

class Search(private val index: SearchIndex) {
    constructor(db: TuckCueDatabase) : this(DatabaseIndex(db))

    suspend fun run(
        input: String,
        limit: Int,
        folderId: Long? = null,
        collectionId: Long? = null,
        literal: Boolean = false,
    ): Pair<SearchQuery, List<Item>> = run(SearchQuery.parse(input), limit, folderId, collectionId, literal = literal)

    /**
     * Items with every word, in any of its forms or translations, come first; then those where a narrower
     * word stands in. Only when there are none are spelling corrections tried, and after that items with
     * most of the words. [literal] keeps to the words themselves, for matching and counting.
     */
    suspend fun run(
        query: SearchQuery,
        limit: Int,
        folderId: Long? = null,
        collectionId: Long? = null,
        extra: List<Pair<String, List<Any>>> = emptyList(),
        literal: Boolean = false,
    ): Pair<SearchQuery, List<Item>> {
        fun sql(groups: List<List<String>>) = query.toSql(limit, groups, folderId, collectionId, extra = extra)
        if (query.terms.isEmpty()) return query to index.items(sql(emptyList()))
        var groups = if (literal) query.terms.map { Group(it, Multilingual.expand(it)) } else QueryPlan.of(query.terms)
        // A phrase nothing says is searched for word by word.
        if (!literal) {
            groups = groups.flatMap { group ->
                if (' ' in group.typed && !present(group.all)) group.typed.split(' ').map(QueryPlan::word) else listOf(group)
            }
        }
        var required = if (literal) groups else QueryPlan.required(groups)
        val found = LinkedHashMap<Long, Item>()
        val tiers = HashMap<Long, SearchQuery.Match>()
        suspend fun add(match: SearchQuery.Match, terms: List<List<String>>) {
            index.items(sql(terms)).forEach { if (found.putIfAbsent(it.id, it) == null) tiers[it.id] = match }
        }
        suspend fun everyWord() {
            // Another order than best match has no tiers, so everything is asked for at once.
            if (query.sort == SearchQuery.Sort.RELEVANCE) add(SearchQuery.Match.ALL, required.map { it.direct })
            if (found.size < limit && (query.sort != SearchQuery.Sort.RELEVANCE || required.any { it.related.isNotEmpty() })) {
                val tier = if (query.sort == SearchQuery.Sort.RELEVANCE) SearchQuery.Match.RELATED else SearchQuery.Match.ALL
                add(tier, required.map { it.all })
            }
        }
        everyWord()
        if (found.isEmpty()) {
            val corrected = required.map {
                if (' ' in it.typed || present(it.all)) it else it.copy(direct = (it.direct + corrections(it.typed)).distinct())
            }
            if (corrected != required) {
                required = corrected
                everyWord()
            }
        }
        if (found.isEmpty() && !literal && required.size > 1) {
            val hits = required.map { index.ids(query.toSql(limit, listOf(it.all), folderId, collectionId, extra = extra, idsOnly = true)).toSet() }
            val closest = Ranker.closest(hits, index.size()).take(limit)
            val rows = index.byIds(closest).associateBy { it.id }
            closest.forEach { id -> rows[id]?.let { found[id] = it; tiers[id] = SearchQuery.Match.CLOSEST } }
        }
        var results = found.values.toList()
        if (!literal && query.sort == SearchQuery.Sort.RELEVANCE) {
            results = results.map { it to Ranker.titleHits(it.title + " " + it.userTags, groups) }
                .sortedWith(compareBy<Pair<Item, Int>> { tiers[it.first.id] }.thenByDescending { it.second })
                .map { it.first }
        }
        val used = required + (groups.filter { it.light })
        val related = query.sort != SearchQuery.Sort.RELEVANCE || tiers.values.any { it != SearchQuery.Match.ALL }
        val matched = used.flatMap { if (related) it.all else it.direct }.distinct()
        // Said to be closest or related only when nothing better came with it.
        val match = tiers.values.minOrNull() ?: SearchQuery.Match.ALL
        return query.copy(matched = matched, match = match) to results.take(limit)
    }

    /** True if some item says any of [terms]. */
    private suspend fun present(terms: List<String>): Boolean = index.present(SearchQuery.matchExpression(listOf(terms)))

    private suspend fun corrections(typed: String): List<String> {
        // Terms in the index are lower case.
        val term = typed.lowercase()
        val length = term.codePointCount(0, term.length)
        if (length < 3 || term.all { it.isDigit() }) return listOf(term)
        val max = if (length > 5) 2 else 1
        val candidates = index.vocabulary(length - max, length + max)
            .map { SearchQuery.editDistance(term, it, max) to it }.filter { it.first <= max }
            .sortedBy { it.first }.take(5).map { it.second }
        return listOf(term) + candidates
    }
}
