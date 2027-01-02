package dev.tuckcue.app.planning

import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Kind
import java.net.URI
import java.time.LocalDate

/** The details offered for each type. All are the owner's to type; none is required. */
data class FieldSpec(val key: String, val label: String, val multiline: Boolean = false)

object EntryTypes {
    private val url = FieldSpec("url", "Link")
    private val year = FieldSpec("year", "Year")
    private val rating = FieldSpec("rating", "My rating")
    private val about = FieldSpec("about", "About", multiline = true)
    private val review = FieldSpec("review", "My review", multiline = true)
    private val price = FieldSpec("price", "Price")
    private val currency = FieldSpec("currency", "Currency, such as INR")
    private fun creator(label: String) = FieldSpec("creator", label)

    fun fields(type: EntryType): List<FieldSpec> = when (type) {
        EntryType.ARTICLE -> listOf(creator("Author"), FieldSpec("date", "Published (yyyy-mm-dd)"), url)
        EntryType.DOCUMENT -> listOf(creator("Author or issuer"), FieldSpec("date", "Date (yyyy-mm-dd)"), about)
        EntryType.MOVIE -> listOf(
            creator("Director"), year, FieldSpec("runtime", "Runtime in minutes"), rating, review, price, currency, about, url,
        )
        EntryType.SERIES -> listOf(
            creator("Creator"), year, FieldSpec("runtime", "Runtime per episode in minutes"), FieldSpec("progress", "Episode reached"),
            rating, review, about, url,
        )
        EntryType.BOOK -> listOf(
            creator("Author"), year, FieldSpec("progress", "Page reached"), rating, review, price, currency, about, url,
        )
        EntryType.STUDY -> listOf(FieldSpec("subject", "Subject"), creator("Author"), url)
        EntryType.RECIPE -> listOf(
            FieldSpec("servings", "Servings"), FieldSpec("ingredients", "Ingredients, one per line", multiline = true),
            FieldSpec("method", "Method, one step per line", multiline = true), creator("Author"), url,
        )
        EntryType.PRODUCT -> listOf(price, currency, rating, review, url)
        EntryType.PLACE -> listOf(
            FieldSpec("address", "Address", multiline = true), FieldSpec("latitude", "Latitude"),
            FieldSpec("longitude", "Longitude"), rating, url,
        )
        EntryType.EVENT -> listOf(FieldSpec("date", "Date (yyyy-mm-dd)"), FieldSpec("address", "Venue", multiline = true), url)
        EntryType.PROJECT -> listOf(FieldSpec("date", "Target date (yyyy-mm-dd)"), FieldSpec("about", "Goal", multiline = true))
        EntryType.MUSIC -> listOf(creator("Artist"), year, rating, review, url)
        EntryType.GUIDE -> listOf(creator("Author"), about, url)
        EntryType.BILL -> listOf(
            creator("Payee"), price.copy(label = "Amount"), currency, FieldSpec("date", "Due (yyyy-mm-dd)"),
            FieldSpec("paidOn", "Paid on (yyyy-mm-dd)"),
        )
        EntryType.CUSTOM -> listOf(FieldSpec(CATEGORY, "Category name"), about, rating, review, url)
    }

    const val CATEGORY = "category"
    const val MAX_CATEGORY = 60

    /** What to call the type of an item: the owner's own name for their categories. */
    fun label(type: EntryType, fields: Map<String, String>): String =
        fields[CATEGORY]?.takeIf { type == EntryType.CUSTOM && it.isNotBlank() } ?: type.label

    /** Owner-named categories in alphabetical order; names that differ only in case are one shelf. */
    fun <T> shelves(rows: List<T>, name: (T) -> String): List<Pair<String, List<T>>> =
        rows.groupBy { name(it).lowercase() }.toSortedMap().values.map { name(it.first()) to it }

    /** Why [value] cannot be saved for [key], or null. Blank is always allowed. */
    fun problem(key: String, value: String, fields: Map<String, String>): String? {
        val text = value.trim()
        if (key == "latitude" || key == "longitude") {
            if (text.isEmpty()) {
                val other = fields[if (key == "latitude") "longitude" else "latitude"].orEmpty()
                return if (other.isBlank()) null else "Enter both coordinates, or neither."
            }
            val limit = if (key == "latitude") 90 else 180
            return if (Places.degrees(text, limit) == null) "A number from -$limit to $limit." else null
        }
        if (text.isEmpty()) return null
        return when (key) {
            "year" -> "A year such as 2024.".takeUnless { Regex("\\d{4}").matches(text) }
            "servings" -> "A whole number from 1 to 1000.".takeUnless { text.toIntOrNull() in 1..1000 }
            "price" -> "Digits only, such as 2499 or 19.99.".takeUnless { Regex("\\d{1,12}(\\.\\d{1,2})?").matches(text) }
            "currency" -> "A three-letter code such as INR.".takeUnless { Regex("[A-Za-z]{3}").matches(text) }
            "date", "paidOn" -> "A date as yyyy-mm-dd.".takeUnless { day(text) != null }
            "runtime" -> "Whole minutes, such as 110.".takeUnless { Regex("[1-9]\\d{0,4}").matches(text) }
            else -> null
        }
    }

    fun day(text: String): Long? = runCatching { LocalDate.parse(text.trim()).toEpochDay() }.getOrNull()

    fun statusLabel(type: EntryType, status: EntryStatus): String {
        val (want, active, done) = when (type) {
            EntryType.MOVIE, EntryType.SERIES -> Triple("Want to watch", "Watching", "Watched")
            EntryType.BOOK, EntryType.ARTICLE, EntryType.DOCUMENT -> Triple("Want to read", "Reading", "Read")
            EntryType.STUDY -> Triple("To study", "Studying", "Studied")
            EntryType.RECIPE -> Triple("Want to cook", "Cooking", "Cooked")
            EntryType.PRODUCT -> Triple("Wishlist", "Deciding", "Bought")
            EntryType.PLACE -> Triple("Want to go", "Planning", "Visited")
            EntryType.EVENT -> Triple("Interested", "Going", "Done")
            EntryType.PROJECT -> Triple("Someday", "Active", "Finished")
            EntryType.MUSIC -> Triple("Want to listen", "Listening", "Listened")
            EntryType.GUIDE -> Triple("To try", "Following", "Done")
            EntryType.BILL -> Triple("To pay", "Part paid", "Paid")
            EntryType.CUSTOM -> Triple("Want", "In progress", "Done")
        }
        return when (status) {
            EntryStatus.WANT -> want
            EntryStatus.ACTIVE -> active
            EntryStatus.DONE -> done
        }
    }

    /** A guess from what is already known. It is only ever offered, never applied by itself. */
    fun suggest(kind: Kind, link: String?, hasRecipe: Boolean, hasArticle: Boolean, text: String): EntryType? {
        val uri = link?.let { runCatching { URI(it.trim()) }.getOrNull() }
        val host = uri?.host?.lowercase()?.removePrefix("www.").orEmpty()
        return when {
            hasRecipe || Ingredients.section(text).isNotEmpty() -> EntryType.RECIPE
            host == "imdb.com" || host == "letterboxd.com" -> EntryType.MOVIE
            host == "goodreads.com" || host == "openlibrary.org" -> EntryType.BOOK
            host == "maps.app.goo.gl" || host == "openstreetmap.org" || host == "maps.google.com" -> EntryType.PLACE
            kind == Kind.PDF || kind == Kind.FILE -> EntryType.DOCUMENT
            hasArticle -> EntryType.ARTICLE
            else -> null
        }
    }
}
