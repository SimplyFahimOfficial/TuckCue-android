package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.capture.SharedText
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Search
import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.tasks.Schedule
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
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
    private suspend fun fold(row: Item, twin: Item, file: StoredFile?, now: Long): Item {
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
            attachment = twin.attachment?.takeIf(attachments::exists) ?: file?.name
                ?: row.attachment?.takeIf { row.sha256 == twin.sha256 && attachments.exists(it) } ?: twin.attachment,
            favorite = twin.favorite || row.favorite,
            userTags = Tags.store(Tags.list(twin.userTags) + Tags.list(row.userTags)),
            archivedAt = twin.archivedAt.takeIf { row.archivedAt != null },
            dueDay = twin.dueDay ?: row.dueDay,
            priority = maxOf(twin.priority, row.priority),
            recurrence = if (twin.recurrence == Recurrence.NONE) row.recurrence else twin.recurrence,
            repeatFrom = twin.repeatFrom ?: row.repeatFrom,
            sourceUuid = twin.sourceUuid ?: row.sourceUuid,
        )
        // A file only the folded row holds becomes the item's file, or an added one; it is never dropped.
        val other = row.attachment?.takeIf { file == null && row.sha256 != twin.sha256 }
        if (other != null && kept.attachment == null) {
            kept = kept.copy(
                attachment = other, sizeBytes = row.sizeBytes, sha256 = row.sha256, mime = row.mime,
                extractedText = row.extractedText, meta = row.meta,
            )
        } else if (other != null) {
            library.insert(
                Attachment(
                    itemId = twin.id, file = other, name = row.title, mime = row.mime, sizeBytes = row.sizeBytes,
                    sha256 = row.sha256.orEmpty(), extractedText = row.extractedText.takeIf { it.isNotEmpty() },
                    status = if (row.extractedText.isEmpty()) AnalysisStatus.PENDING else AnalysisStatus.LOCAL_COMPLETE,
                ),
            )
        }
        if (kept.title != twin.title || kept.body != twin.body) {
            kept = kept.copy(revision = twin.revision + 1, updatedAt = now, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
            kept = sourceChanged(twin, kept)
        }
        reminders.move(row.id, twin.id)
        library.moveAttachments(row.id, twin.id)
        library.collectionsOf(row.id).forEach { library.join(it.id, twin.id) }
        if (kept.folderId == null) kept = kept.copy(folderId = row.folderId)
        val decided = items.decisions(row.id)
        items.repointSource(row.uuid, twin.uuid)
        items.unindex(row.id)
        items.delete(row.id)
        items.update(kept)
        items.addFacts(decided.map { it.copy(id = 0, itemId = twin.id) })
        derive(kept)
        reindex(kept)
        return kept
    }

    /**
     * Merges [otherId] into [keepId] at the owner's request: nothing either holds is lost, and the
     * result takes the stricter privacy of the two. False, changing nothing, if either cannot be merged.
     */
    suspend fun merge(keepId: Long, otherId: Long, now: Long): Boolean {
        val dropped = db.withWriteTransaction {
            val keep = items.get(keepId)
            val other = items.get(otherId)
            val mergeable = { item: Item -> item.captureStatus == CaptureStatus.SAVED && item.deletedAt == null }
            if (keepId == otherId || keep == null || other == null || !mergeable(keep) || !mergeable(other)) return@withWriteTransaction null
            // Unsaved typing on the item about to go would be lost with it.
            if (library.draft(otherId) != null) return@withWriteTransaction null
            // Two different due dates are two different jobs; merging would silently drop one.
            if (keep.dueDay != null && other.dueDay != null && keep.dueDay != other.dueDay) return@withWriteTransaction null
            val strictest = minOf(keep.privacy, effectivePrivacy(other))
            fold(other, keep.copy(privacy = strictest), null, now)
            listOfNotNull(other.attachment)
        }
        dropped?.forEach { discardIfUnused(it) }
        return dropped != null
    }

    /** Saved items holding the same file, text or link, oldest first in each group. */
    suspend fun duplicates(): List<List<Item>> {
        val links = items.bareLinks().groupBy { SharedText.comparisonUrl(it.body) }.values.map { group -> group.map { it.id } }
        val groups = items.duplicateGroups().map { row -> row.split(',').map(String::toLong) } + links.filter { it.size > 1 }
        return groups.map { it.sorted() }.distinct().map { ids -> ids.mapNotNull { items.get(it) } }.filter { it.size > 1 }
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
            // The file was read already and has not changed, so editing the words reads nothing again.
            edited = if (old.attachment != null && old.extractorVersion > 0 && old.analyzedRevision >= old.revision) {
                edited.copy(analyzedRevision = edited.revision)
            } else {
                edited.copy(analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
            }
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
        if (old.body == new.body && old.title == new.title) return new
        // AI output comes from the body and the file, never the title.
        val fresh = if (old.body == new.body) new else new.copy(summary = "", tags = "", aiRevision = 0)
        derive(fresh)
        return fresh
    }

    /**
     * Rebuilds what was read from [item]. A correction, dismissal or accepted suggestion is kept, and
     * not offered again, for as long as the words it came from are still there.
     */
    private suspend fun derive(item: Item, own: List<Fact> = LocalFacts.of(item)) {
        val files = library.attachments(item.id)
        val source = LocalFacts.source(item, files)
        val kept = items.decisions(item.id).filter { LocalAnalyzer.normalize(it.quote) in source }
        val decided = kept.mapTo(HashSet()) { it.key }
        items.clearFacts(item.id)
        items.addFacts(kept + (own + LocalFacts.ofAttachments(item, files)).filter { it.key !in decided }.distinctBy { it.key })
    }

    suspend fun refreshFacts(itemId: Long) = db.withWriteTransaction { items.get(itemId)?.let { derive(it) } }

    /** The owner's value for something that was read, or that it is wrong. */
    suspend fun decide(factId: Long, state: FactState, change: (Fact) -> Fact = { it }) = db.withWriteTransaction {
        items.fact(factId)?.let { items.update(change(it).copy(state = state, low = false)) }
    }

    /** Turns a suggestion into a task that points back at its source. Null if already decided or gone. */
    suspend fun accept(factId: Long, title: String, due: Long?, now: Long): Item? = db.withWriteTransaction {
        val fact = items.fact(factId)?.takeIf { it.state == FactState.FOUND } ?: return@withWriteTransaction null
        val source = items.get(fact.itemId)?.takeIf { it.deletedAt == null } ?: return@withWriteTransaction null
        items.update(fact.copy(state = FactState.ACCEPTED))
        taskFrom(source, title, due, now)
    }

    suspend fun taskFrom(source: Item, title: String, due: Long?, now: Long): Item = insert(
        Item(
            kind = Kind.TASK, title = title.trim().take(120), titleEdited = true, body = title.trim(), dueDay = due,
            sourceUuid = source.uuid, privacy = effectivePrivacy(source), createdAt = now,
        ),
    )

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
            if (facts != null) derive(updated, facts)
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

    /**
     * Completing a repeating task records a completed copy for the history and moves the task on to
     * its next day, so reminders on it keep running.
     */
    suspend fun setDone(id: Long, done: Boolean, now: Long, today: LocalDate = LocalDate.now()) = db.withWriteTransaction {
        val task = items.get(id) ?: return@withWriteTransaction null
        if (done && task.recurrence != Recurrence.NONE && task.completedAt == null) {
            insert(
                task.copy(
                    id = 0, uuid = UUID.randomUUID().toString(), completedAt = now, recurrence = Recurrence.NONE, repeatFrom = null,
                    attachment = null, sha256 = null, sizeBytes = 0, sourceUuid = task.uuid, createdAt = now, updatedAt = now,
                ),
            )
            val from = LocalDate.ofEpochDay(task.repeatFrom ?: task.dueDay ?: today.toEpochDay())
            // The next one after this, and not already in the past.
            val after = maxOf(task.dueDay ?: today.toEpochDay(), today.toEpochDay() - 1)
            // A weekend anchor's first working day is occurrence 0 itself.
            var n = if (task.recurrence == Recurrence.WEEKDAYS && from.dayOfWeek >= DayOfWeek.SATURDAY) 0 else 1
            var next = from
            while (next.toEpochDay() <= after) {
                next = Schedule.occurrence(from.atStartOfDay(), task.recurrence, n++).toLocalDate()
            }
            modify(id) { it.copy(dueDay = next.toEpochDay(), repeatFrom = from.toEpochDay()) }
        } else {
            modify(id) { it.copy(completedAt = now.takeIf { _ -> done }) }
        }
    }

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
            items.get(row.itemId)?.let {
                derive(it)
                reindex(it)
            }
            row.file.takeIf { items.attachmentUses(it) == 0 }
        }
        unused?.let(attachments::delete)
    }

    /** Records what was read from an added file, unless it was removed meanwhile. */
    suspend fun setAttachmentText(
        id: Long, text: String, status: AnalysisStatus = AnalysisStatus.LOCAL_COMPLETE, note: String = "",
    ) = db.withWriteTransaction {
        val row = library.attachment(id) ?: return@withWriteTransaction
        library.update(row.copy(extractedText = text, status = status, note = note, attempts = 0))
        items.get(row.itemId)?.let {
            derive(it)
            reindex(it)
        }
    }

    /** Asks for the file and every added file to be read again, keeping the old text until then. */
    suspend fun requestReading(id: Long): Item? = db.withWriteTransaction {
        library.attachments(id).forEach { library.update(it.copy(status = AnalysisStatus.PENDING, note = "", attempts = 0)) }
        modify(id) {
            if (it.captureStatus != CaptureStatus.SAVED) it
            else it.copy(analyzedRevision = 0, extractorVersion = -1, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
        }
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

    suspend fun search(text: String, limit: Int = 50, folderId: Long? = null, collectionId: Long? = null): Pair<SearchQuery, List<Item>> =
        Search(db).run(text, limit, folderId, collectionId)

    /** Where each result matched, for showing under it. A title-only match has none. */
    suspend fun snippets(query: SearchQuery, results: List<Item>): Map<Long, Snippet> {
        if (query.matched.isEmpty()) return emptyMap()
        return results.mapNotNull { item ->
            val own = listOf(item.body, item.extractedText, item.sourceUrl.orEmpty(), item.summary)
            val snippet = Snippet.of(own, query.matched)
                ?: Snippet.of(library.attachments(item.id).map { it.extractedText.orEmpty() }, query.matched)
            snippet?.let { item.id to it }
        }.toMap()
    }

    /** One transaction, so searches see the old index until the new one is complete. Reads in batches. */
    suspend fun rebuildIndex() {
        db.withWriteTransaction {
            items.clearIndex()
            var after = 0L
            while (true) {
                val ids = items.idsAfter(after)
                if (ids.isEmpty()) break
                ids.forEach { id -> items.get(id)?.let { reindex(it) } }
                after = ids.last()
            }
        }
    }

    suspend fun repairIndexIfDamaged() {
        if (items.indexDamage() > 0) rebuildIndex()
    }

    private suspend fun reindex(item: Item) {
        val added = library.attachments(item.id).flatMap { listOfNotNull(it.name, it.extractedText) }
        val text = listOf(item.title, item.body, item.sourceUrl.orEmpty(), item.extractedText, item.summary, item.tags, item.userTags) + added
        items.index(item.id, LocalAnalyzer.normalize(text.joinToString("\n")))
    }
}
