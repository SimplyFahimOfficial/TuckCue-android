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
    val library = db.library()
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
        // A row trashed while copying stays in the trash; merging it would act on the saved twin.
        val twin = if (row.deletedAt == null) items.bySha(file.sha256, rowId) else null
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
        // A private folder or collection on the row being folded in must survive losing its folder.
        val contained = effectivePrivacy(row.copy(privacy = Privacy.PUBLIC)) == Privacy.PRIVATE
        val chosen = if (contained) Privacy.PRIVATE else row.privacy.takeIf { it != defaultPrivacy(row.kind) }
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
        library.moveAttachments(row.id, twin.id)
        library.collectionsOf(row.id).forEach { library.join(it.id, twin.id) }
        if (kept.folderId == null) kept = kept.copy(folderId = row.folderId)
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
    suspend fun applyAnalysis(id: Long, revision: Int, facts: List<Fact>?, change: suspend (Item) -> Item): Boolean =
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

    /** Removes the item for good, with every file, reminder and draft it owns. */
    suspend fun delete(id: Long) {
        deleteIf(id) { true }
    }

    /**
     * Permanent deletion of an item that is still in the trash, and has been since before [before].
     * False leaves everything as it was: the item was restored, or trashed again, after it was listed.
     */
    suspend fun deleteTrashed(id: Long, before: Long): Boolean = deleteIf(id) { it.deletedAt != null && it.deletedAt < before }

    /** [eligible] is checked in the transaction that deletes, so nothing can change in between. */
    private suspend fun deleteIf(id: Long, eligible: (Item) -> Boolean): Boolean {
        // Read inside the transaction so a file attached a moment ago is not left behind.
        val files = db.withWriteTransaction {
            val item = items.get(id)?.takeIf(eligible) ?: return@withWriteTransaction null
            val files = listOfNotNull(item.attachment) + library.attachments(id).map { it.file }
            library.dropDraft(id)
            items.unindex(id)
            items.delete(id)
            files.filter { items.attachmentUses(it) == 0 }
        }
        files?.forEach(attachments::delete)
        return files != null
    }

    /** Recoverable deletion. Failed captures too: their notes, reminders and added files are real. */
    suspend fun trash(id: Long, now: Long) {
        modify(id) { it.copy(deletedAt = now) }
    }

    suspend fun restoreFromTrash(id: Long) = modify(id) { it.copy(deletedAt = null) }

    suspend fun setDone(id: Long, done: Boolean, now: Long) = modify(id) { it.copy(completedAt = now.takeIf { _ -> done }) }

    /** Deletes a folder but nothing in it: items and subfolders move up one level. */
    suspend fun deleteFolder(id: Long) = db.withWriteTransaction {
        val parent = library.folder(id)?.parentId
        items.refile(id, parent)
        library.reparent(id, parent)
        library.deleteFolder(id)
    }

    /** The strictest of the item's own class and every folder and collection it sits in. */
    suspend fun effectivePrivacy(item: Item): Privacy {
        if (library.collectionsOf(item.id).any { it.isPrivate }) return Privacy.PRIVATE
        var folder = item.folderId?.let { library.folder(it) }
        val seen = mutableSetOf<Long>()
        while (folder != null && seen.add(folder.id)) {
            if (folder.isPrivate) return Privacy.PRIVATE
            folder = folder.parentId?.let { library.folder(it) }
        }
        return item.privacy
    }

    /** Stores a file already written to the attachment store. Null if the item is gone. */
    suspend fun attach(itemId: Long, file: StoredFile, name: String, mime: String?): Attachment? = db.withWriteTransaction {
        val item = items.get(itemId) ?: return@withWriteTransaction null
        val row = Attachment(itemId = itemId, file = file.name, name = name, mime = mime, sizeBytes = file.size, sha256 = file.sha256)
        row.copy(id = library.insert(row)).also { reindex(item) }
    }

    suspend fun detach(attachmentId: Long) {
        val unused = db.withWriteTransaction {
            val row = library.attachment(attachmentId) ?: return@withWriteTransaction null
            library.deleteAttachment(attachmentId)
            items.get(row.itemId)?.let { reindex(it) }
            row.file.takeIf { items.attachmentUses(it) == 0 }
        }
        unused?.let(attachments::delete)
    }

    /** Records what was read from an added file, unless it was removed meanwhile. */
    suspend fun setAttachmentText(id: Long, text: String) = db.withWriteTransaction {
        val row = library.attachment(id) ?: return@withWriteTransaction
        library.update(row.copy(extractedText = text))
        items.get(row.itemId)?.let { reindex(it) }
    }

    /**
     * A file picked again for a failed capture: what the owner added to the failed row moves to the
     * new item, and the failed row goes.
     */
    suspend fun replaceFailed(failedId: Long, newId: Long, now: Long): Unit = db.withWriteTransaction {
        val failed = items.get(failedId) ?: return@withWriteTransaction
        val new = items.get(newId) ?: return@withWriteTransaction
        val file = new.attachment ?: return@withWriteTransaction
        if (failed.captureStatus == CaptureStatus.FAILED) {
            fold(failed, new, StoredFile(file, new.sizeBytes, new.sha256.orEmpty()), now)
        }
    }

    /** What happened when an editor's draft was applied to its item. */
    sealed interface Commit {
        data object Saved : Commit
        data object Unchanged : Commit
        data object Gone : Commit

        /** The item changed underneath the edit; the draft is kept until the owner chooses. */
        data class Conflict(val current: Item) : Commit
    }

    suspend fun commit(draft: EditDraft, now: Long): Commit = db.withWriteTransaction {
        val current = items.get(draft.itemId) ?: return@withWriteTransaction Commit.Gone
        val title = Merge.field(draft.baseTitle, draft.title, current.title)
        val body = Merge.field(draft.baseBody, draft.body, current.body)
        // An automatic title is not the owner's work, so a typed one simply replaces it.
        val resolvedTitle = title ?: draft.title.takeUnless { current.titleEdited }
        if (resolvedTitle == null || body == null) return@withWriteTransaction Commit.Conflict(current)
        library.dropDraft(draft.itemId)
        if (resolvedTitle == current.title && body == current.body) return@withWriteTransaction Commit.Unchanged
        edit(draft.itemId, now) {
            it.copy(title = resolvedTitle, titleEdited = it.titleEdited || resolvedTitle != it.title, body = body)
        }
        Commit.Saved
    }

    suspend fun search(text: String, limit: Int = 50): Pair<SearchQuery, List<Item>> = Search(db).run(text, limit)

    suspend fun rebuildIndex() {
        db.withWriteTransaction {
            items.clearIndex()
            items.all().forEach { reindex(it) }
        }
    }

    private suspend fun reindex(item: Item) {
        val added = library.attachments(item.id).flatMap { listOfNotNull(it.name, it.extractedText) }
        // shortcut: date and amount filters do not read added files, extend LocalFacts if that is missed.
        val text = listOf(item.title, item.body, item.sourceUrl.orEmpty(), item.extractedText, item.summary, item.tags) + added
        items.index(item.id, LocalAnalyzer.normalize(text.joinToString("\n")))
    }
}
