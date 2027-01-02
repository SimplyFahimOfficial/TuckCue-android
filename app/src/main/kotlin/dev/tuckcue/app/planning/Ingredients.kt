package dev.tuckcue.app.planning

import java.math.BigDecimal
import java.math.MathContext
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/** One recipe line. A null [quantity] means no amount could be read, so none is shown. */
data class Ingredient(val quantity: Double?, val unit: String, val name: String)

/** The lines of one recipe and how much to multiply them by. */
data class RecipeLines(val lines: List<String>, val factor: Double = 1.0)

/** What to buy, and what was left out because the pantry already has it. */
data class Shopping(val lines: List<String>, val covered: List<String>)

/**
 * Reads ingredient lines and adds up the ones that can honestly be added. Anything ambiguous ("2 x
 * 400 g", "1 cup plus 2 tbsp") is kept as written, without an amount. Amounts are read in English,
 * Hindi and Bengali, before the name. A measure with no one size (katori, glass, seer) is added only to
 * itself and labelled, never converted.
 */
object Ingredients {
    private const val MAX_LINES = 500
    private const val MAX_LINE = 200

    private val FRACTIONS = mapOf(
        '½' to 1.0 / 2, '⅓' to 1.0 / 3, '⅔' to 2.0 / 3, '¼' to 1.0 / 4, '¾' to 3.0 / 4, '⅕' to 1.0 / 5, '⅖' to 2.0 / 5,
        '⅗' to 3.0 / 5, '⅘' to 4.0 / 5, '⅙' to 1.0 / 6, '⅚' to 5.0 / 6, '⅛' to 1.0 / 8, '⅜' to 3.0 / 8, '⅝' to 5.0 / 8, '⅞' to 7.0 / 8,
    )
    private val F = "[${FRACTIONS.keys.joinToString("")}]"
    private val NUMBER = Regex(
        "^(?:(\\d{1,4}) +(\\d{1,3})/(\\d{1,3})|(\\d{1,3})/(\\d{1,3})|(?:(\\d{1,4}) ?)?($F)|" +
            "([1-9]\\d{0,2}(?:,\\d{3})+(?![\\d,])|\\d{1,6}(?:[.,]\\d{1,3})?))",
    )
    private val MARKER = Regex("^\\s*(?:[-*•▪·]\\s*(?:\\[[ xX]]\\s*)?|\\d{1,2}[.)]\\s+)")
    private val MORE = Regex("(?i)^ ?(?:[-–—~+/]|[x×*]|to\\b|or\\b|and\\b|plus\\b|से |या |থেকে |বা |&) ?(?:\\d|$F|a\\b|an\\b|half\\b)")

    // Composed and decomposed spellings of the same Hindi or Bengali word must match.
    private fun nfc(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)

    private val UNITS: Map<String, String> = buildMap {
        fun add(unit: String, vararg words: String) = (words.toList() + unit).forEach { put(nfc(it.lowercase()), unit) }
        add("mg", "milligram", "milligrams")
        add("g", "gram", "grams", "gm", "gms", "gr", "ग्राम", "গ্রাম")
        add("kg", "kgs", "kilogram", "kilograms", "kilo", "kilos", "किलो", "किलोग्राम", "কেজি", "কিলো", "কিলোগ্রাম")
        add("ml", "millilitre", "millilitres", "milliliter", "milliliters", "mls", "मिली", "मिलीलीटर", "মিলি", "মিলিলিটার")
        add("l", "litre", "litres", "liter", "liters", "ltr", "लीटर", "লিটার")
        add("tsp", "tsps", "teaspoon", "teaspoons", "टीस्पून", "छोटा चम्मच", "छोटे चम्मच", "চা চামচ", "ছোট চামচ")
        add("tbsp", "tbsps", "tbs", "tablespoon", "tablespoons", "टेबलस्पून", "बड़ा चम्मच", "बड़े चम्मच", "টেবিল চামচ", "বড় চামচ")
        add("cup", "cups", "कप", "কাপ")
        for (system in listOf("US", "UK", "metric")) {
            add("$system tsp", "$system tsps", "$system teaspoon", "$system teaspoons")
            add("$system tbsp", "$system tbsps", "$system tablespoon", "$system tablespoons")
        }
        // A "UK cup" is 250 ml to some cooks and 284 ml to others, so it is never converted.
        listOf("US", "UK", "metric", "imperial").forEach { add("$it cup", "$it cups") }
        add("fl oz", "fl. oz", "fluid ounce", "fluid ounces")
        add("US fl oz", "US fluid ounce", "US fluid ounces")
        add("imperial fl oz", "imperial fluid ounce", "imperial fluid ounces")
        add("oz", "ounce", "ounces")
        add("lb", "lbs", "pound", "pounds")
        add("pinch", "pinches", "चुटकी", "চিমটি")
        add("handful", "handfuls", "मुट्ठी", "মুঠো")
        listOf("bunch", "dash").forEach { add(it, "${it}es") }
        listOf("clove", "can", "tin", "slice", "sprig", "packet", "stick", "piece").forEach { add(it, "${it}s") }
        add("katori", "katoris", "कटोरी", "বাটি")
        add("chammach", "chamach", "chamchi", "चम्मच", "চামচ")
        add("spoon", "spoons", "spoonful", "spoonfuls")
        add("glass", "glasses", "गिलास", "ग्लास", "গ্লাস")
        add("pav", "pao", "paav", "पाव", "পোয়া")
        add("seer", "ser", "सेर", "সের")
    }

