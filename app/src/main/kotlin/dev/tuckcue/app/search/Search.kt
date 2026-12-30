package dev.tuckcue.app.search

import androidx.room3.RoomRawQuery
import androidx.room3.useReaderConnection
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.TuckCueDatabase
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Parsed search box input. Filters: `type:url`, `amount<1000`, `amount>500`, `date:2027-01-01`,
 * `before:2027-01-31`, `after:2027-01-01`. Everything else is a prefix-matched word.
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
) {
    /** Human-readable filters so a misread filter is visible to the user. */
    fun describe(): String = listOfNotNull(
        kind?.let { "type ${it.name.lowercase()}" },
        minAmount?.let { "amount ≥ ${major(it)} $currency" },
        maxAmount?.let { "amount ≤ ${major(it)} $currency" },
        fromDay?.let { "date from ${LocalDate.ofEpochDay(it)}" },
        toDay?.let { "date to ${LocalDate.ofEpochDay(it)}" },
    ).joinToString(" · ")

    /** Minor units back to the exact value typed, without rounding: 1999 is 19.99, 50 is 0.5. */
    private fun major(minor: Long) =
        // Older stripTrailingZeros implementations keep the scale of zero ("0.00").
        if (minor == 0L) "0" else BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString()

    fun toSql(limit: Int, termGroups: List<List<String>> = terms.map { listOf(it) }): RoomRawQuery {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (termGroups.isNotEmpty()) {
            where += "search_doc MATCH ?"
            args += matchExpression(termGroups)
        }
        kind?.let { where += "items.kind = ?"; args += it.name }
        // Both ends of a range must hold for the same fact.
        fun range(type: String, from: Long?, to: Long?, currency: String?) {
            if (from == null && to == null) return
            val conditions = mutableListOf("facts.itemId = items.id", "type = '$type'")
            from?.let { conditions += "value >= ?"; args += it }
            to?.let { conditions += "value <= ?"; args += it }
            currency?.let { conditions += "currency = ?"; args += it }
            where += "EXISTS(SELECT 1 FROM facts WHERE ${conditions.joinToString(" AND ")})"
        }
        range("AMOUNT", minAmount, maxAmount, currency)
        range("DATE", fromDay, toDay, null)

        val from = if (termGroups.isEmpty()) "items" else "search_doc JOIN items ON items.id = search_doc.rowid"
        val order = if (termGroups.isEmpty()) "items.createdAt DESC" else "bm25(search_doc), items.createdAt DESC"
        val condition = if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ")}"
        return RoomRawQuery("SELECT items.* FROM $from$condition ORDER BY $order LIMIT $limit") { statement ->
            args.forEachIndexed { i, arg ->
                if (arg is Long) statement.bindLong(i + 1, arg) else statement.bindText(i + 1, arg as String)
            }
        }
    }

    companion object {
        /** Quoting every term keeps user input from being read as FTS5 query syntax. */
        fun matchExpression(termGroups: List<List<String>>): String = termGroups.joinToString(" AND ") { group ->
            group.joinToString(" OR ", "(", ")") { "\"${it.replace("\"", "\"\"")}\"*" }
        }

        fun parse(input: String): SearchQuery {
            var query = SearchQuery(emptyList())
            val terms = mutableListOf<String>()
            for (token in LocalAnalyzer.normalize(input).split(Regex("\\s+")).filter { it.isNotBlank() }) {
                val filter = Regex("(?i)^(type:|amount<|amount>|date:|before:|after:)(.+)$").find(token)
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
                    else -> day()?.let { query.copy(fromDay = it) }
                }
                if (updated != null) query = updated else terms += value
            }
            return query.copy(terms = terms)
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
    /** Exact-prefix search first; only when it finds nothing, retry with close terms from the index. */
    suspend fun run(input: String, limit: Int): Pair<SearchQuery, List<Item>> {
        val query = SearchQuery.parse(input)
        val exact = db.items().search(query.toSql(limit))
        if (exact.isNotEmpty() || query.terms.isEmpty()) return query to exact
        val corrected = query.terms.map { corrections(it) }
        if (corrected.all { it.size == 1 }) return query to exact
        return query to db.items().search(query.toSql(limit, corrected))
    }

    private suspend fun corrections(typed: String): List<String> {
        // Terms in the index are lower case.
        val term = typed.lowercase()
        val length = term.codePointCount(0, term.length)
        if (length < 3 || term.all { it.isDigit() }) return listOf(term)
        val max = if (length > 5) 2 else 1
        val candidates = db.useReaderConnection { connection ->
            // Terms containing digits are codes and amounts, not spellings worth correcting towards.
            val sql = "SELECT term FROM search_vocab WHERE length(term) BETWEEN ? AND ? AND term NOT GLOB '*[0-9]*'"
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
