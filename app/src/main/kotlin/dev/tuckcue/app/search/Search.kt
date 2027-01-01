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
    /** The terms and their spelling corrections actually searched, for highlighting. */
    val matched: List<String> = terms,
) {
    enum class Sort { RELEVANCE, NEWEST, OLDEST, TITLE }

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
        // Both ends of a range must hold for the same fact.
        fun range(type: String, from: Long?, to: Long?, currency: String?) {
            if (from == null && to == null) return
            val conditions = mutableListOf("facts.itemId = items.id", "type = '$type'", "state != 'DISMISSED'")
            from?.let { conditions += "value >= ?"; args += it }
            to?.let { conditions += "value <= ?"; args += it }
            currency?.let { conditions += "currency = ?"; args += it }
            where += "EXISTS(SELECT 1 FROM facts WHERE ${conditions.joinToString(" AND ")})"
        }
        range("AMOUNT", minAmount, maxAmount, currency)
        range("DATE", fromDay, toDay, null)
        extra.forEach { (condition, values) ->
            where += condition
            args.addAll(values)
        }

        val from = if (termGroups.isEmpty()) "items" else "search_doc JOIN items ON items.id = search_doc.rowid"
        val order = when {
            sort == Sort.OLDEST -> "items.createdAt"
            sort == Sort.TITLE -> "items.title COLLATE NOCASE, items.createdAt DESC"
            sort == Sort.NEWEST || termGroups.isEmpty() -> "items.createdAt DESC"
            else -> "bm25(search_doc), items.createdAt DESC"
        }
        val condition = " WHERE ${where.joinToString(" AND ")}"
        return RoomRawQuery("SELECT items.* FROM $from$condition ORDER BY $order LIMIT $limit") { statement ->
            args.forEachIndexed { i, arg ->
                if (arg is Long) statement.bindLong(i + 1, arg) else statement.bindText(i + 1, arg as String)
            }
        }
    }

    companion object {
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
                val filter = Regex("(?i)^(type:|amount<|amount>|date:|before:|after:|savedafter:|savedbefore:|tag:|is:|entry:|status:|sort:)(.+)$")
                    .find(token)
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

class Search(private val db: TuckCueDatabase) {
    /**
     * Exact-prefix search first; only when it finds nothing, retry with close terms from the index for
     * the words that match nothing on their own.
     */
    suspend fun run(input: String, limit: Int, folderId: Long? = null, collectionId: Long? = null): Pair<SearchQuery, List<Item>> =
        run(SearchQuery.parse(input), limit, folderId, collectionId)

    suspend fun run(
        query: SearchQuery,
        limit: Int,
        folderId: Long? = null,
        collectionId: Long? = null,
        extra: List<Pair<String, List<Any>>> = emptyList(),
    ): Pair<SearchQuery, List<Item>> {
        fun sql(groups: List<List<String>>) = query.toSql(limit, groups, folderId, collectionId, extra = extra)
        val groups = query.terms.map(Multilingual::expand)
        val expanded = query.copy(matched = groups.flatten())
        val exact = db.items().search(sql(groups))
        if (exact.isNotEmpty() || query.terms.isEmpty()) return expanded to exact
        val corrected = query.terms.mapIndexed { i, term ->
            if (groups[i].any { known(it) }) groups[i] else (groups[i] + corrections(term)).distinct()
        }
        if (corrected == groups) return expanded to exact
        return query.copy(matched = corrected.flatten()) to db.items().search(sql(corrected))
    }

    /** True if some indexed term starts with [typed]. */
    private suspend fun known(typed: String): Boolean = db.useReaderConnection { connection ->
        val word = typed.removeSuffix(Multilingual.EXACT.toString()).lowercase()
        connection.usePrepared("SELECT 1 FROM search_vocab WHERE term >= ? AND term < ? LIMIT 1") {
            it.bindText(1, word)
            it.bindText(2, word + "\uFFFF")
            it.step()
        }
    }

    private suspend fun corrections(typed: String): List<String> {
        // Terms in the index are lower case.
        val term = typed.lowercase()
        val length = term.codePointCount(0, term.length)
        if (length < 3 || term.all { it.isDigit() }) return listOf(term)
        val max = if (length > 5) 2 else 1
        val candidates = db.useReaderConnection { connection ->
            // Terms containing digits are codes and amounts, not spellings worth correcting towards.
            // Sound keys are not words anyone typed.
            val sql = "SELECT term FROM search_vocab WHERE length(term) BETWEEN ? AND ? AND term NOT GLOB '*[0-9]*' " +
                "AND term NOT GLOB '${Multilingual.MARK}*'"
            connection.usePrepared(sql) { statement ->
                statement.bindLong(1, (length - max).toLong())
                statement.bindLong(2, (length + max).toLong())
                val matches = mutableListOf<Pair<Int, String>>()
                while (statement.step()) {
                    val candidate = statement.getText(0)
                    val distance = SearchQuery.editDistance(term, candidate, max)
                    if (distance <= max) matches += distance to candidate
                }
                matches.sortedBy { it.first }.take(5).map { it.second }
            }
        }
        return listOf(term) + candidates
    }
}