    private val VAGUE = setOf("pinch", "dash", "katori", "chammach", "spoon", "glass", "pav", "seer", "UK cup", "fl oz")

    private fun words(keys: Collection<String>) = keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }

    private val UNIT = Regex("(?i)^ ?(${words(UNITS.keys)})\\.?(?=[ (,]|$)")

    /** Units in one family add up; each is a multiple of the family's first. */
    private val FAMILIES = listOf(
        mapOf("g" to 1.0, "mg" to 0.001, "kg" to 1000.0, "oz" to 28.349523125, "lb" to 453.59237),
        // Only measures that name their size. A bare cup or spoon differs between countries.
        mapOf(
            "ml" to 1.0, "l" to 1000.0, "US tsp" to 4.92892, "US tbsp" to 14.7868, "US cup" to 236.588, "US fl oz" to 29.5735,
            "UK tsp" to 5.0, "UK tbsp" to 15.0, "metric tsp" to 5.0, "metric tbsp" to 15.0, "metric cup" to 250.0,
            "imperial cup" to 284.131, "imperial fl oz" to 28.4131,
        ),
        // Bare spoons and cups add up among themselves: 1 tbsp is 3 tsp and 1 cup is 16 tbsp.
        mapOf("tsp" to 1.0, "tbsp" to 3.0, "cup" to 48.0),
    )

    private val METRIC = setOf("mg", "g", "kg", "ml", "l")

    private val NUMBER_WORDS: Map<String, Double> = listOf(
        "एक" to 1.0, "दो" to 2.0, "तीन" to 3.0, "चार" to 4.0, "पाँच" to 5.0, "पांच" to 5.0, "आधा" to 0.5, "आधी" to 0.5,
        "सवा" to 1.25, "डेढ़" to 1.5, "ढाई" to 2.5, "अढ़ाई" to 2.5, "पौना" to 0.75, "पौन" to 0.75,
        "এক" to 1.0, "দুই" to 2.0, "দু" to 2.0, "তিন" to 3.0, "চার" to 4.0, "পাঁচ" to 5.0, "আধ" to 0.5, "আধা" to 0.5,
        "সোয়া" to 1.25, "দেড়" to 1.5, "আড়াই" to 2.5, "পৌনে" to 0.75,
    ).associate { nfc(it.first) to it.second }

    /** "साढ़े तीन" is three and a half, "পৌনে দুই" a quarter less than two. */
    private val SHIFTS: Map<String, Double> = listOf(
        "सवा" to 0.25, "साढ़े" to 0.5, "पौने" to -0.25, "সোয়া" to 0.25, "সাড়ে" to 0.5, "পৌনে" to -0.25,
    ).associate { nfc(it.first) to it.second }

    private val CONNECTORS =
        words(listOf("से लेकर", "से", "या फिर", "या", "अथवा", "और", "থেকে", "বা", "অথবা", "কিংবা", "আর").map(::nfc))

    /** A number word, with a Bengali counting suffix if it has one. */
    private val NUMBERED = "(?:${
        words(
            NUMBER_WORDS.keys + SHIFTS.keys + listOf(
                "छह", "छः", "सात", "आठ", "नौ", "दस", "बारह", "पंद्रह", "बीस", "पच्चीस", "तीस", "चालीस", "पचास", "साठ",
                "सत्तर", "अस्सी", "नब्बे", "सौ", "हज़ार", "हजार", "लाख", "चौथाई", "तिहाई",
                "ছয়", "সাত", "আট", "নয়", "দশ", "বারো", "পনেরো", "কুড়ি", "বিশ", "পঁচিশ", "তিরিশ", "ত্রিশ", "চল্লিশ",
                "পঞ্চাশ", "ষাট", "সত্তর", "আশি", "নব্বই", "শো", "হাজার", "লাখ", "চতুর্থাংশ",
            ).map(::nfc),
        )
    })(?:টা|টে|টি|টো)?(?![\\p{L}\\p{M}])"

    // A number word after the amount, as in "चार पाँच" or "एक से दो": the first number alone would be wrong.
    private val MORE_SPOKEN = Regex("^ ?(?:(?:$CONNECTORS) )?$NUMBERED")

    // After a measure a number word may be part of a name ("পাঁচ ফোড়ন"), unless joined on or measured itself.
    private val SECOND_SPOKEN =
        Regex("^(?:(?:$CONNECTORS) $NUMBERED|$NUMBERED ?(?:सौ|শো|${words(UNITS.keys)})(?![\\p{L}\\p{M}]))")

    private val SPOKEN = Regex(
        "^(?:(${words(SHIFTS.keys)}) )?(${words(NUMBER_WORDS.keys)}|\\d{1,4}(?:\\.\\d{1,2})?)(?: ?(${words(listOf("सौ", "শো"))}))?(?= |$)",
    )

    /** "पाव किलो" is a quarter kilo. "पाव" elsewhere may be 250 g or a bread roll, so it stays a word. */
    private val QUARTER = Regex(
        nfc(
            "(?i)^(?:पाव|পোয়া|pav|pao|paav) (?=(?:kgs?|kilos?|किलो|কেজি|কিলো|लीटर|লিটার|litres?|liters?|cups?|कप|কাপ)(?![\\p{L}\\p{M}]))",
        ),
    )

    /** Hindi and Bengali numerals and number words become digits; the rest of the line is left alone. */
    private fun digits(text: String): String {
        val ascii = String(
            CharArray(text.length) { i ->
                text[i].let { if (it in '०'..'९' || it in '০'..'৯') '0' + Character.digit(it, 10) else it }
            },
        )
        val line = QUARTER.replaceFirst(ascii, "0.25 ")
        val match = SPOKEN.find(line) ?: return line
        val (shift, number, hundred) = match.destructured
        if (shift.isEmpty() && hundred.isEmpty() && number !in NUMBER_WORDS) return line
        var value = (NUMBER_WORDS[number] ?: number.toDouble()) + (SHIFTS[shift] ?: 0.0)
        if (hundred.isNotEmpty()) value *= 100
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() + line.substring(match.range.last + 1)
    }

    private val EQUIVALENT = Regex("\\([^)]*\\d ?(?:g|kg|ml|l|oz|lb)\\b[^)]*\\)")

    private fun measured(unit: String) = FAMILIES.any { unit in it }

    /** Another weight or volume later in the line, as in "1 kg 500 g": neither one is the amount. */
    private val SECOND = Regex(
        "(?i)(?:\\d|$F) ?(?:${words(UNITS.filterValues(::measured).keys)})(?![\\p{L}\\p{M}\\d])",
    )
    private val BRACKETED = Regex("\\([^)]*\\)")
    private val PACKAGES = setOf("can", "tin", "packet", "bunch")
    private val JOINED = Regex("(?i)\\b(?:and|plus|with)\\b|[+&]")

    private fun clean(line: String) =
        nfc(line.replace(MARKER, "").replace('⁄', '/').replace(Regex("\\s+"), " ").trim().take(MAX_LINE))

    private val TO = Regex("(?i)^ ?(?:[-–—]|to |से |থেকে ) ?")

    /** "1-2 onions" or "२ से ३ कप": the lower amount, and the line read with the higher one. */
    fun range(line: String): Pair<Double, Ingredient>? {
        val text = digits(clean(line))
        val low = NUMBER.find(text) ?: return null
        val from = value(low.groupValues)?.takeIf { it > 0 } ?: return null
        val rest = text.substring(low.range.last + 1)
        val to = TO.find(rest) ?: return null
        val upper = rest.substring(to.value.length)
        // "दो से तीन सौ" is two to three hundred, not two to 300.
        fun hundreds(part: String) = SPOKEN.find(part)?.groups?.get(3) != null
        if (hundreds(upper) && !hundreds(clean(line))) return null
        val high = parse(upper) ?: return null
        return high.quantity?.takeIf { it > from }?.let { from to high }
    }

    /** Null for a blank line or a sub-heading such as "For the sauce:". */
    fun parse(line: String): Ingredient? {
        val written = clean(line)
        if (written.isEmpty() || written.startsWith("#") || written.endsWith(":")) return null
        val asWritten = Ingredient(null, "", written)
        val text = digits(written)
        val number = NUMBER.find(text) ?: return asWritten
        val quantity = value(number.groupValues)?.takeIf { it > 0 } ?: return asWritten
        var rest = text.substring(number.range.last + 1)
        if (MORE.containsMatchIn(rest) || MORE_SPOKEN.containsMatchIn(rest)) return asWritten
        val word = UNIT.find(rest)
        var unit = word?.let { UNITS[it.groupValues[1].lowercase()] }.orEmpty()
        // After "सौ" only a measure is sure: "दो सौ पच्चीस" goes on being a number.
        if (unit.isEmpty() && SPOKEN.find(written)?.groups?.get(3) != null) return asWritten
        // "2nd", "2%" or "1/2-inch" are not amounts of anything.
        if (unit.isEmpty() && rest.isNotEmpty() && rest[0] != ' ' && rest[0] != '(') return asWritten
        // "2 cans 400 g" counts cans, so one weight there is only their size, unless it is joined on as something else.
        val later = rest.replace(BRACKETED, " ")
        val weights = SECOND.findAll(later).toList()
        val size = unit in PACKAGES && weights.size == 1 && !JOINED.containsMatchIn(later.take(weights[0].range.first))
        if (weights.isNotEmpty() && !size) return asWritten
        if (unit.isNotEmpty()) {
            var after = rest.substring(word!!.range.last + 1).trim()
            if (MORE.containsMatchIn(after) || SECOND_SPOKEN.containsMatchIn(after) || after.startsWith("/")) return asWritten
            // "1 cup (240 ml) milk" says the amount twice; "1 tin (400 g)" gives a size, which stays.
            if (measured(unit)) EQUIVALENT.find(after)?.takeIf { it.range.first == 0 }?.let { after = after.substring(it.value.length).trim() }
            // "6 cloves" alone is the spice; "200 g" of nothing is kept as written.
            if (after.isNotEmpty()) rest = after
            else if (measured(unit)) return asWritten
            else unit = ""
        }
        val name = rest.trim().replace(Regex("(?i)^of "), "").trim(' ', ',', ';', '.')
        if (name.isEmpty()) return asWritten
        return Ingredient(quantity, unit, name)
    }

    private fun value(groups: List<String>): Double? {
        val (whole, top, bottom, numerator, denominator) = groups.drop(1)
        val unicodeWhole = groups[6]
        val unicode = groups[7]
        val plain = groups[8]
        fun ratio(a: String, b: String) = b.toDouble().takeIf { it > 0 }?.let { a.toDouble() / it }
        return when {
            whole.isNotEmpty() -> ratio(top, bottom)?.let { whole.toDouble() + it }
            numerator.isNotEmpty() -> ratio(numerator, denominator)
            unicode.isNotEmpty() -> (unicodeWhole.toDoubleOrNull() ?: 0.0) + FRACTIONS.getValue(unicode[0])
            // A comma before three digits separates thousands; otherwise it is a decimal comma.
            Regex("[1-9]\\d{0,2}(,\\d{3})+").matches(plain) -> plain.replace(",", "").toDouble()
            else -> plain.replace(',', '.').toDoubleOrNull()
        }
    }

    private fun key(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.length <= 3 || lower.endsWith("ss") -> lower
            lower.endsWith("ies") -> lower.dropLast(3) + "y"
            lower.endsWith("oes") -> lower.dropLast(2)
            lower.endsWith("s") -> lower.dropLast(1)
            else -> lower
        }
    }

    private val VAGUE_WRITTEN = Regex(
        nfc(
            "(?i)(?:(?:\\d|$F|\\ba|\\ban) ?(?:${words(UNITS.filterValues { it in VAGUE }.keys)})|चुटकी|চিমটি)(?![\\p{L}\\p{M}])",
        ),
    )

    private class Sum(var name: String, val family: Map<String, Double>) {
        /** The least and most needed, in the family's first unit; they differ only for a range. */
        var low: Double? = null
        var high = 0.0
        val units = LinkedHashSet<String>()
    }

    private fun familyOf(unit: String) = FAMILIES.find { unit in it } ?: mapOf(unit to 1.0)

    private fun kindOf(read: Ingredient) = if (read.quantity == null) "?" else familyOf(read.unit).keys.first()

    /** One line for each distinct ingredient and kind of unit, in the order first met. */
    fun combine(recipes: List<RecipeLines>): List<String> = shop(recipes).lines

    /** [combine] less what [pantry] lines say is already there. Names must match; nothing is guessed. */
    fun shop(recipes: List<RecipeLines>, pantry: List<String> = emptyList()): Shopping {
        val sums = LinkedHashMap<Pair<String, String>, Sum>()
        for (recipe in recipes) {
            for (line in recipe.lines.take(MAX_LINES)) {
                // A range is added up only at the recipe's own size; scaled, it stays as written.
                val range = if (recipe.factor == 1.0) range(line) else null
                var read = range?.second ?: parse(line) ?: continue
                // "1 cup flour (120 g)": the bracketed amount would be wrong once scaled.
                if (recipe.factor != 1.0 && measured(read.unit)) {
                    read = read.copy(name = read.name.replace(EQUIVALENT, "").trim())
                }
                // A spoken amount left as written, as in "दो से तीन कप", has no digit to show it was one.
                if (read.quantity == null && recipe.factor != 1.0 &&
                    (read.name.any { it.isDigit() || it in FRACTIONS } || MORE_SPOKEN.containsMatchIn(read.name))
                ) {
                    read = read.copy(name = "${read.name} (not scaled)")
                }
                val sum = sums.getOrPut(key(read.name) to kindOf(read)) { Sum(read.name, familyOf(read.unit)) }
                // Of "tomato" and "tomatoes", the total reads as the plural.
                if (read.name.length > sum.name.length) sum.name = read.name
                read.quantity?.let {
                    val each = recipe.factor * sum.family.getValue(read.unit)
                    sum.low = (sum.low ?: 0.0) + (range?.first ?: it) * each
                    sum.high += it * each
                    sum.units += read.unit
                }
            }
        }
        val stocked = pantry.mapNotNull(::parse)
        val named = stocked.map { key(it.name) }.toSet()
        val amounts = stocked.filter { it.quantity != null }.groupBy { key(it.name) to kindOf(it) }
            .mapValues { (_, same) -> same.sumOf { it.quantity!! * familyOf(it.unit).getValue(it.unit) } }
        val lines = mutableListOf<String>()
        val covered = mutableListOf<String>()
        for ((id, sum) in sums) {
            var low = sum.low
            if (low == null) {
                if (id.first in named) covered += sum.name
                else lines += sum.name + if (VAGUE_WRITTEN.containsMatchIn(sum.name)) " (not converted)" else ""
                continue
            }
            var high = sum.high
            val have = amounts[id] ?: 0.0
            if (have >= high - 1e-6) {
                covered += sum.name
                continue
            }
            low = (low - have).coerceAtLeast(0.0)
            high -= have
            val unit = displayUnit(high, sum.units, sum.family)
            val size = sum.family.getValue(unit)
            fun shown(amount: Double) = number(amount / size, decimal = unit in METRIC)
            val amount = when {
                high - low < 1e-6 -> shown(high)
                low == 0.0 -> "up to ${shown(high)}"
                else -> "${shown(low)}-${shown(high)}"
            }
            var line = listOf(amount, plural(unit, high / size), sum.name).filter { it.isNotEmpty() }.joinToString(" ")
            if (unit in VAGUE) line += " ($unit size varies, not converted)"
            if (have > 0) {
                val held = displayUnit(have, sum.units, sum.family)
                val much = have / sum.family.getValue(held)
                line += " (" + listOf(number(much, decimal = held in METRIC), plural(held, much)).filter { it.isNotEmpty() }
                    .joinToString(" ") + " already in the pantry)"
            } else if (id.first in named) {
                line += " (also in the pantry, check how much)"
            }
            lines += line
        }
        return Shopping(lines, covered)
    }

    private fun displayUnit(total: Double, used: Set<String>, family: Map<String, Double>): String {
        used.singleOrNull()?.let { return it }
        val base = family.keys.first()
        if (base == "g") {
            if (used.all { it == "oz" || it == "lb" }) return if (total >= family.getValue("lb")) "lb" else "oz"
            return if (total >= 1000) "kg" else "g"
        }
        if (base == "ml") return if (total >= 1000) "l" else "ml"
        // Spoons: the largest unit used that gives quarters, otherwise the smallest.
        val largest = used.sortedByDescending { family.getValue(it) }
        return largest.find { unit ->
            val quarters = total / family.getValue(unit) * 4
            quarters >= 1 && abs(quarters - quarters.roundToLong()) < 0.01
        } ?: largest.last()
    }

    private fun plural(unit: String, amount: Double) = when {
        amount <= 1.005 -> unit
        unit in listOf("pinch", "bunch", "dash", "glass") -> "${unit}es"
        unit.endsWith("cup") || unit in listOf("clove", "can", "tin", "slice", "sprig", "packet", "stick", "piece", "handful", "spoon") -> "${unit}s"
        else -> unit
    }

    /** Kitchen fractions for counts and spoons, decimals for weights and volumes. */
    fun number(amount: Double, decimal: Boolean = false): String {
        if (abs(amount - amount.roundToLong()) < 0.005 && amount >= 0.5) return amount.roundToLong().toString()
        if (!decimal) {
            val whole = floor(amount).toLong()
            val part = listOf(0.125 to "1/8", 0.25 to "1/4", 1.0 / 3 to "1/3", 0.5 to "1/2", 2.0 / 3 to "2/3", 0.75 to "3/4")
                .find { abs(amount - whole - it.first) < 0.005 }?.second
            if (part != null) return if (whole == 0L) part else "$whole $part"
        }
        val value = BigDecimal(amount)
        val rounded = if (amount >= 100) value.setScale(0, java.math.RoundingMode.HALF_UP) else value.round(MathContext(3))
        return rounded.stripTrailingZeros().toPlainString()
    }

    /**
     * The ingredient lines of free text: those under an "Ingredients" heading, up to the next heading
     * such as "Method". Text without that heading gives nothing rather than a guess.
     */
    fun section(text: String): List<String> {
        val lines = text.lines()
        val start = lines.indexOfFirst { HEADING.matches(it.trim()) }
        if (start < 0) return emptyList()
        return lines.drop(start + 1).takeWhile { !END.matches(it.trim()) }.filter { it.isNotBlank() }.take(MAX_LINES)
    }

    private val HEADING = Regex("(?i)^(#{1,3} *)?\\**ingredients\\**( *\\([^)]*\\))? *:?$")
    private val END = Regex("(?i)^(#{1,3} .*|\\**(method|steps?|instructions?|directions?|preparation|notes?)\\**( *:.*)?)$")

    /** The first whole number in "4", "Serves 4-6" or "4 servings". */
    fun servings(text: String): Int? = Regex("\\d{1,4}").find(text)?.value?.toInt()?.takeIf { it > 0 }
}
