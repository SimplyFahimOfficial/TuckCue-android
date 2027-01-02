package dev.tuckcue.app.storage

import androidx.room3.AutoMigration
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Fts5
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RawQuery
import androidx.room3.RoomDatabase
import androidx.room3.RoomRawQuery
import androidx.room3.Update
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import java.util.UUID

enum class Kind { NOTE, TASK, URL, TEXT, IMAGE, AUDIO, VIDEO, PDF, FILE }

enum class CaptureStatus { COPYING, SAVED, FAILED }

enum class AnalysisStatus { PENDING, RUNNING, LOCAL_COMPLETE, PARTIAL, AI_COMPLETE, AWAITING_CONSENT, QUEUED, UNSUPPORTED, FAILED }

/** PRIVATE never leaves the device, PREVIEW asks every time, PUBLIC may use a standing consent. */
enum class Privacy { PRIVATE, PREVIEW, PUBLIC }

@Serializable
@Entity(tableName = "items", indices = [Index("uuid", unique = true), Index("sha256"), Index("createdAt"), Index("folderId")])
data class Item(
    @PrimaryKey(autoGenerate = true) override val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    override val kind: Kind,
    override val title: String,
    val titleEdited: Boolean = false,
    /** Original user or shared text. Analysis never writes this column. */
    val body: String = "",
    val sourceUrl: String? = null,
    /** File name inside the encrypted attachment store. */
    val attachment: String? = null,
    val mime: String? = null,
    val sizeBytes: Long = 0,
    val sha256: String? = null,
    /** Technical metadata such as pixel size or page count. */
    val meta: String = "",
    val extractedText: String = "",
    /** AI output, kept apart from source text so it is never analysed again. */
    val summary: String = "",
    val tags: String = "",
    override val captureStatus: CaptureStatus = CaptureStatus.SAVED,
    override val analysisStatus: AnalysisStatus = AnalysisStatus.PENDING,
    override val analysisNote: String = "",
    val privacy: Privacy = defaultPrivacy(kind),
    val revision: Int = 1,
    val analyzedRevision: Int = 0,
    val aiRevision: Int = 0,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    /** Null means the item is not filed. Not a foreign key: deleting a folder moves its items first. */
    val folderId: Long? = null,
    /** Set while the item is in the trash. */
    val deletedAt: Long? = null,
    /** Tasks only. */
    override val completedAt: Long? = null,
    /** Tasks only: the due date as an epoch day. A due date never schedules anything by itself. */
    override val dueDay: Long? = null,
    @ColumnInfo(defaultValue = "0") val favorite: Boolean = false,
    /** Set while the item is archived: kept, but out of the everyday lists and searches. */
    val archivedAt: Long? = null,
    /** The owner's tags, space separated with a space at each end; see [Tags]. */
    @ColumnInfo(defaultValue = "") val userTags: String = "",
    /** 0 means never read by this version, -1 means read the file again. */
    @ColumnInfo(defaultValue = "0") val extractorVersion: Int = 0,
    /** Tasks only. */
    @ColumnInfo(defaultValue = "NONE") val recurrence: Recurrence = Recurrence.NONE,
    /** Tasks only: the first due day of a repeating task, so month ends do not drift. */
    val repeatFrom: Long? = null,
    /** Tasks only: 1 is high priority. */
    @ColumnInfo(defaultValue = "0") val priority: Int = 0,
    /** Tasks only: the uuid of the item this task was made from. */
    val sourceUuid: String? = null,
    /** Links only: what was retrieved of the page, kept here so lists can show it. */
    override val linkState: LinkState? = null,
    /** When the owner last opened it, for resurfacing what was forgotten. */
    val lastOpenedAt: Long? = null,
    /** Tasks only: the epoch day before which it is not yet due now. Due days and reminders ignore it. */
    override val startDay: Long? = null,
    /** The owner's own name and value pairs, as JSON written by [EntryFields]; empty when there are none. */
    @ColumnInfo(defaultValue = "") val custom: String = "",
    /** File name of the cover picture inside the encrypted attachment store. */
    val cover: String? = null,
) : Listed {
    override val thumbnail: String? get() = cover ?: attachment.takeIf { kind == Kind.IMAGE }
}

