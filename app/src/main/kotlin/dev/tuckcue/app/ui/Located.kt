package dev.tuckcue.app.ui

import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.SegmentKind

/** Where in one of an item's files something was found, as a route carries it after "@". */
data class Place(val attachmentId: Long, val page: Int? = null, val ms: Long? = null, val region: String? = null) {
    fun encode() = "$attachmentId;" + when {
        page != null -> "p$page"
        ms != null -> "t$ms"
        else -> "r$region"
    }

    companion object {
        fun parse(text: String): Place? = runCatching {
            val (file, at) = text.split(';', limit = 2)
            val value = at.drop(1)
            when (at.first()) {
                'p' -> Place(file.toLong(), page = value.toInt())
                't' -> Place(file.toLong(), ms = value.toLong())
                'r' -> Place(file.toLong(), region = value)
                else -> null
            }
        }.getOrNull()

        /** The "Page N · " or "m:ss · " that search puts before a match inside a page or recording. */
        private val LEAD = Regex("^(?:Page (\\d+)|(\\d+):(\\d\\d)) · ")

        private fun flat(text: String) = text.replace(Regex("\\s+"), " ").trim()

        /** The page, moment or area [quote] (a search snippet or a quoted passage) comes from, if any. */
        fun of(segments: List<ContentSegment>, quote: String): Place? {
            val lead = LEAD.find(quote)
            val words = flat(quote.substring(lead?.value?.length ?: 0).trim('…', ' '))
            val (page, minutes, seconds) = lead?.destructured?.toList() ?: listOf("", "", "")
            // An AI's guess about a picture is not the item's own words until the owner corrects it.
            val located = segments.filter {
                (it.page != null || it.startMs != null || it.region != null) && (it.kind != SegmentKind.VISION || it.edited)
            }
            val candidates = when {
                page.isNotEmpty() -> located.filter { it.page == page.toInt() }
                minutes.isNotEmpty() -> located.filter { it.startMs?.div(1000) == minutes.toLong() * 60 + seconds.toLong() }
                else -> located
            }
            if (words.isEmpty()) return null
            val hit = candidates.firstOrNull { flat(it.text).contains(words, ignoreCase = true) }
                // The lead already names the place; without one, the quote may run across several.
                ?: candidates.firstOrNull().takeIf { lead != null }
                ?: candidates.firstOrNull { flat(it.text).let { text -> text.length >= 12 && words.contains(text, ignoreCase = true) } }
                ?: return null
            return when {
                hit.page != null -> Place(hit.attachmentId, page = hit.page)
                hit.startMs != null -> Place(hit.attachmentId, ms = hit.startMs)
                else -> Place(hit.attachmentId, region = hit.region)
            }
        }

        /** As [of], falling back to the word the search highlighted when the snippet spans paragraphs. */
        fun of(segments: List<ContentSegment>, snippet: Snippet): Place? = of(segments, snippet.text)
            ?: snippet.highlights.firstOrNull()?.let { of(segments, snippet.text.substring(it.first, it.last + 1)) }
    }
}
