package dev.tuckcue.app.analysis

import dev.tuckcue.app.extract.LocalAnalyzer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime

/** One extracted detail and the words of the sent content that support it. */
@Serializable
data class AiFact(
    val type: String,
    val text: String,
    val value: String? = null,
    val currency: String? = null,
    /** yyyy-MM-dd, only when the quoted words state it. */
    val date: String? = null,
    val time: String? = null,
    val quote: String,
)

@Serializable
data class AiExtraction(
    val title: String? = null,
    val shortSummary: String? = null,
    val detailedSummary: String? = null,
    val language: String? = null,
    val category: String? = null,
    val tags: List<String> = emptyList(),
    val facts: List<AiFact> = emptyList(),
    val unresolved: List<String> = emptyList(),
    /** Facts left out because their words were not in what was sent. */
    val dropped: Int = 0,
)

class InvalidResponseException(reason: String) : Exception(reason)

/**
 * Model output is untrusted data. A reply with the wrong shape, types or lengths is rejected whole. A
 * fact whose quoted words, name or number are not in the content is left out, so every fact shown can
 * be traced to what was actually sent. A description stating a number or currency its quote does not,
 * or a task worded with more than its quote says, is replaced by the quote.
 */
object ResponseValidator {
    const val SCHEMA_VERSION = 2
    val FACT_TYPES = listOf(
        "keypoint", "person", "place", "organization", "date", "deadline", "amount", "product", "task", "reminder",
        "ingredient", "step",
    )
    val CATEGORIES = listOf("article", "recipe", "video", "product", "event", "reference", "message", "receipt", "note", "other")

    /** Types that tell the owner something to do or know, so a word or two of quote cannot support them. */
    private val ASSERTS = setOf("keypoint", "deadline", "task", "reminder", "step")
    private const val MIN_QUOTE = 6
    /** Their description becomes a task or reminder as it stands. */
    private val TASKS = setOf("task", "reminder")

    /** Names that must appear in the content as written, not only be supported by a quote. */
    private val NAMED = setOf("person", "place", "organization")

    /**
     * [strict] is for replies to a request that carried the schema: every key present, none extra.
     * A prompt-only provider is never told that, so it may leave out null keys or add others.
     */
    fun validate(reply: String, content: String, strict: Boolean = false): AiExtraction = try {
        parse(reply, content, strict)
    } catch (e: InvalidResponseException) {
        throw e
    } catch (e: Exception) {
        // Parser messages can quote the response, so they are not propagated.
        throw InvalidResponseException("Response is not the expected JSON (${e.javaClass.simpleName})")
    }

