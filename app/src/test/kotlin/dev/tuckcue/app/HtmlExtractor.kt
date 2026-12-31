package dev.tuckcue.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * M0 experiment only, kept in test sources: the app ships no page fetching yet. M5 moves it into
 * main together with the SSRF, redirect and size limits a fetcher needs.
 */
data class PageSummary(
    val title: String,
    val description: String,
    val image: String?,
    val types: List<String>,
    val ingredients: List<String>,
    val text: String,
)

object HtmlExtractor {
    fun extract(html: String, baseUrl: String): PageSummary {
        val doc = Jsoup.parse(html, baseUrl)
        fun meta(name: String) = doc.selectFirst("meta[property=$name], meta[name=$name]")?.attr("content")?.takeIf { it.isNotBlank() }

        val nodes = doc.select("script[type=application/ld+json]").flatMap { script ->
            flatten(runCatching { Json.parseToJsonElement(script.data()) }.getOrNull())
        }
        fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.content
        val types = nodes.mapNotNull { it.string("@type") }
        val ingredients = nodes.flatMap { node ->
            (node["recipeIngredient"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        }

        doc.select("script, style, nav, header, footer, aside, form, noscript").remove()
        // Readability heuristic: an explicit article, else the block whose paragraphs hold the most text.
        val article: Element? = doc.selectFirst("article, main")
            ?: doc.select("div, section").maxByOrNull { block -> block.select("> p").sumOf { it.text().length } }
        val text = article?.select("h1, h2, h3, p, li")?.joinToString("\n") { it.text() }
            ?.ifBlank { null } ?: doc.body().text()

        return PageSummary(
            title = meta("og:title") ?: doc.title(),
            description = meta("og:description") ?: meta("description").orEmpty(),
            image = meta("og:image"),
            types = types,
            ingredients = ingredients,
            text = text,
        )
    }

    private fun flatten(element: JsonElement?): List<JsonObject> = when (element) {
        is JsonArray -> element.flatMap { flatten(it) }
        is JsonObject -> listOf(element) + flatten(element["@graph"])
        else -> emptyList()
    }
}
