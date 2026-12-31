package dev.tuckcue.app.storage

import androidx.room3.AutoMigration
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
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val kind: Kind,
    val title: String,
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
    val captureStatus: CaptureStatus = CaptureStatus.SAVED,
    val analysisStatus: AnalysisStatus = AnalysisStatus.PENDING,
    val analysisNote: String = "",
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
    val completedAt: Long? = null,
    /** Tasks only: the due date as an epoch day. A due date never schedules anything by itself. */
    val dueDay: Long? = null,
)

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
data class Membership(val collectionId: Long, val itemId: Long)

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
    /** Null until reading has been attempted. */
    val extractedText: String? = null,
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

fun defaultPrivacy(kind: Kind) =
    if (kind == Kind.NOTE || kind == Kind.TASK || kind == Kind.TEXT) Privacy.PRIVATE else Privacy.PREVIEW

enum class FactType { DATE, AMOUNT }

/** Structured values for date and amount filtering. DATE is an epoch day, AMOUNT is in minor units. */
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
    val quote: String,
)

enum class Recurrence { NONE, DAILY, WEEKLY, MONTHLY }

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

    @Query("SELECT * FROM items WHERE deletedAt IS NULL ORDER BY createdAt DESC, id DESC LIMIT 200")
    fun observeRecent(): Flow<List<Item>>

    /** Everything worth keeping, including failed captures: their notes and reminders are real. */
    @Query("SELECT id FROM items WHERE captureStatus != 'COPYING' ORDER BY id")
    suspend fun backupIds(): List<Long>

    @Query("SELECT count(*) FROM items WHERE captureStatus = 'COPYING'")
    suspend fun copying(): Int

    @Query("SELECT count(*) FROM items WHERE id > :id")
    suspend fun countAfter(id: Long): Int

    @Query("SELECT (SELECT count(*) FROM items WHERE attachment = :name) + (SELECT count(*) FROM attachments WHERE file = :name)")
    suspend fun attachmentUses(name: String): Int

    /** Every file a row points to; anything else in the store is deleted as a leftover. */
    @Query("SELECT attachment FROM items WHERE attachment IS NOT NULL UNION SELECT file FROM attachments")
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
            "OR id IN (SELECT itemId FROM attachments WHERE extractedText IS NULL))",
    )
    suspend fun needingAnalysis(): List<Long>

    @Query("DELETE FROM items WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM items WHERE kind = 'TASK' AND captureStatus = 'SAVED' AND deletedAt IS NULL ORDER BY completedAt DESC, dueDay IS NULL, dueDay, createdAt DESC")
    fun observeTasks(): Flow<List<Item>>

    @Query("SELECT * FROM items WHERE deletedAt IS NOT NULL ORDER BY deletedAt DESC")
    fun observeTrash(): Flow<List<Item>>

    @Query("SELECT id FROM items WHERE deletedAt IS NOT NULL AND deletedAt < :before")
    suspend fun trashedBefore(before: Long): List<Long>

    /** Trashed items and completed tasks keep their reminders but must not alert. */
    @Query("SELECT count(*) > 0 FROM items WHERE id = :id AND (deletedAt IS NOT NULL OR completedAt IS NOT NULL)")
    suspend fun isQuiet(id: Long): Boolean

    @Query("SELECT * FROM items WHERE folderId = :folderId AND deletedAt IS NULL ORDER BY createdAt DESC")
    fun observeInFolder(folderId: Long): Flow<List<Item>>

    @Query("SELECT items.* FROM items JOIN memberships ON memberships.itemId = items.id WHERE collectionId = :collectionId AND deletedAt IS NULL ORDER BY createdAt DESC")
    fun observeInCollection(collectionId: Long): Flow<List<Item>>

    @Query("UPDATE items SET folderId = :to WHERE folderId = :from")
    suspend fun refile(from: Long, to: Long?)

    @RawQuery
    suspend fun search(query: RoomRawQuery): List<Item>

    @Insert suspend fun addFacts(facts: List<Fact>)

    @Query("DELETE FROM facts WHERE itemId = :itemId")
    suspend fun clearFacts(itemId: Long)

    @Query("SELECT * FROM facts WHERE itemId = :itemId")
    suspend fun facts(itemId: Long): List<Fact>

    @Query("INSERT OR REPLACE INTO search_doc(rowid, content) VALUES (:id, :content)")
    suspend fun index(id: Long, content: String)

    @Query("DELETE FROM search_doc WHERE rowid = :id")
    suspend fun unindex(id: Long)

    @Query("DELETE FROM search_doc")
    suspend fun clearIndex()
}

@Dao
interface ReminderDao {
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
    ],
    version = 3,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
)
abstract class TuckCueDatabase : RoomDatabase() {
    abstract fun items(): ItemDao
    abstract fun reminders(): ReminderDao
    abstract fun library(): LibraryDao
}
