package dev.tuckcue.app.storage

import androidx.room3.withWriteTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.tasks.Dependencies
import dev.tuckcue.app.tasks.Schedule
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** [conflicts] names items that were already present but differ from the backup; the phone's copy was kept. */
data class RestoreReport(val added: Int, val alreadyPresent: Int, val conflicts: List<String> = emptyList())

@Serializable
private data class LibraryRecord(
    val folders: List<Folder>,
    val collections: List<ItemCollection>,
    /** Item uuid to collection uuid. */
    val memberships: List<Pair<String, String>>,
    /** Item uuid, collection uuid and the owner's place in it, for those arranged by hand. */
    val positions: List<Triple<String, String, Int>> = emptyList(),
)

/**
 * Whether a private folder or collection in the backup held the item. The phone's own folder of the same
 * identity is kept as it is, so that protection has to move onto a restored item itself.
 */
internal fun privateInBackup(
    folders: List<Folder>, collections: List<ItemCollection>, memberships: List<Pair<String, String>>, uuid: String, folderId: Long?,
): Boolean {
    val mine = memberships.filter { it.first == uuid }.mapTo(HashSet()) { it.second }
    if (collections.any { it.isPrivate && it.uuid in mine }) return true
    val byId = folders.associateBy { it.id }
    return generateSequence(byId[folderId]) { byId[it.parentId] }.take(folders.size).any { it.isPrivate }
}

/** One row of what the owner built on top of items. Exactly one field is set. */
@Serializable
private data class KnowledgeRecord(
    val entry: Entry? = null,
    val relation: Relation? = null,
    val search: SavedSearch? = null,
    val card: StudyCard? = null,
    val plan: PlanEntry? = null,
    val segment: ContentSegment? = null,
    val turn: ChatTurn? = null,
    /** Item id, when it was shown and whether it was dismissed. */
    val resurfaced: Triple<Long, Long, Boolean>? = null,
    val past: PastResult? = null,
    val alias: SearchAlias? = null,
)

/** What an export could not include, so it is never reported as complete when it is not. */
data class ExportReport(val unreadableFiles: Int, val addedSinceStart: Int, val unsavedDrafts: Int, val unsavedCaptures: Int = 0)

/**
 * Portable archive: header, then a Tink streaming-AEAD ciphertext of a ZIP holding the version, one
 * entry per item followed by its file and cover, retrieved pages, AI results, what the owner built on top
 * (details, links and blockers, saved searches, search aliases, cards, plans, transcripts, earlier AI results and assistant history) and the reminders.
 * Items are streamed one at a time, so the archive size is not bounded by memory. Provider keys, queued
 * requests, imports and preview pictures are never included. The key comes from the passphrase (PBKDF2-HMAC-SHA256),
 * never from the phone's Keystore. The header is authenticated.
 */
