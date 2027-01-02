package dev.tuckcue.app.sources

import dev.tuckcue.app.network.UrlRules
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream

@Serializable
data class Recipe(
    val name: String = "",
    val ingredients: List<String> = emptyList(),
    val steps: List<String> = emptyList(),
    val servings: String = "",
    val minutes: Int = 0,
)

/** What a page actually says. A field the page does not state stays empty. */
data class Page(
    val title: String = "",
    val description: String = "",
    val siteName: String = "",
    val author: String = "",
    val published: String = "",
    val canonical: String = "",
    val image: String? = null,
    /** One block per line: `# ` marks a heading and `- ` a list item. */
    val article: String = "",
    val recipe: Recipe? = null,
    val video: Boolean = false,
    /** The page says the whole article is not free, so only what it sent is kept. */
    val paywalled: Boolean = false,
    val loginWall: Boolean = false,
) {
    val empty get() = title.isEmpty() && description.isEmpty() && article.isEmpty() && recipe == null

    val readingMinutes: Int
        get() = article.split(Regex("\\s+")).count { it.isNotEmpty() }.let { if (it == 0) 0 else (it + 219) / 220 }
}

/** Parses HTML with jsoup. Nothing on the page is executed, and its text is only ever data. */
object WebExtractor {
    private const val MAX_ARTICLE = 200_000
    private const val MIN_ARTICLE = 250
    private const val MAX_LINE = 2_000

    fun extract(bytes: ByteArray, charset: String?, url: String): Page {
        // A wrong or unknown charset name from the server falls back to the page's own declaration.
        val named = charset?.takeIf { runCatching { java.nio.charset.Charset.isSupported(it) }.getOrDefault(false) }
        return extract(Jsoup.parse(ByteArrayInputStream(bytes), named, url))
    }

    fun extract(html: String, url: String): Page = extract(Jsoup.parse(html, url))

    private fun extract(doc: Document): Page {
        fun meta(vararg names: String): String = names.firstNotNullOfOrNull { name ->
            doc.selectFirst("meta[property=$name], meta[name=$name], meta[itemprop=$name]")?.attr("content")?.clean()?.takeIf { it.isNotEmpty() }
        }.orEmpty()

        val nodes = doc.select("script[type=application/ld+json]").flatMap { script ->
            val data = script.data().take(500_000)
            flatten(runCatching { Json.parseToJsonElement(data) }.getOrNull(), 0)
        }
        fun typed(vararg types: String) = nodes.filter { node -> node.types().any { it in types } }
        val recipeNode = typed("Recipe").firstOrNull()
        val article = typed("Article", "NewsArticle", "BlogPosting", "TechArticle", "ScholarlyArticle").firstOrNull()
        val video = typed("VideoObject").firstOrNull()
        val main = recipeNode ?: article ?: video

        val title = meta("og:title", "twitter:title").ifEmpty { main?.text("headline").orEmpty() }
            .ifEmpty { main?.text("name").orEmpty() }.ifEmpty { doc.title().clean() }.take(300)
        val author = sequenceOf(
            names(main?.get("author")),
            meta("author", "article:author").takeUnless { it.startsWith("http", ignoreCase = true) }.orEmpty(),
        ).firstOrNull { it.isNotEmpty() }.orEmpty().take(200)
        val canonical = listOf(doc.selectFirst("link[rel=canonical]")?.attr("abs:href").orEmpty(), meta("og:url"))
            .firstOrNull { it.startsWith("http") && UrlRules.parse(it)?.let(UrlRules::unsafe) == null }.orEmpty()
        val image = sequenceOf(
            doc.selectFirst("meta[property=og:image], meta[name=twitter:image], meta[property=og:image:url]")?.attr("abs:content").orEmpty(),
            imageUrl(main?.get("image")),
            imageUrl(main?.get("thumbnailUrl")),
        ).firstOrNull { it.startsWith("http") }
        val paywalled = nodes.any { it.text("isAccessibleForFree").equals("false", ignoreCase = true) }
        val password = doc.selectFirst("input[type=password]") != null
        val loginTitle = Regex("(?i)^(log ?in|sign ?in)\\b.*").matches(title) ||
            title.equals("Instagram", true) || title.equals("Facebook", true)
        // Recipe markup is read before the page is stripped; a paywalled page's articleBody is not used.
        val recipe = recipeNode?.let(::recipe)
        val text = articleText(doc).ifEmpty {
            if (paywalled) "" else article?.text("articleBody", MAX_ARTICLE).orEmpty().takeIf { it.length >= MIN_ARTICLE }.orEmpty()
        }
        return Page(
            title = title,
            description = meta("og:description", "twitter:description", "description").ifEmpty { main?.text("description").orEmpty() }.take(2_000),
            siteName = meta("og:site_name").ifEmpty { names(article?.get("publisher")) }.take(100),
            author = author,
            published = meta("article:published_time", "datePublished").ifEmpty { main?.text("datePublished").orEmpty() }
                .ifEmpty { video?.text("uploadDate").orEmpty() }.take(40),
            canonical = canonical,
            image = image,
            article = text,
            recipe = recipe,
            video = video != null || meta("og:type").startsWith("video"),
            paywalled = paywalled,
            loginWall = text.isEmpty() && recipe == null && (loginTitle || password && title.isEmpty()),
        )
    }

