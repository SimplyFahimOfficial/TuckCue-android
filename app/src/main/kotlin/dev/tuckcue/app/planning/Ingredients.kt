package dev.tuckcue.app.planning

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/** One recipe line. A null [quantity] means no amount could be read, so none is shown. */
data class Ingredient(val quantity: Double?, val unit: String, val name: String)

/** The lines of one recipe and how much to multiply them by. */
data class RecipeLines(val lines: List<String>, val factor: Double = 1.0)

/**
 * Reads ingredient lines and adds up the ones that can honestly be added. Anything ambiguous (a range,
 * "2 x 400 g", "1 cup plus 2 tbsp") is kept as written, without an amount.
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
    private val MORE = Regex("(?i)^ ?(?:[-–—~+/]|[x×*]|to\\b|or\\b|and\\b|plus\\b|&) ?(?:\\d|$F|a\\b|an\\b|half\\b)")

    private val UNITS: Map<String, String> = buildMap {
        fun add(unit: String, vararg words: String) = (words.toList() + unit).forEach { put(it, unit) }
        add("mg", "milligram", "milligrams")
        add("g", "gram", "grams", "gm", "gms", "gr")
        add("kg", "kgs", "kilogram", "kilograms", "kilo", "kilos")
        add("ml", "millilitre", "millilitres", "milliliter", "milliliters", "mls")
        add("l", "litre", "litres", "liter", "liters", "ltr")
        add("tsp", "tsps", "teaspoon", "teaspoons")
        add("tbsp", "tbsps", "tbs", "tablespoon", "tablespoons")
        add("cup", "cups")
        add("oz", "ounce", "ounces")
        add("lb", "lbs", "pound", "pounds")
        listOf("pinch", "bunch", "dash").forEach { add(it, "${it}es") }
        listOf("clove", "can", "tin", "slice", "sprig", "packet", "stick", "piece", "handful").forEach { add(it, "${it}s") }
    }

    /** Units in one family add up; each is a multiple of the family's first. */
    private val FAMILIES = listOf(
        mapOf("g" to 1.0, "mg" to 0.001, "kg" to 1000.0),
        mapOf("ml" to 1.0, "l" to 1000.0),
        // US spoon measures: 1 tbsp is 3 tsp and 1 cup is 16 tbsp.
        mapOf("tsp" to 1.0, "tbsp" to 3.0, "cup" to 48.0),
    )

    private val EQUIVALENT = Regex("\\([^)]*\\d ?(?:g|kg|ml|l|oz|lb)\\b[^)]*\\)")

    private fun measured(unit: String) = FAMILIES.any { unit in it }

    private fun weighed(unit: String) = measured(unit) || unit == "oz" || unit == "lb"

    /** Another weight or volume later in the line, as in "1 kg 500 g": neither one is the amount. */
    private val SECOND = Regex(
        "(?i)(?:\\d|$F) ?(?:${UNITS.filterValues(::weighed).keys.joinToString("|")})(?![\\p{L}\\d])",
    )
    private val BRACKETED = Regex("\\([^)]*\\)")
    private val PACKAGES = setOf("can", "tin", "packet", "bunch")
    private val JOINED = Regex("(?i)\\b(?:and|plus|with)\\b|[+&]")

    /** Null for a blank line or a sub-heading such as "For the sauce:". */
    fun parse(line: String): Ingredient? {
        val text = line.replace(MARKER, "").replace('⁄', '/').replace(Regex("\\s+"), " ").trim().take(MAX_LINE)
        if (text.isEmpty() || text.startsWith("#") || text.endsWith(":")) return null
        val asWritten = Ingredient(null, "", text)
        val number = NUMBER.find(text) ?: return asWritten
        val quantity = value(number.groupValues)?.takeIf { it > 0 } ?: return asWritten
        var rest = text.substring(number.range.last + 1)
        if (MORE.containsMatchIn(rest)) return asWritten
        val word = Regex("^ ?([A-Za-z]+)\\.?(?=[ (,]|$)").find(rest)
        var unit = word?.let { UNITS[it.groupValues[1].lowercase()] }.orEmpty()
        // "2nd", "2%" or "1/2-inch" are not amounts of anything.
        if (unit.isEmpty() && rest.isNotEmpty() && rest[0] != ' ' && rest[0] != '(') return asWritten
        // "2 cans 400 g" counts cans, so one weight there is only their size, unless it is joined on as something else.
        val later = rest.replace(BRACKETED, " ")
        val weights = SECOND.findAll(later).toList()
        val size = unit in PACKAGES && weights.size == 1 && !JOINED.containsMatchIn(later.take(weights[0].range.first))
        if (weights.isNotEmpty() && !size) return asWritten
        if (unit.isNotEmpty()) {
            var after = rest.substring(word!!.range.last + 1).trim()
            if (MORE.containsMatchIn(after) || after.startsWith("/")) return asWritten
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

    /** One line for each distinct ingredient and kind of unit, in the order first met. */
    fun combine(recipes: List<RecipeLines>): List<String> {
        class Sum(var name: String, val family: Map<String, Double>) {
            var total: Double? = null
            val units = LinkedHashSet<String>()
        }
        val sums = LinkedHashMap<Pair<String, String>, Sum>()
        for (recipe in recipes) {
            for (line in recipe.lines.take(MAX_LINES)) {
                var read = parse(line) ?: continue
                // "1 cup flour (120 g)": the bracketed amount would be wrong once scaled.
                if (recipe.factor != 1.0 && measured(read.unit)) {
                    read = read.copy(name = read.name.replace(EQUIVALENT, "").trim())
                }
                if (read.quantity == null && recipe.factor != 1.0 && read.name.any { it.isDigit() || it in FRACTIONS }) {
                    read = read.copy(name = "${read.name} (not scaled)")
                }
                val family = FAMILIES.find { read.unit in it } ?: mapOf(read.unit to 1.0)
                val kind = if (read.quantity == null) "?" else family.keys.first()
                val sum = sums.getOrPut(key(read.name) to kind) { Sum(read.name, family) }
                // Of "tomato" and "tomatoes", the total reads as the plural.
                if (read.name.length > sum.name.length) sum.name = read.name
                read.quantity?.let {
                    sum.total = (sum.total ?: 0.0) + it * recipe.factor * sum.family.getValue(read.unit)
                    sum.units += read.unit
                }
            }
        }
        return sums.values.map { sum ->
            val total = sum.total ?: return@map sum.name
            val unit = displayUnit(total, sum.units, sum.family)
            val amount = total / sum.family.getValue(unit)
            listOf(number(amount, decimal = sum.family.keys.first() in listOf("g", "ml")), plural(unit, amount), sum.name)
                .filter { it.isNotEmpty() }.joinToString(" ")
        }
    }

    private fun displayUnit(total: Double, used: Set<String>, family: Map<String, Double>): String {
        used.singleOrNull()?.let { return it }
        val base = family.keys.first()
        if (base == "g") return if (total >= 1000) "kg" else "g"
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
        unit in listOf("pinch", "bunch", "dash") -> "${unit}es"
        unit in listOf("cup", "clove", "can", "tin", "slice", "sprig", "packet", "stick", "piece", "handful") -> "${unit}s"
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
