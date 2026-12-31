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
@Entity(tableName = "items", indices = [Index("uuid", unique = true), Index("sha256"), Index("createdAt")])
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
)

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

    @Query("SELECT * FROM items ORDER BY createdAt DESC, id DESC LIMIT 200")
    fun observeRecent(): Flow<List<Item>>

    /** Everything worth keeping, including failed captures: their notes and reminders are real. */
    @Query("SELECT id FROM items WHERE captureStatus != 'COPYING' ORDER BY id")
    suspend fun backupIds(): List<Long>

    @Query("SELECT count(*) FROM items WHERE captureStatus = 'COPYING'")
    suspend fun copying(): Int

    @Query("SELECT count(*) FROM items WHERE id > :id")
    suspend fun countAfter(id: Long): Int

    @Query("SELECT count(*) FROM items WHERE attachment = :name")
    suspend fun attachmentUses(name: String): Int

    @Query("SELECT attachment FROM items WHERE attachment IS NOT NULL")
    suspend fun attachmentNames(): List<String>

    /** Links saved without any note; used to spot the same link with new tracking parameters. */
    @Query("SELECT * FROM items WHERE kind = 'URL' AND captureStatus = 'SAVED' AND body = sourceUrl")
    suspend fun bareLinks(): List<Item>

    @Query("SELECT * FROM items ORDER BY id")
    suspend fun all(): List<Item>

    @Query("SELECT * FROM items WHERE uuid = :uuid")
    suspend fun byUuid(uuid: String): Item?

    @Query("SELECT * FROM items WHERE sha256 = :sha256 AND captureStatus = 'SAVED' AND id != :exceptId LIMIT 1")
    suspend fun bySha(sha256: String, exceptId: Long): Item?

    @Query("SELECT * FROM items WHERE kind = :kind AND body = :body AND captureStatus = 'SAVED' AND attachment IS NULL LIMIT 1")
    suspend fun sameText(kind: Kind, body: String): Item?

    @Query("SELECT * FROM items WHERE captureStatus = 'COPYING' AND createdAt < :before")
    suspend fun interrupted(before: Long): List<Item>

    @Query(
        "SELECT id FROM items WHERE captureStatus = 'SAVED' AND (analyzedRevision < revision OR analysisStatus = 'RUNNING' " +
            "OR (analysisStatus = 'QUEUED' AND aiRevision < revision))",
    )
    suspend fun needingAnalysis(): List<Long>

    @Query("DELETE FROM items WHERE id = :id")
    suspend fun delete(id: Long)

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

    @Query("SELECT * FROM reminders WHERE state = 'SCHEDULED'")
    suspend fun scheduled(): List<Reminder>

    @Query("SELECT * FROM reminders ORDER BY id")
    suspend fun all(): List<Reminder>
}

@Database(
    entities = [Item::class, Fact::class, Reminder::class, SearchDoc::class],
    version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class TuckCueDatabase : RoomDatabase() {
    abstract fun items(): ItemDao
    abstract fun reminders(): ReminderDao
}