    private fun parse(reply: String, content: String, strict: Boolean): AiExtraction {
        fun JsonObject.keys(expected: Set<String>, what: String) = require(!strict || keys == expected, "$what fields")
        require(reply.length <= 60_000, "response too large")
        val json = reply.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val root = Json.parseToJsonElement(json) as? JsonObject ?: fail("not an object")
        root.keys(
            setOf("version", "title", "shortSummary", "detailedSummary", "language", "category", "tags", "facts", "unresolved"),
            "response",
        )
        // A number 2, not "2", 2.0 or true.
        val version = root["version"] as? JsonPrimitive
        require(version != null && !version.isString && version !is JsonNull && version.content == "$SCHEMA_VERSION", "unsupported version")

        val source = normalize(content)
        val tokens = NUMERIC_TOKEN.findAll(source).toList()
        var dropped = 0
        val facts = root.list("facts", 80).mapNotNull { element ->
            val o = element as? JsonObject ?: fail("fact")
            o.keys(setOf("type", "text", "value", "currency", "date", "time", "quote"), "fact")
            val type = o.text("type", 20)!!
            require(type in FACT_TYPES, "unknown fact type")
            val text = o.text("text", 500)!!
            require(text.isNotBlank(), "fact text")
            val value = o.text("value", 40, optional = true)?.takeIf { it.isNotBlank() }
            val number = value?.let {
                it.replace(",", "").toBigDecimalOrNull()?.takeIf { n -> n.signum() >= 0 && n.precision() <= 18 } ?: fail("value")
            }
            val currency = o.text("currency", 3, optional = true)
            require(currency == null || currency.matches(Regex("[A-Z]{3}")), "currency")
            val date = o.text("date", 10, optional = true)?.let { day ->
                val parsed = LocalDate.parse(day)
                require(parsed.year in 1900..2200, "date")
                parsed
            }
            val time = o.text("time", 5, optional = true)?.let { LocalTime.parse(it) }
            val quote = o.text("quote", 600)!!
            val quoted = normalize(quote)
            val written = if (quoted.length >= 2) occurrences(source, tokens, quoted) else null
            val traceable = written != null &&
                (type !in ASSERTS || quoted.count { it != ' ' } >= MIN_QUOTE) &&
                (type !in NAMED || normalize(text) in source) &&
                (number == null || written.any { stated(source, it)?.compareTo(number) == 0 })
            if (!traceable) {
                dropped++
                null
            } else {
                // A date the quoted words do not spell out in full (say "Friday") was worked out, so it is not kept.
                val stated = date?.takeIf { it in statedDates(quoted) }
                val faithful = saysNoMore(normalize(text), quoted) && (type !in TASKS || words(quoted).containsAll(words(normalize(text))))
                val shown = if (type in NAMED || faithful) text else quote.take(500)
                val money = currency?.takeIf { it in currencies(quoted) || Regex("(?<!\\p{L})${it.lowercase()}(?!\\p{L})") in quoted }
                val clock = time?.takeIf { it in statedTimes(quoted) }
                AiFact(type, shown.trim(), number?.toPlainString(), money, stated?.toString(), clock?.toString(), quote.trim())
            }
        }
        val category = root.text("category", 30, optional = true)?.lowercase()
        return AiExtraction(
            title = root.text("title", 200, optional = true)?.ifBlank { null },
            shortSummary = root.text("shortSummary", 600, optional = true)?.ifBlank { null },
            detailedSummary = root.text("detailedSummary", 4_000, optional = true)?.ifBlank { null },
            language = root.text("language", 35, optional = true)?.takeIf { it.matches(Regex("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})*")) },
            category = category?.takeIf { it in CATEGORIES },
            tags = root.strings("tags", 12, 40),
            facts = facts,
            unresolved = root.strings("unresolved", 20, 300),
            dropped = dropped,
        )
    }

