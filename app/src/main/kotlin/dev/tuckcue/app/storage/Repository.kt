package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Search
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** How a finished file copy was recorded: as the item itself, or folded into an identical one. */
data class Completed(val item: Item, val duplicate: Boolean)

/** Every write keeps the item row, its facts and its search entry in one transaction. */
class Repository(val db: TuckCueDatabase, val attachments: AttachmentStore) {
    val items = db.items()
    val reminders = db.reminders()
    private val wantedPrivacy = ConcurrentHashMap<Long, Privacy>()
    private val privacyWrites = Mutex()

    /** Call as the choice is made, so choices are recorded in order; then [writePrivacy] from anywhere. */
    fun choosePrivacy(id: Long, privacy: Privacy) {
        wantedPrivacy[id] = privacy
    }

    /** Writes the latest choice, however late this runs. False if the item no longer exists. */
    suspend fun writePrivacy(id: Long): Boolean = privacyWrites.withLock {
        val wanted = wantedPrivacy[id] ?: return@withLock true
        modify(id) { it.copy(privacy = wanted) } != null
    }

    suspend fun insert(item: Item): Item = db.withWriteTransaction {
        val id = items.insert(item)
        item.copy(id = id).also { reindex(it) }
    }

    /** All rows or none, so a killed process never records half of a batch. */
    suspend fun insertAll(rows: List<Item>): List<Item> = db.withWriteTransaction { rows.map { insert(it) } }

    /**
     * Ends the copy of [rowId] in one transaction, so an interruption leaves either the unfinished row
     * or the finished result. The duplicate check happens inside it: the saved twin cannot be edited
     * or deleted between the check and the merge. Returns null if the row was deleted.
     */
    suspend fun completeCopy(rowId: Long, file: StoredFile, now: Long): Completed? = db.withWriteTransaction {
        val row = items.get(rowId) ?: return@withWriteTransaction null
        val twin = items.bySha(file.sha256, rowId)
        if (twin == null) {
            val saved = row.copy(
                attachment = file.name, sizeBytes = file.size, sha256 = file.sha256, captureStatus = CaptureStatus.SAVED,
            )
            items.update(saved)
            reindex(saved)
            Completed(saved, duplicate = false)
        } else {
            Completed(fold(row, twin, file, now), duplicate = true)
        }
    }

    /** Moves everything the owner attached to [row] onto [twin], then removes [row]. */
    private suspend fun fold(row: Item, twin: Item, file: StoredFile, now: Long): Item {
        // A new row's default is not a choice; only a changed setting may tighten the saved item.
        val chosen = row.privacy.takeIf { it != defaultPrivacy(row.kind) }
        val otherTitle = row.title.takeIf { row.titleEdited && twin.titleEdited && it != twin.title }
        // Whole blocks are compared, so "Pay" is not considered present in "Payment done".
        val notes = listOfNotNull(otherTitle, row.body.takeIf { it.isNotEmpty() })
            .filterNot { "\n\n$it\n\n" in "\n\n${twin.body}\n\n" }
        var kept = twin.copy(
            privacy = minOf(twin.privacy, chosen ?: twin.privacy),
            title = if (row.titleEdited && !twin.titleEdited) row.title else twin.title,
            titleEdited = twin.titleEdited || row.titleEdited,
            body = (listOf(twin.body) + notes).filter { it.isNotEmpty() }.joinToString("\n\n"),
            sourceUrl = twin.sourceUrl ?: row.sourceUrl,
            // If the saved file has gone missing, this identical copy replaces it.
            attachment = twin.attachment?.takeIf(attachments::exists) ?: file.name,
        )
        if (kept.title != twin.title || kept.body != twin.body) {
            kept = kept.copy(revision = twin.revision + 1, updatedAt = now, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
            kept = sourceChanged(twin, kept)
        }
        reminders.move(row.id, twin.id)
        items.unindex(row.id)
        items.delete(row.id)
        items.update(kept)
        reindex(kept)
        return kept
    }

    /** Deletes a copied file only if no row ended up pointing at it. */
    suspend fun discardIfUnused(name: String) {
        if (items.attachmentUses(name) == 0) attachments.delete(name)
    }

    suspend fun update(item: Item) {
        db.withWriteTransaction {
            items.update(item)
            reindex(item)
        }
    }

    /** Applies [change] to the current row. Returns null if the item was deleted meanwhile. */
    suspend fun modify(id: Long, change: (Item) -> Item): Item? = db.withWriteTransaction {
        items.get(id)?.let(change)?.also {
            items.update(it)
            reindex(it)
        }
    }

    /**
     * A user edit: bumps the revision so older analysis results are discarded, and replaces what was
     * derived from the old text in the same transaction, so search never matches the old wording.
     * Resetting the status stops a discarded run from being mistaken for one that crashed. A failed
     * capture keeps its reason: editing a note does not bring the file back.
     */
    suspend fun edit(id: Long, now: Long, change: (Item) -> Item): Item? = db.withWriteTransaction {
        val old = items.get(id) ?: return@withWriteTransaction null
        var edited = change(old).copy(revision = old.revision + 1, updatedAt = now)
        if (old.captureStatus == CaptureStatus.SAVED) {
            edited = edited.copy(analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
        }
        items.update(sourceChanged(old, edited))
        val saved = items.get(id)!!
        reindex(saved)
        saved
    }

    /**
     * When the owner's text changes, AI output about the old text is dropped and dates and amounts
     * are derived again, all inside the caller's transaction.
     */
    private suspend fun sourceChanged(old: Item, new: Item): Item {
        // Facts and AI output come from the body and the file, never the title.
        if (old.body == new.body) return new
        val fresh = new.copy(summary = "", tags = "", aiRevision = 0)
        items.clearFacts(new.id)
        items.addFacts(LocalFacts.of(fresh))
        return fresh
    }

    /**
     * Writes analysis output only if the item still has the analysed [revision].
     * Returns false for a stale or deleted item.
     */
    suspend fun applyAnalysis(id: Long, revision: Int, facts: List<Fact>?, change: (Item) -> Item): Boolean =
        db.withWriteTransaction {
            val current = items.get(id)
            if (current == null || current.revision != revision) return@withWriteTransaction false
            val updated = change(current)
            items.update(updated)
            if (facts != null) {
                items.clearFacts(id)
                items.addFacts(facts)
            }
            reindex(updated)
            true
        }

    suspend fun delete(id: Long) {
        // Read inside the transaction so a file attached a moment ago is not left behind.
        val item = db.withWriteTransaction {
            items.get(id)?.also {
                items.unindex(id)
                items.delete(id)
            }
        }
        item?.attachment?.let(attachments::delete)
    }

    suspend fun search(text: String, limit: Int = 50): Pair<SearchQuery, List<Item>> = Search(db).run(text, limit)

    suspend fun rebuildIndex() {
        db.withWriteTransaction {
            items.clearIndex()
            items.all().forEach { reindex(it) }
        }
    }

    private suspend fun reindex(item: Item) {
        val text = listOf(item.title, item.body, item.sourceUrl.orEmpty(), item.extractedText, item.summary, item.tags)
        items.index(item.id, LocalAnalyzer.normalize(text.joinToString("\n")))
    }
}
