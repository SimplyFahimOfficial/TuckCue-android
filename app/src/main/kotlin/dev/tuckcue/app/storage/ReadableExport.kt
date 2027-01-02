package dev.tuckcue.app.storage

import dev.tuckcue.app.planning.EntryTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * An UNENCRYPTED copy for reading outside TuckCue: one Markdown file per item, the original files,
 * and an index in JSON. It cannot be restored; only the encrypted backup can. Trash is left out.
 * With [export]'s chosen ids, only those items, and of the plans and links only what concerns them.
 */
class ReadableExport(private val repository: Repository) {

    /** Returns how many files could not be read and are missing. */
    suspend fun export(output: OutputStream, only: Set<Long>? = null): Int = withContext(Dispatchers.IO) {
        var unreadable = 0
        ZipOutputStream(output).use { zip ->
            val folders = repository.library.folders().associateBy { it.id }
            val items = repository.items.all().filter { it.deletedAt == null && (only == null || it.id in only) }
            val index = buildJsonArray {
                for (item in items) {
                    val collections = repository.library.collectionsOf(item.id).map { it.name }
                    val reminders = repository.reminders.forItem(item.id)
                    val base = "items/${item.id}-${safeName(item.title)}"
                    val text = buildString {
                        appendLine("# ${item.title}\n")
                        if (item.body.isNotEmpty()) appendLine(item.body)
                        item.sourceUrl?.let { appendLine("\nSource: $it") }
                        if (item.extractedText.isNotEmpty()) appendLine("\n## Text read from the file\n\n${item.extractedText}")
                        repository.online.source(item.id)?.takeIf { it.hasContent }?.let { page ->
                            appendLine("\n## Retrieved page: ${page.title}\n")
                            listOf(page.description, SourceText.recipe(page.recipe).joinToString("\n"), page.article)
                                .filter { it.isNotEmpty() }.forEach { appendLine("$it\n") }
                        }
                        if (item.summary.isNotEmpty()) appendLine("\n## AI summary\n\n${item.summary}")
                        EntryFields.read(item.custom).takeIf { it.isNotEmpty() }?.let { fields ->
                            appendLine("\n## Custom fields\n")
                            fields.forEach { (key, value) -> appendLine("$key: $value") }
                        }
                        repository.knowledge.entry(item.id)?.let { entry ->
                            val type = EntryTypes.label(entry.type, EntryFields.read(entry.fields))
                            appendLine("\n## $type${entry.status?.let { " (${it.name.lowercase()})" }.orEmpty()}\n")
                            EntryFields.read(entry.fields).forEach { (key, value) -> appendLine("$key: $value") }
                        }
                        val read = repository.knowledge.segments(item.id)
                        if (read.isNotEmpty()) {
                            appendLine("\n## Transcript and located text\n")
                            read.forEach { segment ->
                                val at = segment.startMs?.let { "[${it / 60_000}:${"%02d".format(it / 1000 % 60)}] " }
                                    ?: segment.page?.let { "[page $it] " }.orEmpty()
                                appendLine(at + segment.text)
                            }
                        }
                        val cards = repository.knowledge.cards(item.id)
                        if (cards.isNotEmpty()) {
                            appendLine("\n## Study cards\n")
                            cards.forEach { appendLine("Q: ${it.front}\nA: ${it.back}\n") }
                        }
                        reminders.forEach { appendLine("\nReminder: ${it.text} at ${Instant.ofEpochMilli(it.nextAt)} (${it.state.name.lowercase()})") }
                    }
                    zip.putNextEntry(ZipEntry("$base.md"))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                    val files = listOfNotNull(item.attachment?.let { it to safeName(item.title) + extension(item.mime) }) +
                        repository.library.attachments(item.id).map { it.file to safeName(it.name) } +
                        listOfNotNull(item.cover?.let { it to "cover.jpg" })
                    files.forEachIndexed { number, (stored, name) ->
                        if (!zip.file("$base-files/${number + 1}-$name", stored)) unreadable++
                    }
                    addJsonObject {
                        put("id", item.id)
                        put("kind", item.kind.name)
                        put("title", item.title)
                        put("created", Instant.ofEpochMilli(item.createdAt).toString())
                        put("folder", item.folderId?.let { folders[it]?.name })
                        put("collections", collections.joinToString(", "))
                        put("private", repository.effectivePrivacy(item) == Privacy.PRIVATE)
                        put("done", item.completedAt != null)
                        put("tags", Tags.list(item.userTags).joinToString(", "))
                        put("favourite", item.favorite)
                        put("archived", item.archivedAt != null)
                        put("due", item.dueDay?.let { LocalDate.ofEpochDay(it).toString() })
                        put("start", item.startDay?.let { LocalDate.ofEpochDay(it).toString() })
                        put("file", "$base.md")
                    }
                }
            }
            val plans = repository.knowledge.planEntries().filter { only == null || it.itemId in only }
            if (plans.isNotEmpty()) {
                zip.putNextEntry(ZipEntry("plans.md"))
                zip.write(
                    plans.joinToString("\n") { entry ->
                        val day = entry.day?.let { LocalDate.ofEpochDay(it).toString() + " " }.orEmpty()
                        "${entry.plan}: $day${entry.note}"
                    }.toByteArray(),
                )
                zip.closeEntry()
            }
            val titles = items.associate { it.id to "${it.title} (item ${it.id})" }
            val memberships = repository.library.memberships().groupBy { it.collectionId }
            val created = items.associate { it.id to it.createdAt }
            val collections = mutableListOf<String>()
            for (collection in repository.library.collections()) {
                val members = memberships[collection.id].orEmpty().filter { it.itemId in titles }
                // A selection says nothing about collections it has nothing from.
                if (only != null && members.isEmpty()) continue
                collections += "## ${collection.name}\n"
                // The order the app lists them in: the owner's places, then newest first.
                members
                    .sortedWith(compareBy<Membership> { it.position }.thenByDescending { created[it.itemId] })
                    .forEach { collections += "- ${titles[it.itemId]}" }
                collection.cover?.let {
                    if (!zip.file("collections/${collection.id}-${safeName(collection.name)}.jpg", it)) unreadable++
                }
            }
            val links = repository.knowledge.relations().mapNotNull { link ->
                val from = titles[link.fromId] ?: return@mapNotNull null
                val to = titles[link.toId] ?: return@mapNotNull null
                "$from: ${link.kind.name.lowercase().replace('_', ' ')}: $to"
            }
            // Saved searches are about the whole library, so they stay out of a selection.
            val searches = if (only != null) emptyList() else repository.knowledge.savedSearches().map { "${it.name}: ${it.query}" }
            for ((name, lines) in listOf("links.md" to links, "searches.md" to searches, "collections.md" to collections)) {
                if (lines.isEmpty()) continue
                zip.putNextEntry(ZipEntry(name))
                zip.write(lines.joinToString("\n").toByteArray())
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("index.json"))
            zip.write(index.toString().toByteArray())
            zip.closeEntry()
        }
        unreadable
    }

    /** False, with nothing written, if the stored file cannot be read. */
    private fun ZipOutputStream.file(entry: String, stored: String): Boolean {
        // Opened and fully read first, so a damaged file leaves no half entry behind.
        if (runCatching { repository.attachments.read(stored).use { it.copyTo(Discard) } }.isFailure) return false
        putNextEntry(ZipEntry(entry))
        repository.attachments.read(stored).use { it.copyTo(this) }
        closeEntry()
        return true
    }

    companion object {
        /** No separators or control characters, so an entry can never escape the folder it is unzipped into. */
        fun safeName(name: String): String =
            name.replace(Regex("[^\\p{L}\\p{M}\\p{N} ._-]+"), "_").trim(' ', '.').take(60).ifEmpty { "item" }

        private fun extension(mime: String?) = when (mime) {
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "application/pdf" -> ".pdf"
            "text/plain" -> ".txt"
            "video/mp4" -> ".mp4"
            else -> ""
        }
    }
}

/** OutputStream.nullOutputStream() is not available on every supported release. */
private object Discard : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}