    /** Public metadata a video or social site publishes for embedding. */
    fun oembed(json: String): Page? {
        val root = runCatching { Json.parseToJsonElement(json) as JsonObject }.getOrNull() ?: return null
        val title = root.text("title").take(300)
        val author = root.text("author_name").take(200)
        if (title.isEmpty() && author.isEmpty()) return null
        return Page(
            title = title,
            siteName = root.text("provider_name").take(100),
            author = author,
            image = root.text("thumbnail_url").takeIf { it.startsWith("https://") },
            video = root.text("type") == "video",
        )
    }

    private val BOILERPLATE = "script, style, noscript, template, svg, iframe, button, select, nav, footer, aside, form, " +
        "[role=navigation], [role=complementary], [aria-hidden=true], [hidden], .comments, #comments, .comment, .advert, .ad, " +
        ".related, .share, .social, .newsletter, .cookie, .breadcrumb, .sidebar"

    /**
     * A small readability heuristic: an explicit article body, else the element whose own paragraphs
     * hold the most text outside links.
     */
    private fun articleText(doc: Document): String {
        val body = doc.body().clone()
        body.select(BOILERPLATE).remove()
        fun prose(element: Element) = element.text().length - element.select("a").sumOf { it.text().length }
        fun score(element: Element) = element.select("p").sumOf(::prose)
        val explicit = body.select("[itemprop=articleBody], article, main, [role=main]").maxByOrNull(::score)
        val root = explicit?.takeIf { score(it) >= MIN_ARTICLE }
            ?: body.select("div, section, td").plus(body).maxByOrNull { block -> block.children().filter { it.tagName() == "p" }.sumOf(::prose) }
            ?: return ""
        val selected = root.select("h1, h2, h3, h4, p, li, blockquote, pre")
        val chosen = selected.toHashSet()
        val out = StringBuilder()
        for (element in selected) {
            // A paragraph inside a list item or quote is already part of its parent's text.
            if (element.parents().any { it != root && it in chosen }) continue
            // Already text: parsing it again would swallow code samples such as "<div>".
            val text = element.text().flat()
            if (text.isEmpty()) continue
            if (element.tagName() == "li" && text.length < 80 && prose(element) < text.length / 3) continue
            val prefix = when {
                element.tagName().startsWith("h") -> "# "
                element.tagName() == "li" -> "- "
                else -> ""
            }
            out.append(prefix).append(text).append('\n')
            if (out.length > MAX_ARTICLE) break
        }
        val result = out.toString().take(MAX_ARTICLE).trim()
        return if (result.lineSequence().filterNot { it.startsWith("# ") }.sumOf { it.length } >= MIN_ARTICLE) result else ""
    }

