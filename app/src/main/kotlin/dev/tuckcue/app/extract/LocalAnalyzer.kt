package dev.tuckcue.app.extract

import java.math.BigDecimal
import java.text.Normalizer
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

data class DateHit(val date: LocalDate?, val dateText: String, val note: String? = null)

data class AmountHit(val minor: Long, val currency: String, val quote: String)

/** A suggestion only. Nothing is scheduled until the owner confirms it. */
data class ActionHit(val text: String, val due: DateHit?, val time: LocalTime?)

data class LocalAnalysis(val dates: List<DateHit>, val amounts: List<AmountHit>, val actions: List<ActionHit>)

/** Rule-based date, amount and action detection. No network, no model. */
object LocalAnalyzer {

    /** Shared by indexing and querying so both sides tokenise the same way. */
    fun normalize(text: String): String {
        val composed = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val out = StringBuilder(composed.length)
        for (c in composed) {
            when {
                // Zero-width joiners and soft hyphens would split Indic and English words in the index.
                c == '\u200C' || c == '\u200D' || c == '\u00AD' || c == '\uFEFF' -> Unit
                c.code > 127 && Character.isDigit(c) -> out.append(Character.digit(c, 10))
                else -> out.append(c)
            }
        }
        // Only digit-grouping commas, western or Indian: "5,2027" and "12,50" are left alone.
        return out.replace(Regex("(?<=\\d),(?=(?:\\d{2},)*\\d{3}(?!\\d))"), "")
    }

    fun analyze(text: String, reference: LocalDate?): LocalAnalysis {
        val dates = mutableListOf<DateHit>()
        val amounts = mutableListOf<AmountHit>()
        val actions = mutableListOf<ActionHit>()
        for (sentence in sentences(text)) {
            val clean = normalize(sentence)
            val found = dates(clean, reference)
            dates += found
            amounts += amounts(clean, sentence)
            if (ACTION.containsMatchIn(clean) && !SETTLED.containsMatchIn(clean)) {
                actions += ActionHit(sentence.trim().trimEnd('.', '!', '।').take(200), found.firstOrNull(), time(clean))
            }
        }
        return LocalAnalysis(dates, amounts, actions)
    }

    // A period after these does not end a sentence: "Jan. 5", "Rs. 500".
    private const val ABBREVIATIONS = "rs|no|dr|mr|mrs|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec"

    private fun sentences(text: String) =
        text.split(Regex("(?i)(?<!\\b(?:$ABBREVIATIONS)\\.)(?<=[.!?।॥])\\s+|\\n+")).filter { it.isNotBlank() }

