package dev.tuckcue.app.analysis

import dev.tuckcue.app.network.Category
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Source
import dev.tuckcue.app.storage.SourceText
import java.security.MessageDigest

/** Builds the exact text a request would carry. */
object Outgoing {
    /** Leaves room for the reply inside Groq's free 8,000 tokens a minute. */
    const val MAX_CONTENT_TOKENS = 4_000L

    /** A cautious estimate: four ASCII characters to a token, and one for every other character. */
    fun tokens(text: String): Long {
        var ascii = 0L
        var other = 0L
        for (char in text) if (char.code < 128) ascii++ else other++
        return ascii / 4 + other
    }

    /** The start of [text] that fits, and whether anything was left out. */
    fun fit(text: String): Pair<String, Boolean> {
        if (tokens(text) <= MAX_CONTENT_TOKENS) return text to false
        var ascii = 0L
        var other = 0L
        var end = 0
        while (end < text.length) {
            if (text[end].code < 128) ascii++ else other++
            if (ascii / 4 + other > MAX_CONTENT_TOKENS) break
            end++
        }
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end) to true
    }

    /** Only what the public page said: never the owner's notes. */
    fun page(source: Source, identifiers: Boolean = true): String {
        val recipe = SourceText.recipe(source.recipe, identifiers)
        return listOf(
            source.title, source.siteName, source.author, source.published, source.description,
            recipe.joinToString("\n"), source.article,
        ).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    /**
     * What the preview starts with. [identifiers] is false for a private item: no title, file names or
     * links go with it.
     */
    fun item(item: Item, source: Source?, attachments: List<Attachment>, includeNotes: Boolean, identifiers: Boolean): String {
        val fromPage = source?.takeIf { it.hasContent }?.let {
            if (identifiers) page(it) else page(it.copy(title = "", siteName = "", author = "", published = ""), identifiers = false)
        }.orEmpty()
        // For a link the notes are the owner's words around it; for everything else they are the content.
        val notes = item.body.takeIf { item.kind != Kind.URL || includeNotes }?.takeIf { it != item.sourceUrl }.orEmpty()
        val parts = listOf(
            item.title.takeIf { identifiers && fromPage.isEmpty() }.orEmpty(), fromPage, notes,
            item.extractedText,
        ) + attachments.mapNotNull { it.extractedText }
        return parts.filter { it.isNotBlank() }.distinct().joinToString("\n\n")
    }

    fun category(source: Source): Category = when {
        source.recipe.isNotEmpty() -> Category.RECIPE
        source.video -> Category.VIDEO
        source.article.isNotEmpty() -> Category.ARTICLE
        else -> Category.WEBPAGE
    }

    fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