    private fun recipe(node: JsonObject): Recipe? {
        val ingredients = strings(node["recipeIngredient"] ?: node["ingredients"]).take(100)
        val steps = steps(node["recipeInstructions"], 0).take(100)
        if (ingredients.isEmpty() && steps.isEmpty()) return null
        return Recipe(
            name = node.text("name").take(300),
            ingredients = ingredients,
            steps = steps,
            servings = strings(node["recipeYield"]).lastOrNull().orEmpty().take(60),
            minutes = minutes(node.text("totalTime")).takeIf { it > 0 }
                ?: (minutes(node.text("prepTime")) + minutes(node.text("cookTime"))),
        )
    }

    private fun steps(element: JsonElement?, depth: Int): List<String> = when {
        depth > 3 -> emptyList()
        element is JsonArray -> element.flatMap { steps(it, depth + 1) }
        element is JsonObject -> element["itemListElement"]?.let { steps(it, depth + 1) }
            ?: listOfNotNull(element.text("text", MAX_LINE).ifEmpty { element.text("name", MAX_LINE) }.ifEmpty { null })
        // Some sites put every step in one string of HTML or lines.
        element is JsonPrimitive && element.isString ->
            Jsoup.parse(element.content.replace("</p>", "\n").replace("</li>", "\n").replace("<br", "\n<br")).wholeText()
                .split('\n').map { it.clean().take(MAX_LINE) }.filter { it.isNotEmpty() }
        else -> emptyList()
    }

    /** ISO 8601 durations such as PT1H30M. */
    fun minutes(duration: String): Int {
        val match = Regex("P(?:(\\d{1,3})D)?(?:T(?:(\\d{1,4})H)?(?:(\\d{1,5})M)?(?:\\d+S)?)?").matchEntire(duration.trim().uppercase()) ?: return 0
        val (days, hours, minutes) = match.destructured
        return (days.toIntOrNull() ?: 0) * 1440 + (hours.toIntOrNull() ?: 0) * 60 + (minutes.toIntOrNull() ?: 0)
    }

    private fun flatten(element: JsonElement?, depth: Int): List<JsonObject> = when {
        depth > 4 -> emptyList()
        element is JsonArray -> element.take(100).flatMap { flatten(it, depth + 1) }
        element is JsonObject -> listOf(element) + flatten(element["@graph"], depth + 1) + flatten(element["mainEntity"], depth + 1)
        else -> emptyList()
    }

    private fun JsonObject.types(): List<String> = strings(this["@type"]).map { it.substringAfterLast('/') }

    private fun JsonObject.text(key: String, max: Int = 2_000): String =
        (this[key] as? JsonPrimitive)?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content?.clean(max).orEmpty()

    private fun strings(element: JsonElement?): List<String> = when (element) {
        is JsonArray -> element.flatMap(::strings)
        is JsonPrimitive -> listOfNotNull(element.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content?.clean()?.takeIf { it.isNotEmpty() })
        else -> emptyList()
    }

    private fun names(element: JsonElement?): String = when (element) {
        is JsonArray -> element.map(::names).filter { it.isNotEmpty() }.joinToString(", ")
        is JsonObject -> element.text("name", 200)
        is JsonPrimitive -> element.content.clean(200).takeUnless { it.startsWith("http") }.orEmpty()
        else -> ""
    }

    private fun imageUrl(element: JsonElement?): String = when (element) {
        is JsonArray -> element.firstNotNullOfOrNull { imageUrl(it).ifEmpty { null } }.orEmpty()
        is JsonObject -> element.text("url")
        is JsonPrimitive -> element.content
        else -> ""
    }

    /** Metadata and JSON-LD values often carry markup or entities, which jsoup decodes. */
    private fun String.clean(max: Int = 2_000): String =
        (if ('<' in this || '&' in this) Jsoup.parse(this).text() else this).flat(max)

    /** One line, without control characters. The two joiners Indic scripts need are kept. */
    private fun String.flat(max: Int = 2_000): String =
        replace(CONTROLS, " ").replace(SPACES, " ").trim().take(max)

    private val CONTROLS = Regex("[\\p{Cntrl}\\p{Cf}&&[^\u200C\u200D]]")
    private val SPACES = Regex("\\s+")
}