object Tags {
    fun list(stored: String) = stored.split(' ').filter { it.isNotEmpty() }

    fun store(tags: Iterable<String>): String = tags
        .map { it.trim().trimStart('#').lowercase().replace(Regex("\\s+"), "-").take(40) }
        .filter { it.isNotEmpty() }.distinct()
        .let { if (it.isEmpty()) "" else it.joinToString(" ", " ", " ") }
}

@Serializable
@Entity(tableName = "folders", indices = [Index("uuid", unique = true)])
data class Folder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val name: String,
    val parentId: Long? = null,
    /** Everything inside is treated as private. */
    val isPrivate: Boolean = false,
)

@Serializable
@Entity(tableName = "collections", indices = [Index("uuid", unique = true)])
data class ItemCollection(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val name: String,
    val isPrivate: Boolean = false,
    /** File name of the cover picture inside the encrypted attachment store. */
    val cover: String? = null,
)

@Entity(
    tableName = "memberships",
    primaryKeys = ["collectionId", "itemId"],
    foreignKeys = [
        ForeignKey(ItemCollection::class, ["id"], ["collectionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("itemId")],
)
data class Membership(
    val collectionId: Long,
    val itemId: Long,
    /** The owner's order within the collection; 0 until they arrange it, which lists new members first. */
    @ColumnInfo(defaultValue = "0") val position: Int = 0,
)

/** A file added to an item, beside the captured original the item row itself holds. */
@Serializable
@Entity(
    tableName = "attachments",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId"), Index("uuid", unique = true)],
)
data class Attachment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val itemId: Long,
    /** File name inside the encrypted attachment store. */
    val file: String,
    val name: String,
    val mime: String? = null,
    val sizeBytes: Long,
    val sha256: String,
    /** Null until something was read. */
    val extractedText: String? = null,
    @ColumnInfo(defaultValue = "PENDING") val status: AnalysisStatus = AnalysisStatus.PENDING,
    @ColumnInfo(defaultValue = "") val note: String = "",
    /** Reads started and not finished, so a file that crashes a parser is not retried forever. */
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
)

/** Editor text not yet applied to its item, with the text the edit started from. */
@Entity(tableName = "drafts")
data class EditDraft(
    /** The item being edited, or [NEW_NOTE]. */
    @PrimaryKey val itemId: Long,
    val title: String,
    val body: String,
    val baseTitle: String,
    val baseBody: String,
    val updatedAt: Long,
) {
    companion object {
        const val NEW_NOTE = 0L
    }
}

/** What a list row or status line needs, so lists never load an item's full text. */
interface Listed {
    val id: Long
    val kind: Kind
    val title: String
    val captureStatus: CaptureStatus
    val analysisStatus: AnalysisStatus
    val analysisNote: String
    val completedAt: Long?
    val dueDay: Long?
    val startDay: Long?
    val linkState: LinkState?
    /** A stored picture that stands for the item in a list, if it has one. */
    val thumbnail: String?
}

data class ListEntry(
    override val id: Long,
    override val kind: Kind,
    override val title: String,
    override val captureStatus: CaptureStatus,
    override val analysisStatus: AnalysisStatus,
    override val analysisNote: String,
    val createdAt: Long,
    override val completedAt: Long?,
    override val dueDay: Long?,
    val favorite: Boolean,
    val priority: Int,
    val recurrence: Recurrence,
    /** The start of a task's text, for checklist progress; empty for other kinds. */
    val preview: String,
    override val linkState: LinkState?,
    override val startDay: Long?,
    /** A task waiting on another that is still open. */
    val blocked: Boolean,
    override val thumbnail: String?,
) : Listed

private const val ENTRY = "items.id, items.kind, items.title, captureStatus, analysisStatus, analysisNote, createdAt, completedAt, " +
    "dueDay, favorite, priority, recurrence, linkState, CASE WHEN items.kind = 'TASK' THEN substr(body, 1, 4000) ELSE '' END AS preview, " +
    "startDay, EXISTS(SELECT 1 FROM relations JOIN items AS blocker ON blocker.id = relations.toId WHERE relations.fromId = items.id " +
    "AND relations.kind = 'BLOCKED_BY' AND blocker.completedAt IS NULL AND blocker.deletedAt IS NULL) AS blocked, " +
    "COALESCE(cover, CASE WHEN items.kind = 'IMAGE' THEN attachment END, " +
    "(SELECT imageFile FROM sources WHERE sources.itemId = items.id)) AS thumbnail"

fun defaultPrivacy(kind: Kind) =
    if (kind == Kind.NOTE || kind == Kind.TASK || kind == Kind.TEXT) Privacy.PRIVATE else Privacy.PREVIEW

enum class FactType { DATE, AMOUNT, TIME, EMAIL, PHONE, ADDRESS, ACTION }

/** FOUND rows are rebuilt from the text at will; the others record what the owner decided. */
enum class FactState { FOUND, CORRECTED, DISMISSED, ACCEPTED }

/** A suggestion with no day. */
const val NO_DAY = Long.MIN_VALUE

/**
 * Something read from an item, with the words it came from. DATE is an epoch day, AMOUNT is in minor
 * units, TIME is minutes after midnight, ACTION is the suggested due day or [NO_DAY].
 */
@Serializable
@Entity(
    tableName = "facts",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId"), Index("type", "value")],
)
data class Fact(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    val type: FactType,
    val value: Long,
    val currency: String? = null,
    /** The sentence or line it was read from. */
    val quote: String,
    /** What was matched: the date wording, the address, the suggested task. */
    @ColumnInfo(defaultValue = "") val text: String = "",
    /** A suggested time of day. */
    val minutes: Int? = null,
    /** Uncertain: hard-to-read OCR, an ambiguous or assumed date, a guessed address. */
    @ColumnInfo(defaultValue = "0") val low: Boolean = false,
    @ColumnInfo(defaultValue = "FOUND") val state: FactState = FactState.FOUND,
    /** Identity across re-reading, so a decision is not asked for twice. */
    @ColumnInfo(defaultValue = "") val key: String = "",
)

data class SavedLink(val id: Long, val sourceUrl: String)

data class Suggestion(
    val id: Long,
    val itemId: Long,
    val value: Long,
    val minutes: Int?,
    val text: String,
    val quote: String,
    val low: Boolean,
    val sourceTitle: String,
)

/** A live alert for the calendar. */
data class UpcomingAlert(val id: Long, val itemId: Long, val text: String, val at: Long)

enum class Recurrence { NONE, DAILY, WEEKDAYS, WEEKLY, MONTHLY, YEARLY }

enum class ReminderState { SCHEDULED, FIRED, DONE, CANCELLED }

@Serializable
@Entity(
    tableName = "reminders",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId"), Index("uuid", unique = true)],
)
data class Reminder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val itemId: Long,
    val text: String,
    /** ISO local date-time of the first occurrence. */
    val startLocal: String,
    /** Null means the reminder follows the phone's current zone. */
    val zone: String? = null,
    val recurrence: Recurrence = Recurrence.NONE,
    /** Every this many days, weeks, months or years. */
    @ColumnInfo(defaultValue = "1") val interval: Int = 1,
    val occurrence: Int = 0,
    val nextAt: Long,
    /** Set by Snooze; fires instead of the regular time without moving the series. */
    val snoozedUntil: Long? = null,
    val state: ReminderState = ReminderState.SCHEDULED,
    /**
     * Due time of the alert whose Done and Snooze buttons are still valid; null once one was used.
     * It describes this device's notification, so backups leave it out.
     */
    @kotlinx.serialization.Transient val deliveredAt: Long? = null,
)

/**
 * Standalone FTS5 index holding normalised text. The `M*` category keeps Devanagari and Bengali
 * vowel signs inside words; the default unicode61 categories split them apart.
 */
@Fts5(tokenizer = "unicode61", tokenizerArgs = ["categories", "'L* M* N* Co'"])
@Entity(tableName = "search_doc")
data class SearchDoc(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowid: Long,
    val content: String,
)

@Dao
interface ItemDao {
    @Insert suspend fun insert(item: Item): Long

    @Update suspend fun update(item: Item)

    @Query("SELECT * FROM items WHERE id = :id")
    suspend fun get(id: Long): Item?

    @Query("SELECT * FROM items WHERE id = :id")
    fun observe(id: Long): Flow<Item?>

    @Query("SELECT $ENTRY FROM items WHERE deletedAt IS NULL AND archivedAt IS NULL ORDER BY createdAt DESC, id DESC LIMIT :limit")
    fun observePage(limit: Int): Flow<List<ListEntry>>

    /** Everything worth keeping, including failed captures: their notes and reminders are real. */
    @Query("SELECT id FROM items WHERE captureStatus != 'COPYING' ORDER BY id")
    suspend fun backupIds(): List<Long>

    @Query("SELECT count(*) FROM items WHERE captureStatus = 'COPYING'")
    suspend fun copying(): Int

    @Query("SELECT count(*) FROM items WHERE id > :id")
    suspend fun countAfter(id: Long): Int

    @Query(
        "SELECT (SELECT count(*) FROM items WHERE attachment = :name) + (SELECT count(*) FROM attachments WHERE file = :name) + " +
            "(SELECT count(*) FROM sources WHERE imageFile = :name) + (SELECT count(*) FROM items WHERE cover = :name) + " +
            "(SELECT count(*) FROM collections WHERE cover = :name)",
    )
    suspend fun attachmentUses(name: String): Int

    /** Every file a row points to; anything else in the store is deleted as a leftover. */
    @Query(
        "SELECT attachment FROM items WHERE attachment IS NOT NULL UNION SELECT file FROM attachments " +
            "UNION SELECT imageFile FROM sources WHERE imageFile IS NOT NULL " +
            "UNION SELECT cover FROM items WHERE cover IS NOT NULL UNION SELECT cover FROM collections WHERE cover IS NOT NULL",
    )
    suspend fun attachmentNames(): List<String>

    /** Links saved without any note; used to spot the same link with new tracking parameters. */
    @Query("SELECT * FROM items WHERE kind = 'URL' AND captureStatus = 'SAVED' AND body = sourceUrl AND deletedAt IS NULL")
    suspend fun bareLinks(): List<Item>

    @Query("SELECT * FROM items ORDER BY id")
    suspend fun all(): List<Item>

    @Query("SELECT * FROM items WHERE uuid = :uuid")
    suspend fun byUuid(uuid: String): Item?

    @Query("SELECT * FROM items WHERE sha256 = :sha256 AND captureStatus = 'SAVED' AND deletedAt IS NULL AND id != :exceptId LIMIT 1")
    suspend fun bySha(sha256: String, exceptId: Long): Item?

    @Query("SELECT * FROM items WHERE kind = :kind AND body = :body AND captureStatus = 'SAVED' AND attachment IS NULL AND deletedAt IS NULL LIMIT 1")
    suspend fun sameText(kind: Kind, body: String): Item?

    @Query("SELECT * FROM items WHERE captureStatus = 'COPYING' AND createdAt < :before")
    suspend fun interrupted(before: Long): List<Item>

    @Query(
        "SELECT id FROM items WHERE captureStatus = 'SAVED' AND (analyzedRevision < revision OR analysisStatus = 'RUNNING' " +
            "OR (analysisStatus = 'QUEUED' AND aiRevision < revision) " +
            "OR extractorVersion < 1 OR id IN (SELECT itemId FROM attachments WHERE status IN ('PENDING', 'RUNNING')))",
    )
    suspend fun needingAnalysis(): List<Long>

    @Query("DELETE FROM items WHERE id = :id")
    suspend fun delete(id: Long)

    /** Open tasks first, so the limit only ever cuts off old completed ones. */
    @Query(
        "SELECT $ENTRY FROM items WHERE kind = 'TASK' AND captureStatus = 'SAVED' AND deletedAt IS NULL AND archivedAt IS NULL " +
            "ORDER BY completedAt IS NOT NULL, completedAt DESC, dueDay IS NULL, dueDay, priority DESC, createdAt DESC LIMIT :limit",
    )
    fun observeTasks(limit: Int): Flow<List<ListEntry>>

    @Query(
        "SELECT $ENTRY FROM items WHERE captureStatus = 'SAVED' AND deletedAt IS NULL AND archivedAt IS NULL " +
            "AND analysisStatus IN ('PENDING', 'RUNNING', 'QUEUED', 'AWAITING_CONSENT') ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    fun observeAwaitingAnalysis(limit: Int): Flow<List<ListEntry>>

    @Query("SELECT $ENTRY FROM items WHERE deletedAt IS NOT NULL ORDER BY deletedAt DESC")
    fun observeTrash(): Flow<List<ListEntry>>

    @Query("SELECT id FROM items WHERE deletedAt IS NOT NULL AND deletedAt < :before")
    suspend fun trashedBefore(before: Long): List<Long>

    /** Trashed items and completed tasks keep their reminders but must not alert. */
    @Query("SELECT count(*) > 0 FROM items WHERE id = :id AND (deletedAt IS NOT NULL OR completedAt IS NOT NULL)")
    suspend fun isQuiet(id: Long): Boolean

    @Query("SELECT $ENTRY FROM items WHERE folderId = :folderId AND deletedAt IS NULL AND archivedAt IS NULL ORDER BY createdAt DESC LIMIT :limit")
    fun observeInFolder(folderId: Long, limit: Int): Flow<List<ListEntry>>

    @Query(
        "SELECT $ENTRY FROM items JOIN memberships ON memberships.itemId = items.id " +
            "WHERE collectionId = :collectionId AND deletedAt IS NULL AND archivedAt IS NULL " +
            "ORDER BY position, createdAt DESC, items.id DESC LIMIT :limit",
    )
    fun observeInCollection(collectionId: Long, limit: Int): Flow<List<ListEntry>>

    @Query("UPDATE items SET lastOpenedAt = :at WHERE id = :id")
    suspend fun opened(id: Long, at: Long)

    @Query("UPDATE items SET sourceUuid = :to WHERE sourceUuid = :from")
    suspend fun repointSource(from: String, to: String)

    @Query("SELECT id FROM items WHERE id > :after ORDER BY id LIMIT 200")
    suspend fun idsAfter(after: Long): List<Long>

    /** Every item has exactly one search row; anything else means the index needs rebuilding. */
    @Query(
        "SELECT (SELECT count(*) FROM items WHERE id NOT IN (SELECT rowid FROM search_doc)) + " +
            "(SELECT count(*) FROM search_doc WHERE rowid NOT IN (SELECT id FROM items))",
    )
    suspend fun indexDamage(): Int

    /** Every saved link not in the trash, for spotting imports already held. */
    @Query("SELECT id, sourceUrl FROM items WHERE sourceUrl IS NOT NULL AND deletedAt IS NULL AND captureStatus = 'SAVED'")
    suspend fun links(): List<SavedLink>

    /** As [links], but only items that are links, not notes that mention one. */
    @Query("SELECT id, sourceUrl FROM items WHERE kind = 'URL' AND sourceUrl IS NOT NULL AND deletedAt IS NULL AND captureStatus = 'SAVED'")
    suspend fun linkItems(): List<SavedLink>

    /** Ids of saved items holding the same file, text or link; one comma separated row per group. */
    @Query(
        "SELECT group_concat(id) FROM items WHERE captureStatus = 'SAVED' AND deletedAt IS NULL AND sha256 IS NOT NULL " +
            "GROUP BY kind, sha256 HAVING count(*) > 1 UNION " +
            "SELECT group_concat(id) FROM items WHERE captureStatus = 'SAVED' AND deletedAt IS NULL AND attachment IS NULL " +
            "AND body != '' AND completedAt IS NULL GROUP BY kind, body, dueDay, recurrence HAVING count(*) > 1",
    )
    suspend fun duplicateGroups(): List<String>

    @Query("UPDATE items SET folderId = :to WHERE folderId = :from")
    suspend fun refile(from: Long, to: Long?)

    @Query("SELECT $ENTRY FROM items WHERE id IN (:ids)")
    suspend fun entries(ids: List<Long>): List<ListEntry>

    @Query("SELECT * FROM items WHERE sourceUuid = :uuid AND kind = 'TASK' AND completedAt IS NULL AND deletedAt IS NULL ORDER BY id")
    fun observeTasksFrom(uuid: String): Flow<List<Item>>

    @RawQuery
    suspend fun search(query: RoomRawQuery): List<Item>

    @Insert suspend fun addFacts(facts: List<Fact>)

    @Query("DELETE FROM facts WHERE itemId = :itemId")
    suspend fun clearFacts(itemId: Long)

    @Query("SELECT * FROM facts WHERE itemId = :itemId ORDER BY id")
    suspend fun facts(itemId: Long): List<Fact>

    @Query("SELECT * FROM facts WHERE itemId = :itemId ORDER BY type, id")
    fun observeFacts(itemId: Long): Flow<List<Fact>>

    @Query("SELECT * FROM facts WHERE id = :id")
    suspend fun fact(id: Long): Fact?

    @Update suspend fun update(fact: Fact)

    /** What the owner decided, which a backup must keep. */
    @Query("SELECT * FROM facts WHERE itemId = :itemId AND state != 'FOUND' ORDER BY id")
    suspend fun decisions(itemId: Long): List<Fact>

    /** Open suggestions, dated ones first. A task is already a task, so it suggests nothing. */
    @Query(
        "SELECT facts.id, itemId, value, minutes, text, quote, low, items.title AS sourceTitle FROM facts " +
            "JOIN items ON items.id = facts.itemId WHERE type = 'ACTION' AND state = 'FOUND' AND deletedAt IS NULL " +
            "AND archivedAt IS NULL AND items.kind != 'TASK' " +
            "ORDER BY value = -9223372036854775808, value, createdAt DESC LIMIT :limit",
    )
    fun observeSuggestions(limit: Int): Flow<List<Suggestion>>

    @RawQuery
    suspend fun ids(query: RoomRawQuery): List<Long>

    @Query("SELECT * FROM items WHERE id IN (:ids)")
    suspend fun byIds(ids: List<Long>): List<Item>

    @Query("SELECT count(*) FROM search_doc")
    suspend fun indexed(): Int

    @Query("SELECT DISTINCT sourceUrl FROM items WHERE sourceUrl IS NOT NULL AND deletedAt IS NULL")
    suspend fun sourceUrls(): List<String>

    @Query("INSERT OR REPLACE INTO search_doc(rowid, content) VALUES (:id, :content)")
    suspend fun index(id: Long, content: String)

    @Query("DELETE FROM search_doc WHERE rowid = :id")
    suspend fun unindex(id: Long)

    @Query("DELETE FROM search_doc WHERE rowid NOT IN (SELECT id FROM items)")
    suspend fun dropOrphanIndex()

    @Query("DELETE FROM search_doc")
    suspend fun clearIndex()
}

@Dao
interface ReminderDao {
    /** Emits whenever anything a search reads has changed, not only the item rows. */
    @Query(
        "SELECT (SELECT count(*) FROM items) + (SELECT count(*) FROM facts) + " +
            "(SELECT count(*) FROM attachments) + (SELECT count(*) FROM memberships) + " +
            // Card and plan edits reach the index; a plan line without an item is searched where it is.
            "(SELECT count(*) FROM search_doc) + (SELECT count(*) FROM plan_entries) + (SELECT count(*) FROM aliases)",
    )
    fun observeSearchable(): Flow<Long>

    @Insert suspend fun insert(reminder: Reminder): Long

    /** Schedule columns only: an import merge may move the reminder to another item meanwhile. */
    @Query(
        "UPDATE reminders SET nextAt = :nextAt, occurrence = :occurrence, snoozedUntil = :snoozedUntil, " +
            "state = :state, deliveredAt = :deliveredAt WHERE id = :id",
    )
    suspend fun updateSchedule(id: Long, nextAt: Long, occurrence: Int, snoozedUntil: Long?, state: ReminderState, deliveredAt: Long?)

    @Query("UPDATE reminders SET itemId = :to WHERE itemId = :from")
    suspend fun move(from: Long, to: Long)

    @Query("SELECT * FROM reminders WHERE id = :id")
    suspend fun get(id: Long): Reminder?

    @Query("SELECT * FROM reminders WHERE itemId = :itemId ORDER BY nextAt")
    fun observeFor(itemId: Long): Flow<List<Reminder>>

    @Query("SELECT * FROM reminders WHERE itemId = :itemId")
    suspend fun forItem(itemId: Long): List<Reminder>

    @Query(
        "SELECT reminders.* FROM reminders JOIN items ON items.id = reminders.itemId " +
            "WHERE state = 'SCHEDULED' AND deletedAt IS NULL AND completedAt IS NULL",
    )
    suspend fun scheduled(): List<Reminder>

    @Query("SELECT * FROM reminders ORDER BY id")
    suspend fun all(): List<Reminder>

    @Query(
        "SELECT reminders.id, itemId, text, COALESCE(snoozedUntil, nextAt) AS at FROM reminders " +
            "JOIN items ON items.id = reminders.itemId WHERE state = 'SCHEDULED' AND deletedAt IS NULL AND completedAt IS NULL " +
            "ORDER BY at",
    )
    fun observeUpcoming(): Flow<List<UpcomingAlert>>
}

/** Folders, collections, added files and drafts. */
@Dao
interface LibraryDao {
    @Insert suspend fun insert(folder: Folder): Long

    @Update suspend fun update(folder: Folder)

    @Query("DELETE FROM folders WHERE id = :id")
    suspend fun deleteFolder(id: Long)

    @Query("SELECT * FROM folders WHERE id = :id")
    suspend fun folder(id: Long): Folder?

    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE")
    suspend fun folders(): List<Folder>

    @Query("SELECT * FROM folders ORDER BY name COLLATE NOCASE")
    fun observeFolders(): Flow<List<Folder>>

    @Query("UPDATE folders SET parentId = :to WHERE parentId = :from")
    suspend fun reparent(from: Long, to: Long?)

    @Insert suspend fun insert(collection: ItemCollection): Long

    @Update suspend fun update(collection: ItemCollection)

    @Query("DELETE FROM collections WHERE id = :id")
    suspend fun deleteCollection(id: Long)

    @Query("SELECT * FROM collections ORDER BY name COLLATE NOCASE")
    suspend fun collections(): List<ItemCollection>

    @Query("SELECT * FROM collections ORDER BY name COLLATE NOCASE")
    fun observeCollections(): Flow<List<ItemCollection>>

    @Query("SELECT * FROM collections WHERE id = :id")
    suspend fun collection(id: Long): ItemCollection?

    @Query("SELECT * FROM memberships")
    suspend fun memberships(): List<Membership>

    @Query("UPDATE memberships SET position = :position WHERE collectionId = :collectionId AND itemId = :itemId")
    suspend fun setPosition(collectionId: Long, itemId: Long, position: Int)

    /** Places move with them; where [to] is already a member its own place stays. */
    @Query("UPDATE OR IGNORE memberships SET itemId = :to WHERE itemId = :from")
    suspend fun moveMemberships(from: Long, to: Long)

    @Query("INSERT OR IGNORE INTO memberships(collectionId, itemId) VALUES (:collectionId, :itemId)")
    suspend fun join(collectionId: Long, itemId: Long)

    @Query("DELETE FROM memberships WHERE collectionId = :collectionId AND itemId = :itemId")
    suspend fun leave(collectionId: Long, itemId: Long)

    @Query("SELECT collections.* FROM collections JOIN memberships ON collectionId = collections.id WHERE itemId = :itemId")
    suspend fun collectionsOf(itemId: Long): List<ItemCollection>

    @Query("SELECT collections.* FROM collections JOIN memberships ON collectionId = collections.id WHERE itemId = :itemId")
    fun observeCollectionsOf(itemId: Long): Flow<List<ItemCollection>>

    @Insert suspend fun insert(attachment: Attachment): Long

    @Update suspend fun update(attachment: Attachment)

    @Query("SELECT * FROM attachments WHERE itemId = :itemId ORDER BY id")
    suspend fun attachments(itemId: Long): List<Attachment>

    @Query("SELECT * FROM attachments WHERE itemId = :itemId ORDER BY id")
    fun observeAttachments(itemId: Long): Flow<List<Attachment>>

    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun attachment(id: Long): Attachment?

    @Query("DELETE FROM attachments WHERE id = :id")
    suspend fun deleteAttachment(id: Long)

    @Query("UPDATE attachments SET itemId = :to WHERE itemId = :from")
    suspend fun moveAttachments(from: Long, to: Long)

    @Query("INSERT OR REPLACE INTO drafts(itemId, title, body, baseTitle, baseBody, updatedAt) VALUES (:itemId, :title, :body, :baseTitle, :baseBody, :updatedAt)")
    suspend fun putDraft(itemId: Long, title: String, body: String, baseTitle: String, baseBody: String, updatedAt: Long)

    @Query("SELECT * FROM drafts WHERE itemId = :itemId")
    suspend fun draft(itemId: Long): EditDraft?

    /** A trashed item's draft waits with it, and returns if it is restored. */
    @Query(
        "SELECT * FROM drafts WHERE itemId != :except AND itemId NOT IN (SELECT id FROM items WHERE deletedAt IS NOT NULL) " +
            "ORDER BY updatedAt DESC",
    )
    fun observeDrafts(except: Long): Flow<List<EditDraft>>

    @Query("SELECT count(*) FROM drafts")
    suspend fun draftCount(): Int

    @Query("DELETE FROM drafts WHERE itemId = :itemId")
    suspend fun dropDraft(itemId: Long)
}

@Database(
    entities = [
        Item::class, Fact::class, Reminder::class, SearchDoc::class,
        Folder::class, ItemCollection::class, Membership::class, Attachment::class, EditDraft::class,
        Source::class, AiJob::class, AiResult::class, Usage::class, ImportBatch::class, ImportEntry::class,
        Entry::class, Relation::class, SavedSearch::class, StudyCard::class, PlanEntry::class, ContentSegment::class,
        MediaJob::class, ChatTurn::class, Resurfaced::class, PastResult::class, SearchAlias::class,
    ],
    version = 9,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4, spec = ReadAttachments::class),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6, spec = RequestIds::class),
        AutoMigration(from = 6, to = 7),
        AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9),
    ],
)
abstract class TuckCueDatabase : RoomDatabase() {
    abstract fun items(): ItemDao
    abstract fun reminders(): ReminderDao
    abstract fun library(): LibraryDao
    abstract fun online(): OnlineDao
    abstract fun knowledge(): KnowledgeDao
}

/** Gives requests queued by version 5 an identity of their own. */
class RequestIds : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL("UPDATE ai_jobs SET requestId = lower(hex(randomblob(16))) WHERE requestId = ''")
        connection.execSQL("UPDATE sources SET requestId = lower(hex(randomblob(16))) WHERE requestId = ''")
    }
}

/** Version 3 stored "" both for "nothing found" and "stopped while reading": read those once more. */
class ReadAttachments : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL("UPDATE attachments SET status = 'LOCAL_COMPLETE' WHERE extractedText != ''")
        connection.execSQL("UPDATE attachments SET extractedText = NULL WHERE extractedText = ''")
    }
}
