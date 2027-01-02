package dev.tuckcue.app.extract

import dev.tuckcue.app.storage.FactType
import java.math.BigDecimal
import java.text.Normalizer
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

data class DateHit(val date: LocalDate?, val dateText: String, val note: String? = null, val quote: String = "")

data class AmountHit(val minor: Long, val currency: String, val quote: String, val text: String = "", val unsure: Boolean = false)

data class TimeHit(val time: LocalTime, val text: String, val quote: String)

data class ContactHit(val type: FactType, val text: String, val quote: String)

/** A suggestion only. Nothing is scheduled until the owner confirms it. */
data class ActionHit(val text: String, val due: DateHit?, val time: LocalTime?)

data class LocalAnalysis(
    val dates: List<DateHit>,
    val amounts: List<AmountHit>,
    val actions: List<ActionHit>,
    val times: List<TimeHit> = emptyList(),
    val contacts: List<ContactHit> = emptyList(),
)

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
        val times = mutableListOf<TimeHit>()
        for (sentence in sentences(text)) {
            val clean = normalize(sentence)
            val found = dates(clean, reference)
            dates += found.map { it.copy(quote = sentence.trim().take(200)) }
            times += TIME.findAll(clean).mapNotNull { m -> time(m)?.let { TimeHit(it, m.value, sentence.trim().take(200)) } }
            amounts += amounts(clean, sentence)
            if (ACTION.containsMatchIn(clean) && !SETTLED.containsMatchIn(clean)) {
                actions += ActionHit(sentence.trim().trimEnd('.', '!', '।').take(200), found.firstOrNull(), time(clean))
            }
        }
        return LocalAnalysis(dates, amounts, actions, times, contacts(text))
    }

    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}")
    private val PHONE = Regex("(?<![\\w+.,/-])\\+?\\d[\\d ()-]{7,17}\\d(?![\\w/-]|[.,]\\d)")
    /** A six-digit postcode straight after a place name that follows a comma, as in ", Kolkata 700016". */
    private val PLACE_PIN = Regex("(?i),\\s*(?!pin\\b|code\\b|ref\\b)\\p{L}[\\p{L}\\p{M} .]+[ -]+[1-9]\\d{2} ?\\d{3}(?!\\d)")
    private val STREET = Regex(
        "(?i)\\b(road|rd\\.|street|st\\.|lane|nagar|sector|floor|flat|block|avenue|apartment|marg|colony)\\b|रोड|गली|नगर|মার্গ|রোড|সরণি",
    )

    /** Deliberately narrow: a missed number is better than an order id offered as a phone number. */
    private fun contacts(text: String): List<ContactHit> = text.lines().flatMap { line ->
        val clean = normalize(line)
        val quote = line.trim().take(200)
        val hits = EMAIL.findAll(clean).map { ContactHit(FactType.EMAIL, it.value, quote) }.toMutableList()
        for (m in PHONE.findAll(clean)) {
            val digits = m.value.filter(Char::isDigit)
            val plausible = when {
                m.value.startsWith("+") -> digits.length in 10..13
                digits.length == 10 -> digits[0] in '6'..'9'
                else -> digits.length == 11 && digits[0] == '0'
            }
            if (plausible) hits += ContactHit(FactType.PHONE, m.value, quote)
        }
        // A postcode with a comma-separated place, or a numbered street.
        val pin = PLACE_PIN.containsMatchIn(clean)
        if (line.length in 10..200 && (pin || STREET.containsMatchIn(clean) && ',' in line && clean.any(Char::isDigit))) {
            hits += ContactHit(FactType.ADDRESS, quote, quote)
        }
        hits
    }

    // A period after these does not end a sentence: "Jan. 5", "Rs. 500".
    private const val ABBREVIATIONS = "rs|no|dr|mr|mrs|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec"

    private fun sentences(text: String) =
        text.split(Regex("(?i)(?<!\\b(?:$ABBREVIATIONS)\\.)(?<=[.!?।॥])\\s+|\\n+")).filter { it.isNotBlank() }

    private val ACTION = Regex(
        "(?i)\\b(buy|pay|submit|register|call|email|send|book|renew|finish|complete|attend|return|collect|bring|apply|order|due|deadline|" +
            "expires?|expiry|last date|rsvp)\\b" +
            "|खरीद|जमा|भेज|अंतिम तिथि|কিন|জমা|পাঠা|শেষ তারিখ",
    )
    // Only wording that says the matter is over: "the completed form" and "to be paid on" still ask for it.
    private val SETTLED = Regex(
        Normalizer.normalize(
            "(?i)\\b(?:already(?: been)?|(?:has|have|had)(?: already)? been|was|were) (?:paid|submitted|completed|done|cancelled)\\b" +
                "|\\b(?<!\\bbe )(?<!\\bis )(?<!\\bare )paid on\\b" +
                "|\\b(?:i|we)(?:['’]ve| have)? (?:paid|submitted|completed)\\b" +
                "|\\b(?:is|got) cancelled\\b" +
                // A status after a separator: "Pay rent - done".
                "|[-–—:(✓✔✅] ?(?:paid|submitted|completed|done|cancelled)(?= ?(?:[).!,]|$))" +
                // "भेज दीजिए" and "जमा कर दिया जाए" ask for it.
                "|(?:जमा|भुगतान|भेज|भर|रद्द) (?:(?:कर|करवा|हो) )?(?:दिया|दी|दिए|दिये|किया|किए|गया|गई|गयी|गए|गये|चुका|चुकी|चुके)" +
                "(?![\\p{L}\\p{M}])(?! जा)" +
                "|(?:জমা|পরিশোধ|পেমেন্ট|পাঠানো|পাঠিয়ে|বাতিল) (?:(?:দেওয়া|দেয়া|করা|দিয়ে) )?" +
                "(?:হয়েছে|হয়ে গেছে|হয়ে গিয়েছে|হয়েছিল|দিয়েছি|দিয়েছে|দিয়েছেন|করেছি|করেছে|করেছেন)(?![\\p{L}\\p{M}])",
            Normalizer.Form.NFKC,
        ),
    )

    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private val ISO = Regex("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b")
    private val NUMERIC = Regex("\\b(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4}|\\d{2})\\b")
    private const val YEAR = "(?:(?:,\\s*|\\s+|-)(\\d{4})(?!\\d))?"
    private val DAY_MONTH = Regex("(?i)\\b(\\d{1,2})(?:st|nd|rd|th)?(?:\\s+of\\s+|\\s+|-)($MONTHS)\\b\\.?$YEAR")
    private val MONTH_DAY = Regex("(?i)\\b($MONTHS)\\b\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?\\b$YEAR")
    // "05-Jan-25" or "5 Jan '25". A bare "5 Jan 25" or "Jan 5-10" says nothing certain about a year.
    private val SHORT_YEAR = Regex(
        "(?i)\\b(\\d{1,2})(?:-($MONTHS)-|(?:st|nd|rd|th)?\\s+($MONTHS)\\b\\.?\\s*['’])(\\d{2})(?![\\d:])",
    )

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
        SHORT_YEAR.findAll(sentence).forEach { m ->
            named(m, m.groupValues[1], m.groupValues[2].ifEmpty { m.groupValues[3] }, "20" + m.groupValues[4])
        }
        // "5 may attend" is the verb: without a year the month May is written with a capital.
        fun verb(month: String, year: String) = month == "may" && year.isEmpty()
        DAY_MONTH.findAll(sentence).forEach {
            if (!verb(it.groupValues[2], it.groupValues[3])) named(it, it.groupValues[1], it.groupValues[2], it.groupValues[3])
        }
        MONTH_DAY.findAll(sentence).forEach {
            if (!verb(it.groupValues[1], it.groupValues[3])) named(it, it.groupValues[2], it.groupValues[1], it.groupValues[3])
        }

        // "Friday 3 June 2027" is one day: the weekday only describes the written date.
        val written = taken.toList()
        fun describes(match: MatchResult) = DayOfWeek.entries.any { match.value.endsWith(it.name, ignoreCase = true) } &&
            written.any {
                val between = when {
                    it.first > match.range.last -> sentence.substring(match.range.last + 1, it.first)
                    match.range.first > it.last -> sentence.substring(it.last + 1, match.range.first)
                    else -> return@any false
                }
                BESIDE.matches(between)
            }
        for ((pattern, resolve) in RELATIVE) {
            pattern.findAll(sentence).forEach { m ->
                if (!describes(m)) add(m) {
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

    private val BESIDE = Regex("(?i)[\\s,(\\[\\-–—]*(?:the\\s+)?")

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

    private fun time(sentence: String): LocalTime? = TIME.findAll(sentence).firstNotNullOfOrNull { time(it) }

    private fun time(m: MatchResult): LocalTime? {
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

    /** The multiplier words as a pattern, without "l", which counts only when attached to its number. */
    internal val SCALE_WORDS = (SCALES.keys - "l").joinToString("|") { normalize(it) }

    // "₹1.5 lakh" is 150000, not 1.50. The lookahead keeps the k of "km" from counting.
    private val SCALE = "(\\s?(?:$SCALE_WORDS)|l)?(?![\\p{L}\\p{M}])"

    private val BANKING = Regex("(?i)\\b(?:credit(?:ed)?|debit(?:ed)?|balance|bal|a/c|acct|account)\\b")

    /** A bank's "Cr" means credit: a large number written to the paisa, or beside account words. "₹1500 cr" is crore. */
    private fun isCredit(word: String?, number: BigDecimal, context: String) = word?.trim().equals("cr", ignoreCase = true) &&
        number >= BigDecimal(1000) && (number.scale() == 2 || BANKING.containsMatchIn(context))

    internal fun multiplier(word: String?, number: BigDecimal, context: String = ""): Long =
        if (word == null || isCredit(word, number, context)) 1L else SCALES[word.trim().lowercase()] ?: 1L

    // "12,50" is a decimal comma this parser does not read, so it records nothing rather than 12.
    private const val NUMBER = "(\\d+(?:\\.\\d{1,2})?)(?![\\d]|,\\d)"

    private val AMOUNT = Regex(
        "(?i)(?:(₹|\\brs\\.?|\\binr|\\$|\\busd|€|\\beur|£|\\bgbp|৳|\\bbdt)\\s?$NUMBER$SCALE)" +
            // Not after a comma, or the "50" of "12,50 INR" would be read on its own.
            "|(?:\\b(?<!\\d,)$NUMBER$SCALE\\s?(rupees?|inr\\b|रुपये|रुपए|টাকা))",
    )

    // What follows the first number of a range that does not stand alone: "500-600", "Rs 500 to 600."
    private val RANGE_AFTER = Regex(
        normalize(
            "(?i)^(?:[-–—]\\d" +
                "|\\s?(?:[-–—]|to\\s|से\\s|থেকে\\s)\\s?\\d{1,6}(?:\\.\\d+)?(?=\\s*(?:/-)?\\s*(?:[.,;)]|$)))",
        ),
    )
    // The far end carries a scale word the first number shares: "5 - 10 lakh", "₹5 to ₹10 lakh".
    private val SCALED_AFTER = Regex(
        normalize(
            "(?i)^\\s?(?:[-–—]|to\\s|से\\s|থেকে\\s)\\s?(?:(?:₹|rs\\.?|৳|inr) ?)?\\d+(?:\\.\\d+)? ?(?:$SCALE_WORDS|l)(?![\\p{L}\\p{M}])",
        ),
    )
    private val RANGE_BEFORE = Regex(normalize("(?i)(?<!\\d)\\d{1,3}(?:\\.\\d+)?(?:[-–—]|\\s(?:to|से|থেকে)\\s)$"))
    private val SPACED_BEFORE = Regex("(?<!\\d)\\d\\s[-–—]\\s$")
    // "1 500" and "1 50 000": thousands written with spaces.
    private val GROUP_AFTER = Regex("^(?:\\s\\d{2})*\\s\\d{3}(?![\\d%])")
    private val GROUP_BEFORE = Regex("(?<![\\d/.:-])\\d{1,3}(?:\\s\\d{2})*\\s$")

    /** Whether the match is only a piece of a range or of a spaced number. Recording that piece would be wrong. */
    private fun partial(sentence: String, m: MatchResult): Boolean {
        val prefixed = m.groups[2] != null
        val digits = m.groupValues[if (prefixed) 2 else 4].substringBefore('.').length
        val word = m.groupValues[if (prefixed) 3 else 5]
        val after = sentence.substring(m.range.last + 1)
        val before = sentence.substring(0, m.range.first)
        if (prefixed) {
            return word.isEmpty() &&
                (RANGE_AFTER.containsMatchIn(after) || SCALED_AFTER.containsMatchIn(after) || digits <= 3 && GROUP_AFTER.containsMatchIn(after))
        }
        return RANGE_BEFORE.containsMatchIn(before) || word.isNotEmpty() && SPACED_BEFORE.containsMatchIn(before) ||
            digits == 3 && GROUP_BEFORE.containsMatchIn(before)
    }

    private fun amounts(sentence: String, original: String): List<AmountHit> = AMOUNT.findAll(sentence).mapNotNull { m ->
        if (partial(sentence, m)) return@mapNotNull null
        val symbol = m.groupValues[1].ifEmpty { m.groupValues[6] }.lowercase().trimEnd('.')
        val number = m.groupValues[2].ifEmpty { m.groupValues[4] }
        val word = m.groupValues[3].ifEmpty { m.groupValues[5] }
        val value = BigDecimal(number)
        val currency = when (symbol) {
            "$", "usd" -> "USD"
            "€", "eur" -> "EUR"
            "£", "gbp" -> "GBP"
            // "টাকা" is how rupees are written in Bengali too; only the sign and the code mean taka.
            "৳", "bdt" -> "BDT"
            else -> "INR"
        }
        val minor = value.multiply(BigDecimal.valueOf(multiplier(word, value, sentence))).movePointRight(2)
        if (minor > BigDecimal.valueOf(Long.MAX_VALUE)) {
            null
        } else {
            AmountHit(minor.toLong(), currency, original.trim().take(200), m.value, unsure = isCredit(word, value, sentence))
        }
    }.toList()
}
