package dev.tuckcue.app.sources

import dev.tuckcue.app.capture.SharedText
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI

data class ImportCandidate(
    val url: String,
    val title: String = "",
    /** Outermost first. */
    val folder: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    /** Already saved, or listed earlier in this file. */
    val duplicate: Boolean = false,
)

/**
 * [skipped] counts entries that are not web links; [truncated] that the list was cut at the limit.
 * [problems] says which rows of a table were skipped, and why.
 */
data class Parsed(
    val candidates: List<ImportCandidate>,
    val skipped: Int,
    val truncated: Boolean,
    val problems: List<RowProblem> = emptyList(),
)

/** Reads a browser's bookmark export (the Netscape HTML format) or a plain list of links. */
object BookmarkParser {
    const val MAX_LINKS = 5_000
    private const val MAX_DEPTH = 6

    fun parse(text: String): Parsed {
        val start = text.take(4_096)
        val html = start.contains("NETSCAPE-Bookmark-file", ignoreCase = true) ||
            Regex("(?i)<(dl|a\\s[^>]*href|html)\\b").containsMatchIn(start)
        val (found, skipped) = if (html) bookmarks(text) else list(text)
        return Parsed(found.take(MAX_LINKS), skipped, found.size > MAX_LINKS)
    }

    private fun bookmarks(html: String): Pair<List<ImportCandidate>, Int> {
        var skipped = 0
        val found = Jsoup.parse(html).select("a[href]").mapNotNull { link ->
            val url = web(link.attr("href"))
            if (url == null) {
                skipped++
                null
            } else {
                ImportCandidate(
                    url,
                    link.text().trim().take(120),
                    folders(link),
                    link.attr("tags").split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(20),
                )
            }
        }
        return found to skipped
    }

    /** Each list a link sits in is named by the heading just before it. */
    private fun folders(link: Element): List<String> = link.parents()
        .filter { it.tagName() == "dl" }
        .mapNotNull { list ->
            val heading = list.previousElementSibling()?.takeIf { it.tagName() == "h3" }
                ?: list.parent()?.takeIf { it.tagName() == "dt" }?.children()?.firstOrNull { it.tagName() == "h3" }
            heading?.text()?.trim()?.take(80)?.ifEmpty { null }
        }
        .asReversed()
        .take(MAX_DEPTH)

    private fun list(text: String): Pair<List<ImportCandidate>, Int> {
        var skipped = 0
        val found = text.lineSequence().flatMap { line ->
            val urls = SharedText.urls(line).mapNotNull(::web)
            if (urls.isEmpty()) {
                if (line.isNotBlank()) skipped++
                emptyList()
            } else {
                // Words beside a single link are its title.
                val title = if (urls.size == 1) {
                    line.replace(SharedText.urls(line).first(), " ").replace(Regex("\\s+"), " ").trim(' ', '-', '*', '•', ':', '|', '·').take(120)
                } else {
                    ""
                }
                urls.map { ImportCandidate(it, title) }
            }
        }.toList()
        return found to skipped
    }

    /** [url] trimmed, if it is an http or https link of reasonable length. */
    fun web(url: String): String? = url.trim().takeIf { value ->
        value.length <= 2_048 && runCatching {
            val uri = URI(value)
            (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.rawAuthority.isNullOrEmpty()
        }.getOrDefault(false)
    }
}