class Backup(
    private val repository: Repository,
    private val iterations: Int = 600_000,
    /** Where recordings and photos that could not be saved wait; they are not in the archive. */
    private val pending: File? = null,
) {

    /**
     * Writes the library as it was when the export started. Items and reminders are copied out in one
     * short transaction, so later writes neither wait for the export nor end up half included.
     * Refused while files are still being imported.
     */
    suspend fun export(output: OutputStream, passphrase: CharArray): ExportReport = withContext(Dispatchers.IO) {
        if (passphrase.size < MIN_PASSPHRASE) throw BackupException("Use at least $MIN_PASSPHRASE characters.")
        // The snapshot waits on disk rather than in memory, under a key that is never stored.
        val spool = File.createTempFile("snapshot", ".bin")
        try {
            val spoolAead = streamingAead(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val (count, lastId) = spool.outputStream().use { file ->
                DataOutputStream(spoolAead.newEncryptingStream(file, MAGIC)).use { snapshot(it) }
            }
            // Editor text not yet applied to an item is not in the archive.
            val drafts = repository.library.draftCount()
            val captures = pending?.let(MediaTemp::finished)?.size ?: 0
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val header = header(salt, iterations)
            val aead = streamingAead(key(passphrase, salt, iterations))
            output.write(header)
            var unreadable = 0
            DataInputStream(spoolAead.newDecryptingStream(spool.inputStream(), MAGIC)).use { records ->
                ZipOutputStream(aead.newEncryptingStream(output, header)).use { zip ->
                    zip.entry(MANIFEST, Json.encodeToString(Int.serializer(), VERSION), "")
                    val library = Json.decodeFromString(LibraryRecord.serializer(), records.record())
                    // Covers are held from the moment they are read: one replaced during the export is deleted.
                    val collectionCovers = mutableMapOf<Long, ByteArray>()
                    val collections = library.collections.map { collection ->
                        if (collection.cover == null) return@map collection
                        bytes(collection.cover)?.let {
                            collectionCovers[collection.id] = it
                            return@map collection
                        }
                        if (repository.library.collection(collection.id)?.cover != null) unreadable++
                        collection.copy(cover = null)
                    }
                    zip.entry(
                        LIBRARY,
                        Json.encodeToString(LibraryRecord.serializer(), library.copy(collections = collections)),
                        "There are too many folders and collections to back up.",
                    )
                    collections.forEach { collection -> collectionCovers[collection.id]?.let { zip.bytes("$COLLECTION_COVER${collection.id}", it) } }
                    repeat(count) {
                        var item = Json.decodeFromString(Item.serializer(), records.record())
                        val added = Json.decodeFromString(ListSerializer(Attachment.serializer()), records.record())
                        // Checked first: a read failing halfway through an entry would spoil the archive.
                        if (item.attachment != null && !readable(item.attachment!!)) {
                            // Deleted since the snapshot: leave it out rather than restore it broken.
                            if (repository.items.get(item.id) == null) return@repeat
                            unreadable++
                            item = item.copy(
                                attachment = null,
                                captureStatus = CaptureStatus.FAILED,
                                analysisNote = "The file could not be read when this backup was made.",
                            )
                        }
                        val cover = item.cover?.let(::bytes)
                        if (item.cover != null && cover == null) {
                            if (repository.items.get(item.id)?.cover != null) unreadable++
                            item = item.copy(cover = null)
                        }
                        zip.entry(
                            "$ITEM${item.id}",
                            Json.encodeToString(Item.serializer(), item),
                            "“${item.title.take(60)}” has too much text to back up. Shorten it, then export again.",
                        )
                        item.attachment?.let { zip.file(FILES + it, it) }
                        cover?.let { zip.bytes("$COVER${item.id}", it) }
                        for (file in added) {
                            if (!readable(file.file)) {
                                // Removed since the snapshot is not a loss; anything else is.
                                if (repository.library.attachment(file.id) != null) unreadable++
                                continue
                            }
                            zip.entry("$ADDED${file.id}", Json.encodeToString(Attachment.serializer(), file), "An added file has too much text to back up.")
                            zip.file(FILES + file.file, file.file)
                        }
                    }
                    zip.entry(FACTS, records.record(), "There are too many corrected details to back up.")
                    var number = 0
                    while (true) {
                        val source = records.record().ifEmpty { null } ?: break
                        zip.entry("$SOURCE${number++}", source, "A retrieved page is too large to back up. Remove its downloaded content.")
                    }
                    while (true) {
                        val result = records.record().ifEmpty { null } ?: break
                        zip.entry("$RESULT${number++}", result, "An AI result is too large to back up. Remove it.")
                    }
                    while (true) {
                        val row = records.record().ifEmpty { null } ?: break
                        zip.entry("$KNOWLEDGE${number++}", row, "A transcript or detail is too large to back up. Shorten it.")
                    }
                    zip.entry(
                        REMINDERS,
                        records.record(),
                        "There are too many reminders to back up. Delete items with old reminders, then export again.",
                    )
                }
            }
            ExportReport(unreadable, repository.items.countAfter(lastId), drafts, captures)
        } finally {
            spool.delete()
        }
    }

    /** Writes every item, then the reminders. Returns the item count and the newest row id. */
    private suspend fun snapshot(out: DataOutputStream): Pair<Int, Long> = repository.db.withWriteTransaction {
        val copying = repository.items.copying()
        if (copying > 0) {
            throw BackupException(
                "$copying file(s) are still being imported. Export again when they finish, or delete the ones marked copying.",
            )
        }
        val ids = repository.items.backupIds()
        val collections = repository.library.collections()
        val included = ids.toSet()
        val memberships = mutableListOf<Pair<String, String>>()
        for (id in ids) {
            val uuid = repository.items.get(id)?.uuid ?: continue
            repository.library.collectionsOf(id).forEach { memberships += uuid to it.uuid }
        }
        val uuids = collections.associate { it.id to it.uuid }
        val positions = repository.library.memberships().filter { it.position > 0 && it.itemId in included }.mapNotNull {
            val item = repository.items.get(it.itemId)?.uuid ?: return@mapNotNull null
            uuids[it.collectionId]?.let { collection -> Triple(item, collection, it.position) }
        }
        out.record(
            Json.encodeToString(
                LibraryRecord.serializer(), LibraryRecord(repository.library.folders(), collections, memberships, positions),
            ),
        )
        var count = 0
        for (id in ids) {
            val item = repository.items.get(id) ?: continue
            out.record(Json.encodeToString(Item.serializer(), item))
            out.record(Json.encodeToString(ListSerializer(Attachment.serializer()), repository.library.attachments(id)))
            count++
        }
        val decisions = ids.flatMap { repository.items.decisions(it) }
        out.record(Json.encodeToString(ListSerializer(Fact.serializer()), decisions))
        // One record each, written as read: together they could fill the memory or pass the record
        // limit. An empty record ends each list.
        for (id in ids) {
            val source = repository.online.source(id)?.takeIf { it.hasContent } ?: continue
            out.record(Json.encodeToString(Source.serializer(), source))
        }
        out.record("")
        for (id in ids) {
            val result = repository.online.result(id) ?: continue
            out.record(Json.encodeToString(AiResult.serializer(), result))
        }
        out.record("")
        snapshotKnowledge(out, ids)
        val reminders = repository.reminders.all().filter { it.itemId in included }
        out.record(Json.encodeToString(ListSerializer(Reminder.serializer()), reminders))
        count to (ids.lastOrNull() ?: 0L)
    }

    private suspend fun snapshotKnowledge(out: DataOutputStream, ids: List<Long>) {
        val knowledge = repository.knowledge
        val included = ids.toSet()
        fun write(record: KnowledgeRecord) = out.record(Json.encodeToString(KnowledgeRecord.serializer(), record))
        for (id in ids) {
            knowledge.entry(id)?.let { write(KnowledgeRecord(entry = it)) }
            knowledge.cards(id).forEach { write(KnowledgeRecord(card = it)) }
            knowledge.segments(id).forEach { write(KnowledgeRecord(segment = it)) }
            repository.online.history(id).forEach { write(KnowledgeRecord(past = it)) }
        }
        knowledge.relations().filter { it.fromId in included && it.toId in included }.forEach { write(KnowledgeRecord(relation = it)) }
        knowledge.savedSearches().forEach { write(KnowledgeRecord(search = it)) }
        knowledge.aliases().forEach { write(KnowledgeRecord(alias = it)) }
        knowledge.planEntries().filter { it.itemId == null || it.itemId in included }.forEach { write(KnowledgeRecord(plan = it)) }
        knowledge.turns().forEach { write(KnowledgeRecord(turn = it)) }
        knowledge.resurfaced().filter { it.itemId in included }
            .forEach { write(KnowledgeRecord(resurfaced = Triple(it.itemId, it.shownAt, it.dismissed))) }
        out.record("")
    }

    /**
     * [added] maps backup ids to items created by this restore; [all] also covers items that were already
     * here. Details, cards and transcripts go only onto new items, so the phone's own copy is never changed.
     */
    private suspend fun restoreKnowledge(
        records: List<KnowledgeRecord>,
        added: Map<Long, Long>,
        all: Map<Long, Long>,
        files: Map<Long, Long>,
    ) {
        val knowledge = repository.knowledge
        val searches = knowledge.savedSearches().map { it.uuid }.toHashSet()
        // Every card on the phone: a merge or replaced capture may have moved one to another item.
        val cards = knowledge.cardUuids().toHashSet()
        val plans = knowledge.planEntries().map { it.uuid }.toHashSet()
        val turns = knowledge.turns().map { it.createdAt to it.question }.toHashSet()
        val aliases = knowledge.aliases().mapTo(HashSet()) { it.word }
        val touched = HashSet<Long>()
        for (record in records) {
            record.entry?.let { entry ->
                added[entry.itemId]?.let {
                    knowledge.put(entry.copy(itemId = it))
                    touched += it
                }
            }
            record.segment?.let { segment ->
                added[segment.itemId]?.let { item ->
                    // A transcript of a file that did not come along has nothing to point at.
                    val file = if (segment.attachmentId == 0L) 0L else files[segment.attachmentId] ?: return@let
                    knowledge.insert(segment.copy(id = 0, itemId = item, attachmentId = file))
                    touched += item
                }
            }
            record.card?.let { card ->
                all[card.itemId]?.let {
                    if (cards.add(card.uuid)) {
                        knowledge.insert(card.copy(id = 0, itemId = it))
                        touched += it
                    }
                }
            }
            record.relation?.let { relation ->
                val from = all[relation.fromId]
                val to = all[relation.toId]
                if (from == null || to == null) return@let
                // A task already here keeps its own blockers, and nothing may end up waiting on itself.
                if (relation.kind == RelationKind.BLOCKED_BY) {
                    val waiting = knowledge.dependencies().map { it.fromId to it.toId }
                    if (relation.fromId !in added || from == to || Dependencies.waitsFor(waiting, to, from)) return@let
                }
                knowledge.insert(relation.copy(id = 0, fromId = from, toId = to))
            }
            record.search?.let { if (searches.add(it.uuid)) knowledge.insert(it.copy(id = 0)) }
            record.past?.let { past -> added[past.itemId]?.let { repository.online.insert(past.copy(id = 0, itemId = it)) } }
            // The words already on this phone are kept as they are.
            record.alias?.let { if (aliases.add(it.word)) knowledge.put(it) }
            record.plan?.let { plan ->
                val item = plan.itemId?.let { all[it] }
                if ((plan.itemId == null || item != null) && plans.add(plan.uuid)) {
                    knowledge.insert(plan.copy(id = 0, itemId = item))
                    item?.let(touched::add)
                }
            }
            record.turn?.let { if (turns.add(it.createdAt to it.question)) knowledge.insert(it.copy(id = 0)) }
            record.resurfaced?.let { (id, at, dismissed) -> added[id]?.let { knowledge.put(Resurfaced(it, at, dismissed)) } }
        }
        touched.forEach { repository.refreshIndex(it) }
    }

    private fun DataOutputStream.record(json: String) {
        val bytes = json.toByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.record(): String = ByteArray(readInt()).also(::readFully).decodeToString()

    private fun bytes(name: String): ByteArray? = try {
        repository.attachments.read(name).use { it.readBytes() }
    } catch (_: Exception) {
        null
    }

    private fun readable(name: String): Boolean = try {
        repository.attachments.read(name).use { input ->
            val sink = ByteArray(1 shl 16)
            while (input.read(sink) != -1) Unit
        }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Everything happens in one transaction that commits only after the last byte has been
     * authenticated. Existing items are never overwritten.
     */
    suspend fun restore(input: InputStream, passphrase: CharArray): RestoreReport = withContext(Dispatchers.IO) {
        val staged = mutableListOf<String>()
        var committed = false
        val source = SourceStream(input)
        try {
            val header = ByteArray(HEADER_BYTES)
            DataInputStream(source).readFully(header)
            val view = DataInputStream(header.inputStream())
            val magic = ByteArray(MAGIC.size).also(view::readFully)
            if (!magic.contentEquals(MAGIC)) throw BackupException("This is not a TuckCue backup.")
            val salt = ByteArray(16).also(view::readFully)
            val rounds = view.readInt()
            // Bounded so a crafted file cannot stall the app.
            if (rounds !in 1..5_000_000) throw BackupException("Unsupported backup settings.")
            val plain = DecryptedStream(streamingAead(key(passphrase, salt, rounds)).newDecryptingStream(source, header))
            val report = repository.db.withWriteTransaction { apply(plain, staged) }
            committed = true
            report
        } catch (e: BackupException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: VaultUnavailableException) {
            throw BackupException(
                "This phone cannot unlock TuckCue's file key, so nothing was restored. Restart the phone and try again.", e,
            )
        } catch (e: FileTooLargeException) {
            throw BackupException("A file in the backup is larger than TuckCue accepts. Nothing was changed.", e)
        } catch (e: Exception) {
            val causes = generateSequence<Throwable>(e) { it.cause }.take(8).toList()
            // Only what the archive's own bytes caused is blamed on the passphrase or the file.
            val message = when {
                e.isOutOfSpace() -> "Not enough free storage to restore. Free some space and try again. Nothing was changed."
                causes.any { it is SourceReadException } ->
                    "The backup file could not be read. Make sure it is still available and try again. Nothing was changed."
                causes.any { it is DamagedBackupException || it is ZipException || it is EOFException } ->
                    "Wrong passphrase or damaged backup. Nothing was changed."
                else -> "Restore did not finish (${e.javaClass.simpleName}). Nothing was changed. Try again, and restart the phone if it keeps failing."
            }
            throw BackupException(message, e)
        } finally {
            if (!committed) staged.forEach(repository.attachments::delete)
        }
    }

    private suspend fun apply(plain: InputStream, staged: MutableList<String>): RestoreReport {
        val zip = ZipInputStream(plain)
        if (zip.nextEntry?.name != MANIFEST) throw BackupException("Backup has no version entry.")
        val version = zip.decode(Int.serializer())
        // Version 1 had no folders, collections or added files; everything else reads the same.
        if (version !in 1..VERSION) throw BackupException("Backup version $version is not supported.")

        var library = LibraryRecord(emptyList(), emptyList(), emptyList())
        val covers = mutableMapOf<String, String>()
        var entry = zip.nextEntry
        if (entry?.name == LIBRARY) {
            library = zip.decode(LibraryRecord.serializer())
            val here = repository.library.collections().mapTo(HashSet()) { it.uuid }
            for (collection in library.collections.filter { it.cover != null }) {
                if (zip.nextEntry?.name != "$COLLECTION_COVER${collection.id}") throw BackupException("Backup is missing files.")
                // A collection already here keeps its own cover.
                if (collection.uuid !in here) covers[collection.uuid] = stageCover(zip, staged)
            }
            entry = zip.nextEntry
        }
        val folderIds = restoreFolders(library.folders)
        val collectionIds = restoreCollections(library.collections, covers)

        var added = 0
        var present = 0
        val conflicts = mutableListOf<String>()
        val ids = mutableMapOf<Long, Long>()
        /** Every backup item this phone now has, whether it was added or already here. */
        val all = mutableMapOf<Long, Long>()
        val fileIds = mutableMapOf<Long, Long>()
        /** The new row the added files that follow belong to; null if their item was already here. */
        var owner: Long? = null
        /** Contents of the files already on this phone's copy of that item, by digest. */
        var kept: Pair<String, Set<String>>? = null
        while (entry != null && (entry.name.startsWith(ITEM) || entry.name.startsWith(ADDED))) {
            if (entry.name.startsWith(ADDED)) {
                val file = zip.decode(Attachment.serializer())
                if (zip.nextEntry?.name != FILES + file.file) throw BackupException("Backup is missing files.")
                kept?.let { (title, digests) -> if (file.sha256 !in digests && title !in conflicts) conflicts += title }
                owner?.let { itemId ->
                    val stored = stage(zip, file.sha256, staged)
                    repository.attach(itemId, stored, file.name, file.mime)?.let { row ->
                        fileIds[file.id] = row.id
                        // Version 2 had no status: text that is present was read.
                        val read = file.extractedText ?: return@let
                        val status = file.status.takeUnless { it == AnalysisStatus.PENDING } ?: AnalysisStatus.LOCAL_COMPLETE
                        repository.setAttachmentText(row.id, read, status, file.note)
                    }
                }
                entry = zip.nextEntry
                continue
            }
            var item = zip.decode(Item.serializer())
            val existing = repository.items.byUuid(item.uuid)
            item.attachment?.let { name ->
                if (zip.nextEntry?.name != FILES + name) throw BackupException("Backup is missing files.")
                if (existing == null) item = item.copy(attachment = stage(zip, item.sha256, staged).name)
            }
            if (item.cover != null) {
                if (zip.nextEntry?.name != "$COVER${item.id}") throw BackupException("Backup is missing files.")
                if (existing == null) item = item.copy(cover = stageCover(zip, staged))
            }
            kept = existing?.let { found -> found.title to repository.library.attachments(found.id).map { it.sha256 }.toSet() }
            if (existing != null) {
                owner = null
                all[item.id] = existing.id
                if (existing.title != item.title || existing.body != item.body ||
                    existing.custom != item.custom || existing.startDay != item.startDay
                ) {
                    conflicts += existing.title
                }
                if (existing.deletedAt != null && item.deletedAt == null) {
                    // Restoring is how the owner gets a deleted item back.
                    repository.restoreFromTrash(existing.id)
                    // As after Undo: what fell due while it was in the trash is skipped, not alerted late.
                    for (stored in repository.reminders.forItem(existing.id)) {
                        val next = Schedule.restored(stored, System.currentTimeMillis(), ZoneId.systemDefault())
                        repository.reminders.updateSchedule(
                            next.id, next.nextAt, next.occurrence, next.snoozedUntil, next.state, next.deliveredAt,
                        )
                    }
                    added++
                } else {
                    present++
                }
            } else {
                val row = item.copy(
                    id = 0, analyzedRevision = 0, folderId = item.folderId?.let(folderIds::get),
                    // Set again from the retrieved page below; nothing restored waits for the network.
                    linkState = null,
                    // The 30 days start again, so an old backup's trash is not purged at the next launch.
                    deletedAt = item.deletedAt?.let { System.currentTimeMillis() },
                )
                owner = repository.insert(row).id
                ids[item.id] = owner
                all[item.id] = owner
                library.memberships.filter { it.first == item.uuid }.forEach { (_, uuid) ->
                    collectionIds[uuid]?.let { repository.library.join(it, ids.getValue(item.id)) }
                }
                library.positions.filter { it.first == item.uuid }.forEach { (_, uuid, position) ->
                    collectionIds[uuid]?.let { repository.library.setPosition(it, ids.getValue(item.id), position) }
                }
                val inserted = repository.items.get(ids.getValue(item.id))!!
                if (privateInBackup(library.folders, library.collections, library.memberships, item.uuid, item.folderId) &&
                    repository.effectivePrivacy(inserted) != Privacy.PRIVATE
                ) {
                    repository.items.update(inserted.copy(privacy = Privacy.PRIVATE))
                }
                added++
            }
            entry = zip.nextEntry
        }
        if (entry?.name == FACTS) {
            val restored = zip.decode(ListSerializer(Fact.serializer()))
            repository.items.addFacts(restored.mapNotNull { fact -> ids[fact.itemId]?.let { fact.copy(id = 0, itemId = it) } })
            entry = zip.nextEntry
        }
        while (entry != null && entry.name.startsWith(SOURCE)) {
            val source = zip.decode(Source.serializer())
            // Only for items added now: the phone's own copy is never overwritten.
            ids[source.itemId]?.let { repository.putSource(source.copy(itemId = it)) }
            entry = zip.nextEntry
        }
        while (entry != null && entry.name.startsWith(RESULT)) {
            val result = zip.decode(AiResult.serializer())
            ids[result.itemId]?.let { repository.online.put(result.copy(itemId = it)) }
            entry = zip.nextEntry
        }
        val knowledge = mutableListOf<KnowledgeRecord>()
        while (entry != null && entry.name.startsWith(KNOWLEDGE)) {
            knowledge += zip.decode(KnowledgeRecord.serializer())
            entry = zip.nextEntry
        }
        restoreKnowledge(knowledge, ids, all, fileIds)
        if (entry?.name != REMINDERS) throw BackupException("Backup is incomplete.")
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        // A merge may have moved a reminder to another item, where it is still held.
        val held = repository.reminders.all().mapTo(HashSet()) { it.uuid }
        for (reminder in zip.decode(ListSerializer(Reminder.serializer()))) {
            val itemId = ids[reminder.itemId] ?: continue
            if (!held.add(reminder.uuid)) continue
            // Recomputed here, in this phone's zone: the stored instant was right only where it was made.
            repository.reminders.insert(Schedule.restored(reminder, now, zone).copy(id = 0, itemId = itemId))
        }
        // The ZIP reader stops early; draining verifies the final segment and detects truncation.
        val sink = ByteArray(8192)
        while (plain.read(sink) != -1) Unit
        return RestoreReport(added, present, conflicts)
    }

    private fun stage(zip: InputStream, sha256: String?, staged: MutableList<String>): StoredFile {
        val stored = repository.attachments.write(zip)
        staged += stored.name
        if (stored.sha256 != sha256) throw BackupException("A file in the backup is damaged.")
        return stored
    }

    private fun stageCover(zip: InputStream, staged: MutableList<String>): String =
        repository.attachments.write(zip).name.also { staged += it }

    /** Folders already here are kept as they are. Returns backup ids mapped to ids on this phone. */
    private suspend fun restoreFolders(folders: List<Folder>): Map<Long, Long> {
        val byUuid = repository.library.folders().associateBy { it.uuid }
        val ids = folders.associate { folder ->
            folder.id to (byUuid[folder.uuid]?.id ?: repository.library.insert(folder.copy(id = 0, parentId = null)))
        }
        // Parents are linked once every folder has its new id.
        folders.filter { it.uuid !in byUuid && it.parentId != null }.forEach {
            repository.library.update(it.copy(id = ids.getValue(it.id), parentId = ids[it.parentId]))
        }
        return ids
    }

    private suspend fun restoreCollections(collections: List<ItemCollection>, covers: Map<String, String>): Map<String, Long> {
        val byUuid = repository.library.collections().associateBy { it.uuid }
        return collections.associate {
            it.uuid to (byUuid[it.uuid]?.id ?: repository.library.insert(it.copy(id = 0, cover = covers[it.uuid])))
        }
    }

    private fun ZipOutputStream.file(entry: String, stored: String) {
        putNextEntry(ZipEntry(entry))
        repository.attachments.read(stored).use { it.copyTo(this) }
        closeEntry()
    }

    private fun ZipOutputStream.bytes(entry: String, data: ByteArray) {
        putNextEntry(ZipEntry(entry))
        write(data)
        closeEntry()
    }

    /** Restore reads each record whole and refuses larger ones, so export must not write them. */
    private fun ZipOutputStream.entry(name: String, json: String, tooLarge: String) {
        val bytes = json.toByteArray()
        if (bytes.size > MAX_RECORD_BYTES) throw BackupException(tooLarge)
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun <T> InputStream.decode(serializer: KSerializer<T>): T {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (out.size() + count > MAX_RECORD_BYTES) throw BackupException("A backup record is too large.")
            out.write(buffer, 0, count)
        }
        return try {
            Json.decodeFromString(serializer, out.toByteArray().decodeToString())
        } catch (e: IllegalArgumentException) {
            // SerializationException is one: the record is not what this version writes.
            throw DamagedBackupException(e)
        }
    }

    private fun header(salt: ByteArray, rounds: Int): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).apply {
            write(MAGIC)
            write(salt)
            writeInt(rounds)
        }
    }.toByteArray()

    private fun key(passphrase: CharArray, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, rounds, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        const val MIN_PASSPHRASE = 10
        // 3 added the owner's corrections, and tags, favourites and repeating tasks on items. 4 added
        // retrieved pages and AI results. 5 added structured details, links, saved searches, study
        // cards, plans, transcripts and assistant history. 6 added start days, custom fields, covers,
        // blockers and the order within collections. 7 added earlier AI results and search aliases.
        private const val VERSION = 7
        private const val COVER = "cover/item/"
        private const val COLLECTION_COVER = "cover/collection/"
        private const val KNOWLEDGE = "knowledge/"
        private const val SOURCE = "source/"
        private const val RESULT = "ai/"
        private const val LIBRARY = "library.json"
        private const val ADDED = "added/"
        private const val MANIFEST = "version.json"
        private const val ITEM = "item/"
        private const val FILES = "files/"
        private const val REMINDERS = "reminders.json"
        private const val FACTS = "facts.json"
        internal const val MAX_RECORD_BYTES = 20 shl 20
        private val MAGIC = "TCBK1".toByteArray()
        private val HEADER_BYTES = MAGIC.size + 16 + 4
    }
}

/** Reading the backup file itself failed: the provider or storage, not the archive's contents. */
private class SourceReadException(cause: IOException) : IOException(cause)

/** The archive's bytes failed authentication or do not form a valid backup. */
private class DamagedBackupException(cause: Exception) : IOException(cause)

/** Marks failures of the backup file's own reads, so they are not taken for a damaged archive. */
private class SourceStream(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = source { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = source { super.read(b, off, len) }
    override fun skip(n: Long): Long = source { super.skip(n) }
    override fun available(): Int = source { super.available() }

    private inline fun <T> source(block: () -> T): T = try {
        block()
    } catch (e: SourceReadException) {
        throw e
    } catch (e: IOException) {
        throw SourceReadException(e)
    }
}

/** Any other failure of the decrypting stream means the ciphertext did not authenticate or ended early. */
private class DecryptedStream(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = checked { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = checked { super.read(b, off, len) }
    override fun skip(n: Long): Long = checked { super.skip(n) }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (e: SourceReadException) {
        throw e
    } catch (e: IOException) {
        throw DamagedBackupException(e)
    }
}