    private val ACTION = Regex(
        "(?i)\\b(buy|pay|submit|register|call|email|send|book|renew|finish|complete|attend|return|collect|bring|apply|order|due|deadline)\\b" +
            "|खरीद|जमा|भेज|কিন|জমা|পাঠা",
    )
    private val SETTLED = Regex("(?i)\\b(already|paid|submitted|completed|done|cancelled)\\b")

    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private val ISO = Regex("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b")
    private val NUMERIC = Regex("\\b(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4}|\\d{2})\\b")
    private const val YEAR = "(?:(?:,\\s*|\\s+|-)(\\d{4})(?!\\d))?"
    private val DAY_MONTH = Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th)?(?:\\s+of\\s+|\\s+|-)($MONTHS)\\b\\.?$YEAR")
    private val MONTH_DAY = Regex("(?i)\\b($MONTHS)\\b\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b$YEAR")

    private fun dates(sentence: String, reference: LocalDate?): List<DateHit> {
        val hits = mutableListOf<DateHit>()
        val taken = mutableListOf<IntRange>()
        fun add(match: MatchResult, hit: () -> DateHit) {
            if (taken.none { match.range.first <= it.last && it.first <= match.range.last }) {
                taken += match.range
                hits += hit()
            }
        }
        ISO.findAll(sentence).forEach { m ->
            val (y, mo, d) = m.destructured
            add(m) { DateHit(dateOrNull(y.toInt(), mo.toInt(), d.toInt()), m.value) }
        }
        NUMERIC.findAll(sentence).forEach { m ->
            val (d, mo, y) = m.destructured
            val year = y.toInt().let { if (it < 100) 2000 + it else it }
            // Day-first is the convention in India; flag values that also read month-first.
            val ambiguous = d.toInt() <= 12 && mo.toInt() <= 12 && d != mo
            add(m) {
                DateHit(dateOrNull(year, mo.toInt(), d.toInt()), m.value, if (ambiguous) "read as day/month, check it" else null)
            }
        }
        fun named(m: MatchResult, day: String, month: String, year: String) = add(m) {
            val mo = MONTH_PREFIXES.indexOf(month.take(3).lowercase()) + 1
            when {
                year.isNotEmpty() -> DateHit(dateOrNull(year.toInt(), mo, day.toInt()), m.value)
                reference == null -> DateHit(null, m.value, "year unknown")
                else -> {
                    val next = dateOrNull(reference.year, mo, day.toInt())?.takeIf { it >= reference }
                        ?: dateOrNull(reference.year + 1, mo, day.toInt())
                    DateHit(next, m.value, "year assumed")
                }
            }
        }
        DAY_MONTH.findAll(sentence).forEach { named(it, it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        MONTH_DAY.findAll(sentence).forEach { named(it, it.groupValues[2], it.groupValues[1], it.groupValues[3]) }

        for ((pattern, resolve) in RELATIVE) {
            pattern.findAll(sentence).forEach { m ->
                add(m) {
                    when {
                        resolve == null -> DateHit(null, m.value, "could mean a past or future day")
                        reference == null -> DateHit(null, m.value, "no source date")
                        else -> DateHit(resolve(reference), m.value)
                    }
                }
            }
        }
        return hits
    }

    private val MONTH_PREFIXES = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    // \b is unreliable around Indic vowel signs, so those words are bounded by non-letters instead.
    private fun word(value: String) = Regex("(?<![\\p{L}\\p{M}])$value(?![\\p{L}\\p{M}])")

    private val RELATIVE: List<Pair<Regex, ((LocalDate) -> LocalDate)?>> = listOf<Pair<Regex, ((LocalDate) -> LocalDate)?>>(
        Regex("(?i)\\bday after tomorrow\\b") to { it.plusDays(2) },
        Regex("(?i)\\btomorrow\\b") to { it.plusDays(1) },
        Regex("(?i)\\b(today|tonight)\\b") to { it },
        word("আগামীকাল") to { it.plusDays(1) },
        word("(?:আজ|आज)") to { it },
        word("(?:कल|परसों|পরশু|কাল)") to null,
        // Listed before the plain weekdays so "last Friday" is never read as the coming one.
        Regex("(?i)\\b(?:last|previous)\\s+(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b") to null,
    ) + DayOfWeek.entries.map { day ->
        Regex("(?i)\\b${day.name}\\b") to { from: LocalDate -> from.with(TemporalAdjusters.next(day)) }
    }

    private fun dateOrNull(year: Int, month: Int, day: Int): LocalDate? =
        try { LocalDate.of(year, month, day) } catch (_: DateTimeException) { null }

    private val TIME = Regex("(?i)\\b(\\d{1,2})(?::(\\d{2}))?\\s?([ap])\\.?m\\b|\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b")

    private fun time(sentence: String): LocalTime? {
        val m = TIME.find(sentence) ?: return null
        val (h12, min, half, h24, min24) = m.destructured
        if (h24.isNotEmpty()) return LocalTime.of(h24.toInt(), min24.toInt())
        val hour = h12.toInt()
        val minute = min.ifEmpty { "0" }.toInt()
        if (hour !in 1..12 || minute > 59) return null
        return LocalTime.of(hour % 12 + if (half.lowercase() == "p") 12 else 0, minute)
    }

    private val SCALES = mapOf(
        "k" to 1_000L, "thousand" to 1_000L, "lakh" to 100_000L, "lakhs" to 100_000L, "lac" to 100_000L,
        "lacs" to 100_000L, "million" to 1_000_000L, "crore" to 10_000_000L, "crores" to 10_000_000L,
        "हज़ार" to 1_000L, "हजार" to 1_000L, "लाख" to 100_000L, "करोड़" to 10_000_000L,
        "হাজার" to 1_000L, "লাখ" to 100_000L, "লক্ষ" to 100_000L, "কোটি" to 10_000_000L,
        "cr" to 10_000_000L, "l" to 100_000L,
    )

    // "₹1.5 lakh" is 150000, not 1.50. The lookahead keeps the k of "km" from counting.
    private val SCALE = "(\\s?(?:${(SCALES.keys - "l").joinToString("|") { normalize(it) }})|l)?(?![\\p{L}\\p{M}])"

    // "12,50" is a decimal comma this parser does not read, so it records nothing rather than 12.
    private const val NUMBER = "(\\d+(?:\\.\\d{1,2})?)(?![\\d]|,\\d)"

    private val AMOUNT = Regex(
        "(?i)(?:(₹|\\brs\\.?|\\binr|\\$|\\busd|€|\\beur|£|\\bgbp|৳|\\bbdt)\\s?$NUMBER$SCALE)" +
            // Not after a comma, or the "50" of "12,50 INR" would be read on its own.
            "|(?:\\b(?<!\\d,)$NUMBER$SCALE\\s?(rupees?|inr\\b|रुपये|रुपए|টাকা))",
    )

    private fun amounts(sentence: String, original: String): List<AmountHit> = AMOUNT.findAll(sentence).mapNotNull { m ->
        val symbol = m.groupValues[1].ifEmpty { m.groupValues[6] }.lowercase().trimEnd('.')
        val number = m.groupValues[2].ifEmpty { m.groupValues[4] }
        val scale = SCALES[m.groupValues[3].ifEmpty { m.groupValues[5] }.trim().lowercase()] ?: 1L
        val currency = when (symbol) {
            "$", "usd" -> "USD"
            "€", "eur" -> "EUR"
            "£", "gbp" -> "GBP"
            "৳", "bdt", "টাকা" -> "BDT"
            else -> "INR"
        }
        val minor = BigDecimal(number).multiply(BigDecimal.valueOf(scale)).movePointRight(2)
        if (minor > BigDecimal.valueOf(Long.MAX_VALUE)) null else AmountHit(minor.toLong(), currency, original.trim().take(200))
    }.toList()
}