    /** Case, width, quote marks, dashes and spacing do not make a quotation a different one. */
    fun normalize(text: String): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        val out = StringBuilder(folded.length)
        var space = false
        for (char in folded) {
            val mapped = when (char) {
                '‘', '’', 'ʼ' -> '\''
                '“', '”', '„' -> '"'
                '–', '—', '−', '‐', '‑' -> '-'
                else -> Character.digit(char, 10).let { if (it >= 0) '0' + it else char }
            }
            if (mapped.isWhitespace()) {
                space = out.isNotEmpty()
            } else {
                if (space) out.append(' ')
                space = false
                out.append(mapped)
            }
        }
        return out.toString()
    }

    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private const val MONTH = "(january|february|march|april|may|june|july|august|september|sept|october|november|december|" +
        "jan|feb|mar|apr|jun|jul|aug|sep|oct|nov|dec)\\.?"
    private val ISO = Regex("(?<!\\d)(\\d{4})[/.-](\\d{1,2})[/.-](\\d{1,2})(?!\\d)")
    private val NUMERIC = Regex("(?<!\\d)(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4})(?!\\d)")
    private val DAY_MONTH = Regex("(?<!\\d)(\\d{1,2})(?:st|nd|rd|th)?(?:\\s+day)?[\\s-]+(?:of\\s+)?$MONTH[\\s,-]*(\\d{4})(?!\\d)")
    private val MONTH_DAY = Regex("\\b$MONTH[\\s-]+(\\d{1,2})(?:st|nd|rd|th)?[\\s,]*(\\d{4})(?!\\d)")

    /**
     * Every date the words state with day, month and year. A numeric date is read day/month, or month/day
     * only when the second part cannot be a month. shortcut: English month names and numeric forms only; dates written in Hindi or Bengali
     * words are dropped, add their month names when the source text needs them.
     */
    fun statedDates(normalized: String): Set<LocalDate> {
        val found = HashSet<LocalDate>()
        fun add(year: String, month: Int, day: String) {
            runCatching { LocalDate.of(year.toInt(), month, day.toInt()) }.getOrNull()?.let(found::add)
        }
        fun month(name: String) = MONTHS.indexOf(name.take(3)) + 1
        ISO.findAll(normalized).forEach { add(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3]) }
        NUMERIC.findAll(normalized).forEach {
            val (a, b, year) = it.destructured
            // Day first, as on the phone; month first only when it cannot be read that way.
            add(year, b.toInt(), a)
            if (b.toInt() > 12) add(year, a.toInt(), b)
        }
        DAY_MONTH.findAll(normalized).forEach { add(it.groupValues[3], month(it.groupValues[2]), it.groupValues[1]) }
        MONTH_DAY.findAll(normalized).forEach { add(it.groupValues[3], month(it.groupValues[1]), it.groupValues[2]) }
        return found
    }

    private val CLOCK = Regex(
        "(?<![\\d:.])(\\d{1,2})(?:[:.]([0-5]\\d))? ?([ap])\\.?m(?!\\p{L})" +
            "|(?<![\\d:.])([01]?\\d|2[0-3]):([0-5]\\d)(?![\\d:]| ?[ap]\\.?m)",
    )

    /**
     * The times of day the words state. shortcut: clock figures, noon and midnight only; "5 बजे" does not
     * say morning or evening and is dropped, add such forms when the source text needs them.
     */
    private fun statedTimes(normalized: String): Set<LocalTime> {
        val found = HashSet<LocalTime>()
        CLOCK.findAll(normalized).forEach {
            val (h12, minute, half, h24, minute24) = it.destructured
            if (h24.isNotEmpty()) {
                found += LocalTime.of(h24.toInt(), minute24.toInt())
            } else if (h12.toInt() in 1..12) {
                found += LocalTime.of(h12.toInt() % 12 + if (half == "p") 12 else 0, minute.ifEmpty { "0" }.toInt())
            }
        }
        if (Regex("\\bnoon\\b").containsMatchIn(normalized)) found += LocalTime.NOON
        if (Regex("\\bmidnight\\b").containsMatchIn(normalized)) found += LocalTime.MIDNIGHT
        return found
    }

    private val FILLER = setOf("a", "an", "the", "to", "of", "for", "on", "in", "at", "by", "and", "your", "my", "please")

    /** The words that carry a claim; a plural is the same word. */
    private fun words(normalized: String): Set<String> = normalized.split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
        .filter { it.isNotEmpty() && it !in FILLER }.mapTo(HashSet()) { it.removeSuffix("s") }

    /**
     * A number as written, with whatever is attached to it: grouping and decimal marks, fractions,
     * ratios, and space-separated thousands such as "1 500".
     */
    private val NUMERIC_TOKEN = Regex(
        "(?<![\\d.,'/:\u2044])\\d{1,3}(?: \\d{3}(?!\\d))+(?:[.,'/:\u2044]\\d+)*|(?:(?<![\\d\\p{L}])\\.)?\\d+(?:[.,'/:\u2044]\\d+)*",
    )

    /** The ways a whole number is written. Anything else, such as "12,50" or "1/2", states no value. */
    private val WRITTEN_NUMBER = Regex(
        "(?:\\d+|\\d{1,3}(?:,\\d{3})+|\\d{1,2}(?:,\\d{2})*,\\d{3}|\\d{1,3}(?:'\\d{3})+|\\d{1,3}(?: \\d{3})+)(?:\\.\\d+)?|\\.\\d+",
    )

    /**
     * Where [quoted] stands in [source] without cutting a number in two, so "5 January" from
     * "15 January", "500" from "1,500" and "50" from "50.99" do not count. Returns the numbers written
     * there, or null if it never stands whole.
     */
    private fun occurrences(source: String, tokens: List<MatchResult>, quoted: String): List<MatchResult>? {
        var found: MutableList<MatchResult>? = null
        var at = source.indexOf(quoted)
        while (at >= 0) {
            val end = at + quoted.length
            val touched = tokens.filter { it.range.first < end && it.range.last >= at }
            if (touched.all { it.range.first >= at && it.range.last < end }) {
                (found ?: mutableListOf<MatchResult>().also { found = it }) += touched
            }
            at = source.indexOf(quoted, at + 1)
        }
        return found
    }

    private fun value(written: String): BigDecimal? =
        written.takeIf(WRITTEN_NUMBER::matches)?.filterNot { it == ',' || it == '\'' || it == ' ' }?.toBigDecimalOrNull()

    /** A scale word after a number, or after the range it starts: "5 lakh", "5-10 lakh". */
    private val SCALED = Regex("(?: ?(?:-|to) ?(\\d+(?:\\.\\d+)?))?( ?(?:${LocalAnalyzer.SCALE_WORDS})|l)(?![\\p{L}\\p{M}])")
    private val MONEY_BEFORE = Regex("(?:₹|৳|(?<!\\p{L})(?:rs\\.?|inr)) ?$")

    /** The number [token] of [text] states, scale word included; null if it states none. */
    private fun stated(text: String, token: MatchResult): BigDecimal? {
        val number = value(token.value) ?: return null
        val scale = SCALED.matchAt(text, token.range.last + 1) ?: return number
        val (upper, word) = scale.destructured
        // "500 to 1 lakh" is not a range of lakhs.
        if (upper.isNotEmpty() && upper.toBigDecimal() <= number) return number
        // A bare "l" is litres; after money it is lakh.
        if (word == "l" && !MONEY_BEFORE.containsMatchIn(text.substring(0, token.range.first).takeLast(8))) return number
        return number * LocalAnalyzer.multiplier(word, number, text).toBigDecimal()
    }

    /** Marks of money, each with the codes it can stand for. */
    private val CURRENCIES = listOf(
        "₹|(?<!\\p{L})rs(?!\\p{L})|\\brupees?\\b|रुपये|रुपए|रु\\." to setOf("INR", "PKR", "LKR", "NPR"),
        "(?<!\\p{L})inr(?!\\p{L})" to setOf("INR"),
        "টাকা" to setOf("INR", "BDT"),
        "৳|(?<!\\p{L})bdt(?!\\p{L})|\\btaka\\b" to setOf("BDT"),
        "\\$|\\bdollars?\\b" to setOf("USD", "AUD", "CAD", "NZD", "SGD", "HKD"),
        "(?<!\\p{L})usd(?!\\p{L})" to setOf("USD"),
        "€|(?<!\\p{L})eur(?!\\p{L})|\\beuros?\\b" to setOf("EUR"),
        "£|(?<!\\p{L})gbp(?!\\p{L})" to setOf("GBP"),
        "¥" to setOf("JPY", "CNY"),
    ).map { (pattern, codes) -> Regex(pattern) to codes }

    private fun currencies(normalized: String): Set<String> = CURRENCIES.filter { it.first in normalized }.flatMapTo(HashSet()) { it.second }

    /** True if [text] states no number or currency that [quoted] does not; both normalised. */
    private fun saysNoMore(text: String, quoted: String): Boolean {
        val written = NUMERIC_TOKEN.findAll(quoted).toList()
        val dates = statedDates(quoted)
        // A date written another way is the same date.
        val values = written.mapNotNull { stated(quoted, it) } + dates.flatMap { listOf(it.dayOfMonth, it.year) }.map(Int::toBigDecimal)
        val rest = listOf(ISO, NUMERIC).fold(text) { left, form ->
            form.replace(left) { if (statedDates(it.value).let { day -> day.isNotEmpty() && dates.containsAll(day) }) " " else it.value }
        }
        val numbers = NUMERIC_TOKEN.findAll(rest).all { match ->
            val number = stated(rest, match)
            if (number == null) written.any { it.value == match.value } else values.any { it.compareTo(number) == 0 }
        }
        val quotedMoney = currencies(quoted)
        return numbers && CURRENCIES.all { (mark, codes) -> mark !in text || codes.any { it in quotedMoney } }
    }

    /** A string, or null or absent where [optional]: the prompt-only provider may leave out null keys. */
    private fun JsonObject.text(key: String, max: Int, optional: Boolean = false): String? {
        val value: JsonElement? = this[key]
        if (value == null || value is JsonNull) return if (optional) null else fail("missing $key")
        val primitive = value as? JsonPrimitive ?: fail(key)
        require(primitive.isString && primitive.content.length <= max, key)
        return primitive.content
    }

    private fun JsonObject.list(key: String, max: Int): JsonArray {
        val array = this[key] as? JsonArray ?: fail("missing $key")
        require(array.size <= max, "too many $key")
        return array
    }

    private fun JsonObject.strings(key: String, max: Int, length: Int): List<String> = list(key, max).map { element ->
        val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail(key)
        require(value.length <= length, key)
        value.trim()
    }.filter { it.isNotEmpty() }

    private fun require(condition: Boolean, reason: String) {
        if (!condition) fail(reason)
    }

    private fun fail(reason: String): Nothing = throw InvalidResponseException("Invalid response: $reason")
}
