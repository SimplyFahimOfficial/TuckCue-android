package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.capture.SharedText
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.QueryPlan
import dev.tuckcue.app.search.Ranker
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Search
import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.tasks.Dependencies
import dev.tuckcue.app.tasks.Schedule
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** How a finished file copy was recorded: as the item itself, or folded into an identical one. */
data class Completed(val item: Item, val duplicate: Boolean)

/** What merging would bring together and what it would drop, or why it cannot be done. */
data class MergePreview(val combined: List<String> = emptyList(), val lost: List<String> = emptyList(), val refusal: String? = null)

private const val MAX_NOTE_LINKS = 100

/** Every write keeps the item row, its facts and its search entry in one transaction. */
class Repository(
    val db: TuckCueDatabase,
    val attachments: AttachmentStore,
    /** Replaceable so a test can act between a queue's read and its write. */
    val online: OnlineDao = db.online(),
) {
    val knowledge = db.knowledge()
    val items = db.items()
    val reminders = db.reminders()
    val library = db.library()
    private val wantedPrivacy = ConcurrentHashMap<Long, Privacy>()
    private val privacyWrites = Mutex()

    /** Call as the choice is made, so choices are recorded in order; then [writePrivacy] from anywhere. */
    fun choosePrivacy(id: Long, privacy: Privacy) {
        wantedPrivacy[id] = privacy
        SendCheck.changed()
    }

    /**
     * A write that can withdraw an approval. The send check is told after it has committed, so a check
     * that started first cannot miss it.
     */
    suspend fun <T> withdrawing(write: suspend () -> T): T = db.withWriteTransaction { write() }.also { SendCheck.changed() }

    /** [effectivePrivacy], counting a choice made but not yet written. For anything about to leave the phone. */
    suspend fun privacyToSend(item: Item): Privacy = minOf(effectivePrivacy(item), wantedPrivacy[item.id] ?: Privacy.PUBLIC)

    /** Writes the latest choice, however late this runs. False if the item no longer exists. */
    suspend fun writePrivacy(id: Long): Boolean = privacyWrites.withLock {
        val wanted = wantedPrivacy[id] ?: return@withLock true
        withdrawing {
            // A request approved under the old setting is not sent under the new one.
            if (items.get(id)?.privacy != wanted) dropRequests(id)
            modify(id) { it.copy(privacy = wanted) } != null
        }
    }

    /** After folders or collections change, cancels requests whose item is no longer as private as when approved. */
    suspend fun dropChangedJobs() = withdrawing {
        for (job in online.jobs()) {
            val item = items.get(job.itemId)
            if (item == null || effectivePrivacy(item) != job.privacy) online.dropJob(job.itemId)
        }
        for (job in knowledge.mediaJobs()) {
            val item = items.get(job.itemId)
            if (item == null || effectivePrivacy(item) != job.privacy) knowledge.dropMediaJob(job.itemId)
        }
    }

    /** Records what was retrieved, and shows it on the item and in search. False if the item is gone. */
    suspend fun putSource(source: Source, change: (Item) -> Item = { it }): Boolean = db.withWriteTransaction {
        val item = items.get(source.itemId) ?: return@withWriteTransaction false
        online.put(source)
        val updated = change(item).copy(linkState = source.state)
        items.update(updated)
        reindex(updated)
        true
    }

    /** Removes the downloaded page, leaving the saved link, notes and AI results as they are. */
    suspend fun dropSource(itemId: Long) {
        val image = withdrawing {
            val source = online.source(itemId) ?: return@withdrawing null
            online.dropSource(itemId)
            // An approved request may hold the removed text.
            dropRequests(itemId)
            items.get(itemId)?.let {
                val updated = it.copy(linkState = null)
                items.update(updated)
                reindex(updated)
            }
            source.imageFile
        }
        image?.let { discardIfUnused(it) }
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
    suspend fun completeCopy(rowId: Long, file: StoredFile, now: Long): Completed? = withdrawing {
        val row = items.get(rowId) ?: return@withdrawing null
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
        // The same file saved from two places keeps both links.
        val otherUrl = row.sourceUrl?.takeIf { url ->
            val kept = twin.sourceUrl
            kept != null && SharedText.comparisonUrl(url) != SharedText.comparisonUrl(kept) && url !in row.body
        }
        val notes = listOfNotNull(otherTitle, row.body.takeIf { it.isNotEmpty() }, otherUrl)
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
            startDay = twin.startDay ?: row.startDay,
            custom = (EntryFields.read(row.custom) + EntryFields.read(twin.custom))
                .let { if (it.isEmpty()) "" else EntryFields.write(it) },
            cover = twin.cover ?: row.cover,
            priority = maxOf(twin.priority, row.priority),
            recurrence = if (twin.recurrence == Recurrence.NONE) row.recurrence else twin.recurrence,
            repeatFrom = twin.repeatFrom ?: row.repeatFrom,
            sourceUuid = twin.sourceUuid ?: row.sourceUuid,
        )
        if (kept.title != twin.title || kept.body != twin.body) {
            kept = kept.copy(revision = twin.revision + 1, updatedAt = now, analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
            kept = sourceChanged(twin, kept)
        }
        reminders.move(row.id, twin.id)
        library.moveAttachments(row.id, twin.id)
        moveKnowledge(row, twin)
        // A transcript that moved across is also the kept item's text, for facts and AI review.
        transcript(twin.id, 0).takeIf { it.isNotEmpty() }?.let { kept = kept.copy(extractedText = it) }
        // Downloaded content and AI results move across unless the kept item has its own.
        online.source(row.id)?.takeIf { moved ->
            val own = online.source(twin.id)
            own == null || (!own.hasContent && moved.hasContent)
        }?.let {
            online.put(it.copy(itemId = twin.id))
            online.dropSource(row.id)
            kept = kept.copy(linkState = it.state)
        }
        online.result(row.id)?.takeIf { online.result(twin.id) == null && kept.body == twin.body }?.let {
            online.put(it.copy(itemId = twin.id, revision = kept.revision))
            // Search finds AI results through these columns, so they move with the result.
            kept = kept.copy(summary = row.summary, tags = row.tags, aiRevision = kept.revision)
        }
        online.moveHistory(row.id, twin.id)
        library.moveMemberships(row.id, twin.id)
        if (kept.folderId == null) kept = kept.copy(folderId = row.folderId)
        val decided = items.decisions(row.id)
        items.repointSource(row.uuid, twin.uuid)
        // Answers and import records follow the item, so deleting it for good still reaches them.
        online.moveEntries(row.id, twin.id)
        for (turn in knowledge.turns().filter { row.uuid in it.sources }) {
            val sources = turn.sources.split(' ').map { if (it == row.uuid) twin.uuid else it }.distinct()
            knowledge.setSources(turn.id, sources.joinToString(" "))
        }
        items.unindex(row.id)
        items.delete(row.id)
        items.update(kept)
        items.addFacts(decided.map { it.copy(id = 0, itemId = twin.id) })
        derive(kept)
        reindex(kept)
        return kept
    }

    private suspend fun moveKnowledge(row: Item, twin: Item) {
        knowledge.entry(row.id)?.let { moved ->
            // merge() refuses differing details; a replaced failed capture cannot, so its details fill the blanks.
            val own = knowledge.entry(twin.id)
            knowledge.put(
                own?.copy(
                    status = own.status ?: moved.status,
                    fields = EntryFields.write(
                        EntryFields.read(moved.fields) + EntryFields.read(own.fields).filterValues { it.isNotBlank() },
                    ),
                    source = own.source.ifEmpty { moved.source },
                ) ?: moved.copy(itemId = twin.id),
            )
        }
        knowledge.resurfaced().find { it.itemId == row.id && it.dismissed }?.let { knowledge.put(it.copy(itemId = twin.id)) }
        for (relation in knowledge.relationsOf(row.id)) {
            val from = if (relation.fromId == row.id) twin.id else relation.fromId
            val to = if (relation.toId == row.id) twin.id else relation.toId
            if (from != to) knowledge.insert(relation.copy(id = 0, fromId = from, toId = to))
        }
        knowledge.moveCards(row.id, twin.id)
        knowledge.movePlanEntries(row.id, twin.id)
        // Added files keep their own rows; what was read from the dropped item's own file goes only if
        // the kept item has nothing of the kind.
        val own = knowledge.segments(twin.id).filter { it.attachmentId == 0L }.map { it.kind }.toSet()
        knowledge.segments(row.id).filter { it.attachmentId != 0L || it.kind !in own || it.edited }
            .forEach { knowledge.moveSegment(it.id, twin.id, it.attachmentId) }
    }

    /** For content that changed without a new revision: a waiting text request and what it said about the item. */
    internal suspend fun dropStaleAnalysis(itemId: Long) {
        online.dropJob(itemId)
        online.dropOwnHistory(itemId)
        if (online.result(itemId)?.auto != false) return
        online.dropResult(itemId)
        items.get(itemId)?.let { items.update(it.copy(summary = "", tags = "", aiRevision = 0)) }
    }

    private suspend fun dropRequests(itemId: Long) {
        online.dropJob(itemId)
        knowledge.dropMediaJob(itemId)
    }

    private class MergeRefused(reason: String) : Exception(reason)

    /** Thrown to roll a trial merge back, carrying what it showed. */
    private class Previewed(val preview: MergePreview) : Exception()

    suspend fun merge(keepId: Long, otherId: Long, now: Long): Boolean = merge(listOf(keepId, otherId), now) == null

    /**
     * Merges every other item of [ids] into the first, at the owner's request. The rows are checked
     * again in the transaction that merges them, because they may have changed since they were listed.
     * All of them merge or none does. Returns why not, or null when merged.
     */
    suspend fun merge(ids: List<Long>, now: Long): String? {
        val dropped = try {
            mergeRows(ids, now, preview = false)
        } catch (e: MergeRefused) {
            return e.message
        }
        dropped.forEach { discardIfUnused(it) }
        return null
    }

    /** Runs [merge] and rolls it back, so what the owner is told is what would happen. */
    suspend fun previewMerge(ids: List<Long>, now: Long): MergePreview = try {
        mergeRows(ids, now, preview = true)
        error("A trial merge was not rolled back")
    } catch (e: Previewed) {
        e.preview
    } catch (e: MergeRefused) {
        MergePreview(refusal = e.message)
    }

    /** Returns the files the dropped rows held. */
    private suspend fun mergeRows(ids: List<Long>, now: Long, preview: Boolean): List<String> {
        fun refuse(reason: String): Nothing = throw MergeRefused(reason)
        return withdrawing {
            val rows = ids.distinct().mapNotNull { items.get(it) }
                .filter { it.captureStatus == CaptureStatus.SAVED && it.deletedAt == null }
            if (rows.size < 2 || rows.size != ids.size) refuse("One of them is gone, in the trash or not fully saved.")
            // Typing on either side would be lost, or land on text it did not start from.
            if (rows.any { library.draft(it.id) != null }) refuse("One of them has unsaved edits. Finish or discard them first.")
            val keep = rows.first()
            val others = rows.drop(1)
            others.forEach { other -> mismatch(keep, other)?.let(::refuse) }
            if (rows.mapNotNull { it.folderId }.distinct().size > 1) {
                refuse("They are in different folders. Move them into one folder first.")
            }
            val details = rows.mapNotNull { knowledge.entry(it.id) }
            if (details.distinctBy { Triple(it.type, it.status, EntryFields.read(it.fields)) }.size > 1) {
                refuse("They have different details, such as type or status. Make the details match first.")
            }
            val decisions = rows.flatMap { items.decisions(it.id) }
            val conflicting = decisions.filter { it.type != FactType.ACTION }.groupBy { it.key }.values.any { same ->
                same.distinctBy { listOf(it.state, it.value, it.minutes, it.currency, it.text) }.size > 1
            }
            if (conflicting) refuse("They correct the same detail differently. Make the corrections match first.")
            val custom = rows.flatMap { EntryFields.read(it.custom).entries }.groupBy { it.key }
            if (custom.values.any { same -> same.distinctBy { it.value }.size > 1 }) {
                refuse("They have different values for a custom field. Make the values match first.")
            }
            val before = if (preview) holdings(rows) else emptyMap()
            val own = if (preview) holdings(listOf(keep)) else emptyMap()

            var kept = keep.copy(
                privacy = minOf(
                    minOf(keep.privacy, wantedPrivacy[keep.id] ?: keep.privacy),
                    others.minOf { minOf(effectivePrivacy(it), wantedPrivacy[it.id] ?: Privacy.PUBLIC) },
                ),
            )
            others.forEach { kept = fold(it, kept, null, now) }
            val survived = items.decisions(keep.id).mapTo(HashSet()) { it.key }
            // Thrown inside the transaction, so everything above is undone.
            if (!survived.containsAll(decisions.map { it.key })) {
                refuse("A correction or ignored suggestion would be lost, because the words it came from would not be kept.")
            }
            val waiting = knowledge.dependencies().map { it.fromId to it.toId }
            if (Dependencies.waitsFor(waiting, keep.id, keep.id)) {
                refuse("One of them is waiting on the other through another task. Remove a blocker first.")
            }
            if (preview) throw Previewed(describe(keep, kept, others.size, own, before, holdings(listOf(kept))))
            others.flatMap { listOfNotNull(it.attachment, it.cover) }
        }
    }

    /** What [rows] hold between them, by name; shared things count once. */
    private suspend fun holdings(rows: List<Item>): Map<String, Set<Any>> {
        val ids = rows.mapTo(HashSet()) { it.id }
        val held = LinkedHashMap<String, MutableSet<Any>>()
        fun add(name: String, values: Collection<Any>) = held.getOrPut(name) { mutableSetOf() }.addAll(values)
        for (row in rows) {
            add("reminder", reminders.forItem(row.id).map { it.id })
            add("added file", library.attachments(row.id).map { it.id })
            add("collection", library.collectionsOf(row.id).map { it.id })
            add("tag", Tags.list(row.userTags))
            add("custom field", EntryFields.read(row.custom).keys)
            add(
                "link to another item",
                knowledge.relationsOf(row.id).mapNotNull { link ->
                    val other = if (link.fromId in ids) link.toId else link.fromId
                    // One between the merged rows themselves has nothing left to join.
                    Triple(link.kind, link.toId in ids, other).takeIf { link.fromId !in ids || link.toId !in ids }
                },
            )
            add("study card", knowledge.cards(row.id).map { it.id })
            add("plan line", knowledge.planEntries().filter { it.itemId == row.id }.map { it.id })
            add("transcript or located text", knowledge.segments(row.id).map { it.id })
            add("AI result", listOfNotNull(online.result(row.id)?.let { row.id }))
            add("downloaded page", listOfNotNull(online.source(row.id)?.let { row.id }))
            add("cover picture", listOfNotNull(row.cover))
        }
        return held
    }

    private fun describe(
        keep: Item, kept: Item, others: Int,
        own: Map<String, Set<Any>>, before: Map<String, Set<Any>>, after: Map<String, Set<Any>>,
    ): MergePreview {
        fun count(n: Int, name: String) = "$n $name" + if (n == 1) "" else "s"
        // A result or page that moves is counted under the kept item's id, so only sizes are compared.
        val gained = before.keys.mapNotNull { name ->
            val more = after[name].orEmpty().size - own[name].orEmpty().size
            if (more > 0) count(more, name) + " added to the kept item" else null
        }
        val combined = listOfNotNull(
            "Their notes are added to its text".takeIf { kept.body != keep.body },
            "Its title becomes “${kept.title}”".takeIf { kept.title != keep.title },
            "It becomes ${kept.privacy.name.lowercase()}".takeIf { kept.privacy != keep.privacy },
            "It becomes a favourite".takeIf { kept.favorite && !keep.favorite },
        ) + gained
        val dropped = before.keys.mapNotNull { name ->
            val less = before[name].orEmpty().size - after[name].orEmpty().size
            if (less > 0) count(less, name) else null
        }
        val lost = listOfNotNull(
            (if (others == 1) "1 other copy" else "$others other copies") + ", with the date each was saved",
            "The kept item's AI summary, because its text changes".takeIf { keep.summary.isNotEmpty() && kept.summary.isEmpty() },
        ) + dropped
        return MergePreview(combined, lost)
    }


    /** Why [other] cannot be folded into [keep] as they are now, or null if it can. */
    private fun mismatch(keep: Item, other: Item): String? {
        fun bare(item: Item) = item.kind == Kind.URL && item.body == item.sourceUrl
        val same = keep.kind == other.kind && when {
            keep.attachment != null || other.attachment != null ->
                keep.attachment != null && other.attachment != null && keep.sha256 != null && keep.sha256 == other.sha256
            keep.body.isNotEmpty() && keep.body == other.body -> true
            else -> bare(keep) && bare(other) && SharedText.comparisonUrl(keep.body) == SharedText.comparisonUrl(other.body)
        }
        fun anchor(item: Item) = item.repeatFrom ?: item.dueDay
        return when {
            !same -> "They are no longer the same; one changed after they were found."
            keep.completedAt != other.completedAt -> "One is completed and the other is not, or they were completed separately."
            keep.dueDay != other.dueDay -> "They have different due dates."
            keep.startDay != other.startDay -> "They have different start dates."
            keep.recurrence != other.recurrence || keep.recurrence != Recurrence.NONE && anchor(keep) != anchor(other) ->
                "They repeat differently."
            else -> null
        }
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
    suspend fun modify(id: Long, change: (Item) -> Item): Item? = withdrawing {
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
    suspend fun edit(id: Long, now: Long, change: (Item) -> Item): Item? = withdrawing {
        val old = items.get(id) ?: return@withdrawing null
        var edited = change(old).copy(revision = old.revision + 1, updatedAt = now)
        if (old.captureStatus == CaptureStatus.SAVED) {
            // The file was read already and has not changed, so editing the words reads nothing again.
            edited = if (old.attachment != null && old.extractorVersion > 0 && old.analyzedRevision >= old.revision) {
                edited.copy(analyzedRevision = edited.revision)
            } else {
                edited.copy(analysisStatus = AnalysisStatus.PENDING, analysisNote = "")
            }
        }
        // Words approved for sending may no longer be what the item says.
        dropRequests(id)
        // An automatic result came from the public page alone, so the owner's words do not affect it.
        // Any other may quote what was just changed, so it goes.
        val keepAi = old.body != edited.body && online.result(id)?.auto == true
        if (old.body != edited.body && !keepAi) online.dropResult(id)
        if (old.body != edited.body) online.dropOwnHistory(id)
        var changed = sourceChanged(old, edited)
        if (keepAi) changed = changed.copy(summary = old.summary, tags = old.tags, aiRevision = old.aiRevision)
        items.update(changed)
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
        val kept = items.decisions(item.id).filter { LocalAnalyzer.normalize(it.quote) in source }.distinctBy { it.key }
        val decided = kept.mapTo(HashSet()) { it.key }
        items.clearFacts(item.id)
        items.addFacts(kept + (own + LocalFacts.ofAttachments(item, files)).filter { it.key !in decided }.distinctBy { it.key })
    }

    suspend fun refreshFacts(itemId: Long) = db.withWriteTransaction { items.get(itemId)?.let { derive(it) } }

    /** The owner's value for something that was read, or that it is wrong. */
    suspend fun decide(factId: Long, state: FactState, change: (Fact) -> Fact = { it }) = db.withWriteTransaction {
        items.fact(factId)?.let { items.update(change(it).copy(state = state, low = false)) }
    }

    /** Puts back a dismissed fact as it was, unless it was decided or replaced since. */
    suspend fun undismiss(before: Fact) = db.withWriteTransaction {
        if (items.fact(before.id)?.state == FactState.DISMISSED) items.update(before)
    }

    /** Turns a suggestion into a task that points back at its source. Null if already decided or gone. */
    suspend fun accept(factId: Long, title: String, due: Long?, now: Long): Item? = db.withWriteTransaction {
        val fact = items.fact(factId)?.takeIf { it.state == FactState.FOUND } ?: return@withWriteTransaction null
        val source = items.get(fact.itemId)?.takeIf { it.deletedAt == null } ?: return@withWriteTransaction null
        items.update(fact.copy(state = FactState.ACCEPTED))
        taskFrom(source, title, due, now)
    }

    suspend fun taskFrom(source: Item, title: String, due: Long?, now: Long): Item = db.withWriteTransaction {
        val task = insert(
            Item(
                kind = Kind.TASK, title = title.trim().take(120), titleEdited = true, body = title.trim(), dueDay = due,
                sourceUuid = source.uuid, privacy = effectivePrivacy(source), createdAt = now,
            ),
        )
        // Lists the task on the item it came from.
        knowledge.insert(Relation(fromId = task.id, toId = source.id, kind = RelationKind.TASK_FOR, createdAt = now))
        task
    }

    /**
     * Saves each web link written in a note as its own link item, skipping those already held. Each is
     * at least as private as the note, so a private note's links are never fetched.
     */
    suspend fun saveLinks(noteId: Long, now: Long): List<Item> = db.withWriteTransaction {
        val note = items.get(noteId)?.takeIf { it.deletedAt == null } ?: return@withWriteTransaction emptyList()
        val held = items.linkItems().mapTo(HashSet()) { SharedText.comparisonUrl(it.sourceUrl) }
        val privacy = minOf(effectivePrivacy(note), defaultPrivacy(Kind.URL))
        SharedText.urls(note.body).take(MAX_NOTE_LINKS).filter { held.add(SharedText.comparisonUrl(it)) }.map { url ->
            insert(
                Item(
                    kind = Kind.URL, title = SharedText.title(url, null), body = url, sourceUrl = url,
                    privacy = privacy, sourceUuid = note.uuid, createdAt = now,
                ),
            )
        }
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
        val files = withdrawing {
            val item = items.get(id)?.takeIf(eligible) ?: return@withdrawing null
            val files = listOfNotNull(item.attachment, item.cover, online.source(id)?.imageFile) + library.attachments(id).map { it.file }
            library.dropDraft(id)
            online.dropEntries(id)
            // An assistant answer may name or quote what is being deleted.
            knowledge.dropTurnsCiting(item.uuid)
            items.unindex(id)
            items.delete(id)
            files.filter { items.attachmentUses(it) == 0 }
        }
        files?.forEach(attachments::delete)
        return files != null
    }

    /** Recoverable deletion. Failed captures too: their notes, reminders and added files are real. */
    suspend fun trash(id: Long, now: Long) {
        withdrawing {
            dropRequests(id)
            modify(id) { it.copy(deletedAt = now) }
        }
    }

    suspend fun restoreFromTrash(id: Long) = modify(id) { it.copy(deletedAt = null) }

    /**
     * Completing a repeating task records a completed copy for the history and moves the task on to
     * its next day, so reminders on it keep running.
     */
    suspend fun setDone(id: Long, done: Boolean, now: Long, today: LocalDate = LocalDate.now()) = db.withWriteTransaction {
        val task = items.get(id) ?: return@withWriteTransaction null
        if (done && task.recurrence != Recurrence.NONE && task.completedAt == null) {
            val finished = insert(
                task.copy(
                    id = 0, uuid = UUID.randomUUID().toString(), completedAt = now, recurrence = Recurrence.NONE, repeatFrom = null,
                    attachment = null, sha256 = null, sizeBytes = 0, cover = null, sourceUuid = task.uuid, createdAt = now, updatedAt = now,
                ),
            )
            // This occurrence is done, so what waited on it is free; the next one blocks nothing.
            knowledge.moveWaiting(id, finished.id)
            val from = LocalDate.ofEpochDay(task.repeatFrom ?: task.dueDay ?: today.toEpochDay())
            // The next one after this, and not already in the past.
            val after = maxOf(task.dueDay ?: today.toEpochDay(), today.toEpochDay() - 1)
            // A weekend anchor's first working day is occurrence 0 itself.
            var n = if (task.recurrence == Recurrence.WEEKDAYS && from.dayOfWeek >= DayOfWeek.SATURDAY) 0 else 1
            var next = from
            while (next.toEpochDay() <= after) {
                next = Schedule.occurrence(from.atStartOfDay(), task.recurrence, n++).toLocalDate()
            }
            // The start day keeps its distance from the due day, and never passes it.
            val moved = next.toEpochDay() - (task.dueDay ?: from.toEpochDay())
            modify(id) { it.copy(dueDay = next.toEpochDay(), repeatFrom = from.toEpochDay(), startDay = it.startDay?.let { s -> minOf(s + moved, next.toEpochDay()) }) }
        } else {
            modify(id) { it.copy(completedAt = now.takeIf { _ -> done }) }
        }
    }

    /** Why the due day was not changed, or null. A day chosen by hand is the new anchor of a repeating task. */
    suspend fun setDue(id: Long, day: Long?): String? = db.withWriteTransaction {
        val start = items.get(id)?.startDay
        if (day != null && start != null && day < start) return@withWriteTransaction "That is before the start date. Change the start date first."
        modify(id) { it.copy(dueDay = day, repeatFrom = null) }
        null
    }

    /** Why the start day was not changed, or null. Due days and reminders are left as they are. */
    suspend fun setStart(id: Long, day: Long?): String? = db.withWriteTransaction {
        val due = items.get(id)?.dueDay
        if (day != null && due != null && day > due) return@withWriteTransaction "That is after the due date. Change the due date first."
        modify(id) { it.copy(startDay = day) }
        null
    }

    /** Makes [taskId] wait for [blockerId]. Returns why not, or null when done. */
    suspend fun block(taskId: Long, blockerId: Long, now: Long): String? = db.withWriteTransaction {
        val tasks = listOf(taskId, blockerId).mapNotNull { items.get(it) }.filter { it.kind == Kind.TASK && it.deletedAt == null }
        val waiting = knowledge.dependencies().map { it.fromId to it.toId }
        when {
            taskId == blockerId || Dependencies.waitsFor(waiting, blockerId, taskId) ->
                "Not added: these tasks would be waiting on each other."
            tasks.size != 2 -> "Only tasks that are not in the trash can block each other."
            else -> {
                knowledge.insert(Relation(fromId = taskId, toId = blockerId, kind = RelationKind.BLOCKED_BY, createdAt = now))
                null
            }
        }
    }

    /** Sets one of the owner's own fields; a blank [value] removes it. Returns why not, or null. */
    suspend fun setCustom(id: Long, name: String, value: String): String? = db.withWriteTransaction {
        val key = name.trim().take(MAX_FIELD_NAME)
        if (key.isEmpty()) return@withWriteTransaction "Give the field a name."
        val fields = EntryFields.read(items.get(id)?.custom ?: return@withWriteTransaction null).toMutableMap()
        if (key !in fields && value.isNotBlank() && fields.size >= MAX_FIELDS) {
            return@withWriteTransaction "An item holds at most $MAX_FIELDS custom fields."
        }
        if (value.isBlank()) fields.remove(key) else fields[key] = value
        modify(id) { it.copy(custom = if (fields.isEmpty()) "" else EntryFields.write(fields)) }
        null
    }

    /** Keeps [ids], the collection's members as arranged, in that order. */
    suspend fun reorder(collectionId: Long, ids: List<Long>) = db.withWriteTransaction {
        ids.forEachIndexed { index, id -> library.setPosition(collectionId, id, index + 1) }
    }

    /** Replaces an item's cover with [picture], or removes it. False if the item is gone. */
    suspend fun setCover(itemId: Long, picture: ByteArray?): Boolean = swapCover(picture) { name ->
        val item = items.get(itemId) ?: return@swapCover null
        items.update(item.copy(cover = name))
        listOfNotNull(item.cover)
    }

    suspend fun setCollectionCover(collectionId: Long, picture: ByteArray?): Boolean = swapCover(picture) { name ->
        val collection = library.collection(collectionId) ?: return@swapCover null
        library.update(collection.copy(cover = name))
        listOfNotNull(collection.cover)
    }

    suspend fun deleteCollection(id: Long) {
        val cover = db.withWriteTransaction { library.collection(id)?.cover.also { library.deleteCollection(id) } }
        cover?.let { discardIfUnused(it) }
    }

    /** Stores [picture] and has [put] record its name, returning the replaced files, or null if the row is gone. */
    private suspend fun swapCover(picture: ByteArray?, put: suspend (String?) -> List<String>?): Boolean {
        val name = picture?.let { withContext(Dispatchers.IO) { attachments.write(it.inputStream()).name } }
        var replaced: List<String>? = null
        try {
            replaced = db.withWriteTransaction { put(name) }
        } finally {
            if (replaced == null) name?.let(attachments::delete)
        }
        replaced?.forEach { discardIfUnused(it) }
        return replaced != null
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
        // A request approved with this file must not leave after it is removed.
        val unused = withdrawing {
            val row = library.attachment(attachmentId) ?: return@withdrawing null
            library.deleteAttachment(attachmentId)
            dropRequests(row.itemId)
            knowledge.dropSegmentsOfFile(row.itemId, attachmentId)
            // A result may quote the removed file, so it goes with it.
            val hadResult = online.result(row.itemId)?.takeUnless { it.auto } != null
            if (hadResult) online.dropResult(row.itemId)
            online.dropOwnHistory(row.itemId)
            items.get(row.itemId)?.let {
                val item = if (hadResult) it.copy(summary = "", tags = "", aiRevision = 0).also { cleared -> items.update(cleared) } else it
                derive(item)
                reindex(item)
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
    suspend fun replaceFailed(failedId: Long, newId: Long, now: Long): Unit = withdrawing {
        val failed = items.get(failedId) ?: return@withdrawing
        val new = items.get(newId) ?: return@withdrawing
        val file = new.attachment ?: return@withdrawing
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

    suspend fun commit(draft: EditDraft, now: Long): Commit = withdrawing {
        val current = items.get(draft.itemId) ?: return@withdrawing Commit.Gone
        val title = Merge.field(draft.baseTitle, draft.title, current.title)
        val body = Merge.field(draft.baseBody, draft.body, current.body)
        // An automatic title is not the owner's work, so a typed one simply replaces it.
        val resolvedTitle = title ?: draft.title.takeUnless { current.titleEdited }
        if (resolvedTitle == null || body == null) return@withdrawing Commit.Conflict(current)
        library.dropDraft(draft.itemId)
        if (resolvedTitle == current.title && body == current.body) return@withdrawing Commit.Unchanged
        edit(draft.itemId, now) {
            it.copy(title = resolvedTitle, titleEdited = it.titleEdited || resolvedTitle != it.title, body = body)
        }
        Commit.Saved
    }

    /** The Library's search; [literal] keeps to the words as written, for matching one item against another. */
    suspend fun search(
        text: String,
        limit: Int = 50,
        folderId: Long? = null,
        collectionId: Long? = null,
        literal: Boolean = false,
    ): Pair<SearchQuery, List<Item>> =
        if (literal) {
            Search(db).run(text, limit, folderId, collectionId, literal = true)
        } else {
            Assistant(this).library(text, limit, folderId, collectionId).let { it.query to it.items }
        }

    /** [results] as list rows, in the same order, so they show the same picture and marks as the lists do. */
    suspend fun listed(results: List<Item>): List<ListEntry> {
        // SQLite on the oldest supported phones takes at most 999 values in one query.
        val rows = results.map { it.id }.chunked(900).flatMap { items.entries(it) }.associateBy { it.id }
        return results.mapNotNull { rows[it.id] }
    }

    /** Plan lines that link no item and say every word of [terms]. */
    suspend fun planMatches(terms: List<String>): List<String> {
        if (terms.isEmpty()) return emptyList()
        val groups = QueryPlan.aliased(QueryPlan.required(QueryPlan.of(terms)), knowledge.aliases())
        return knowledge.planEntries().filter { it.itemId == null }.map { "${it.plan}: ${it.note}" }
            .filter { Ranker.titleHits(it, groups) == groups.size }.take(PLAN_MATCHES)
    }

    /** Where each result matched, for showing under it. A title-only match has none. */
    suspend fun snippets(query: SearchQuery, results: List<Item>): Map<Long, Snippet> {
        if (query.matched.isEmpty()) return emptyMap()
        val finder = Snippet.Finder(query.matched)
        return results.mapNotNull { item ->
            // A newer search cancels this one between items.
            currentCoroutineContext().ensureActive()
            val page = if (item.linkState == null) null else online.source(item.id)
            val own = listOf(item.body, item.extractedText, item.sourceUrl.orEmpty(), item.summary, page?.description.orEmpty(), page?.article.orEmpty()) +
                EntryFields.read(item.custom).map { "${it.key}: ${it.value}" }
            val segments = knowledge.segments(item.id)
            val snippet = finder.snippet(listOf(item.body))
                // Before the extracted text, which repeats transcripts and pages without saying where they are.
                ?: segments.filter { it.page != null || it.startMs != null }.firstNotNullOfOrNull { segmentSnippet(it, finder) }
                ?: finder.snippet(own)
                ?: finder.snippet(library.attachments(item.id).map { it.extractedText.orEmpty() })
                ?: segments.firstNotNullOfOrNull { segmentSnippet(it, finder) }
                ?: finder.snippet(studyAndPlanText(item.id))
            snippet?.let { item.id to it }
        }.toMap()
    }

    /**
     * A match inside a page, a recording or a picture, led by "Page N" or its time. An AI's reading of a picture
     * says so, so that its guess is not quoted as the item's own words.
     */
    private fun segmentSnippet(segment: ContentSegment, finder: Snippet.Finder): Snippet? {
        val found = finder.snippet(listOf(segment.text)) ?: return null
        val place = segment.page?.let { "Page $it" }
            ?: segment.startMs?.let { "${it / 60_000}:${"%02d".format(it / 1000 % 60)}" }
        val guess = "AI reading".takeIf { segment.kind == SegmentKind.VISION && !segment.edited }
        val lead = listOfNotNull(guess, place).joinToString("") { "$it · " }
        return Snippet(lead + found.text, found.highlights.map { it.first + lead.length..it.last + lead.length })
    }

    /** A transaction per batch, so other writes are not held off. Each old row stays until it is replaced. */
    suspend fun rebuildIndex() {
        var after = 0L
        while (true) {
            val ids = db.withWriteTransaction {
                items.idsAfter(after).onEach { id -> items.get(id)?.let { reindex(it) } }
            }
            if (ids.isEmpty()) break
            after = ids.last()
        }
        items.dropOrphanIndex()
    }

    /** Rebuilds one item's search entry after something about it changed outside the item row. */
    suspend fun refreshIndex(itemId: Long) = db.withWriteTransaction { items.get(itemId)?.let { reindex(it) } }

    suspend fun repairIndexIfDamaged() {
        if (items.indexDamage() > 0) rebuildIndex()
    }

    /** What the owner wrote about an item on study cards and plans. */
    private suspend fun studyAndPlanText(itemId: Long): List<String> =
        knowledge.cards(itemId).flatMap { listOf(it.front, it.back) } + knowledge.planEntries(itemId).flatMap { listOf(it.plan, it.note) }

    private suspend fun reindex(item: Item) {
        val added = library.attachments(item.id).flatMap { listOfNotNull(it.name, it.extractedText) }
        val page = online.source(item.id)?.let {
            listOf(it.title, it.description, it.siteName, it.author, it.article) + SourceText.recipe(it.recipe)
        }.orEmpty()
        val read = knowledge.segments(item.id).map { it.text }
        val details = knowledge.entry(item.id)?.let { EntryFields.values(it.fields) + it.type.label }.orEmpty()
        val custom = EntryFields.read(item.custom).flatMap { listOf(it.key, it.value) }
        val text = listOf(item.title, item.body, item.sourceUrl.orEmpty(), item.extractedText, item.summary, item.tags, item.userTags) +
            added + page + read + details + custom + studyAndPlanText(item.id)
        val normal = LocalAnalyzer.normalize(text.joinToString("\n"))
        items.index(item.id, normal + "\n" + Multilingual.indexForms(normal))
    }

    private companion object {
        const val MAX_FIELDS = 50
        const val MAX_FIELD_NAME = 80
        const val PLAN_MATCHES = 10
    }
}
