package dev.tuckcue.app.extract

import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.ui.Markdown
import java.time.Instant
import java.time.ZoneId

/** Everything read out of an item: its own text, the text of its file, and of its added files. */
object LocalFacts {
    /** [Item.meta] of a saved answer. Its words are quotations, so no facts are read from them. */
    const val SAVED_ANSWER = "Saved answer"

    /** Below this the text of a picture is shown as uncertain. */
    const val HARD_TO_READ = "The text was hard to read. Check dates and amounts against the original."

    /** The title is the owner's words only if typed; a file name such as Screenshot_2027-01-01 is not. */
    private fun own(item: Item): String {
        val title = item.title.takeIf { item.titleEdited && it !in item.body }.orEmpty()
        return if (title.isEmpty()) item.body else "$title\n${item.body}"
    }

    /** All the text facts may quote, normalised, to tell whether an old decision still has a source. */
    fun source(item: Item, attachments: List<Attachment>): String = LocalAnalyzer.normalize(
        (listOf(own(item), item.extractedText) + attachments.map { it.extractedText.orEmpty() }).joinToString("\n"),
    )

    fun of(item: Item, extractedText: String = item.extractedText, hardToRead: Boolean = item.analysisNote == HARD_TO_READ): List<Fact> =
        if (item.meta == SAVED_ANSWER) {
            emptyList()
        } else {
            read(item, own(item), low = false, actionsFrom = Markdown.openText(own(item)), owners = true) +
                spoken(extractedText, item.mime, item.title).let { read(item, it, low = hardToRead, actionsFrom = it, owners = false) }
        }

    fun ofAttachments(item: Item, attachments: List<Attachment>): List<Fact> = attachments.flatMap {
        val text = spoken(it.extractedText.orEmpty(), it.mime, it.name)
        read(item, text, low = it.note == HARD_TO_READ, actionsFrom = text, owners = false)
    }

    private val CUE = Regex("(?m)^\\d+:\\d{2} ")

    /** A subtitle line leads with when it is shown, which is neither a time of day nor part of a task. */
    private fun spoken(text: String, mime: String?, name: String) =
        if (Documents.isSubtitles(mime, name)) text.replace(CUE, "") else text

    fun key(type: FactType, text: String, quote: String) =
        "$type|${LocalAnalyzer.normalize(text).lowercase()}|${LocalAnalyzer.normalize(quote).lowercase()}"

    private fun read(item: Item, text: String, low: Boolean, actionsFrom: String, owners: Boolean): List<Fact> {
        if (text.isBlank()) return emptyList()
        // Only the owner's own writing is safely dated by its creation time.
        // A file's "tomorrow" was not written when the note around it was.
        val reference = if (owners && (item.kind == Kind.NOTE || item.kind == Kind.TASK)) {
            Instant.ofEpochMilli(item.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        } else {
            null
        }
        val analysis = LocalAnalyzer.analyze(text, reference)
        fun fact(type: FactType, value: Long, shown: String, quote: String, unsure: Boolean, currency: String? = null, minutes: Int? = null) =
            Fact(
                itemId = item.id, type = type, value = value, currency = currency, quote = quote, text = shown,
                minutes = minutes, low = low || unsure, key = key(type, shown, quote),
            )
        // Ticked checklist lines are finished, so suggestions come from the open text only.
        val actions = if (actionsFrom == text) analysis.actions else LocalAnalyzer.analyze(actionsFrom, reference).actions
        return analysis.dates.mapNotNull { hit ->
            hit.date?.let { fact(FactType.DATE, it.toEpochDay(), hit.dateText, hit.quote.ifEmpty { hit.dateText }, hit.note != null) }
        } + analysis.amounts.map {
            fact(FactType.AMOUNT, it.minor, it.text, it.quote, it.unsure, currency = it.currency)
        } + analysis.times.map {
            fact(FactType.TIME, (it.time.hour * 60 + it.time.minute).toLong(), it.text, it.quote, false)
        } + analysis.contacts.map {
            fact(it.type, 0, it.text, it.quote, it.type == FactType.ADDRESS)
        } + actions.take(20).map {
            fact(
                FactType.ACTION, it.due?.date?.toEpochDay() ?: NO_DAY, it.text, it.text,
                it.due != null && (it.due.date == null || it.due.note != null),
                minutes = it.time?.let { time -> time.hour * 60 + time.minute },
            )
        }
    }
}
