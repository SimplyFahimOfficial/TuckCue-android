package dev.tuckcue.app.storage

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Update
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import java.util.UUID

/** What an item is to the owner, beyond how it was captured. */
enum class EntryType(val label: String) {
    ARTICLE("Article"), DOCUMENT("Document"), MOVIE("Film"), SERIES("Series"), BOOK("Book"), STUDY("Study material"),
    RECIPE("Recipe"), PRODUCT("Product"), PLACE("Place"), EVENT("Event"), PROJECT("Project"),
    MUSIC("Music"), GUIDE("Guide"), BILL("Bill"),
    /** A kind the owner named; the name is the "category" detail. */
    CUSTOM("Your category"),
}

enum class EntryStatus { WANT, ACTIVE, DONE }

/** The structured, editable side of an item. [fields] is a JSON object of strings; the item's text is untouched. */
@Serializable
@Entity(tableName = "entries", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class Entry(
    @PrimaryKey val itemId: Long,
    val type: EntryType,
    val status: EntryStatus? = null,
    val fields: String = "{}",
    /** Where details not typed by the owner came from, such as a catalog and the date it was read. */
    val source: String = "",
    val updatedAt: Long,
)

/** BLOCKED_BY reads "from is blocked by to"; only [Repository.block] adds one, so there are no cycles. */
enum class RelationKind { RELATED, EXTRACTED_FROM, PART_OF, TASK_FOR, BLOCKED_BY }

/** A reversible link between two items. Read in both directions, so one row is also the backlink. */
@Serializable
@Entity(
    tableName = "relations",
    foreignKeys = [
        ForeignKey(Item::class, ["id"], ["fromId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Item::class, ["id"], ["toId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("fromId", "toId", "kind", unique = true), Index("toId")],
)
data class Relation(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fromId: Long,
    val toId: Long,
    val kind: RelationKind,
    val createdAt: Long,
)

/** A related item as shown on the other one. [outgoing] is true when this item is the "from" side. */
data class Related(val relationId: Long, val itemId: Long, val title: String, val kind: RelationKind, val outgoing: Boolean)

/** A task another one waits on. */
data class Blocker(val relationId: Long, val itemId: Long, val title: String, val done: Boolean)

/** A typed item as listed on its type's screen. */
data class Shelved(@Embedded val entry: Entry, val title: String, val kind: Kind, val sourceUrl: String?)

/** A plan entry with what it links to; [title] is null when it links nothing. */
data class Planned(@Embedded val entry: PlanEntry, val title: String?, val trashed: Boolean)

/** A filter the owner named. Its results are whatever the search finds when opened. */
@Serializable
@Entity(tableName = "saved_searches", indices = [Index("uuid", unique = true)])
data class SavedSearch(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val name: String,
    val query: String,
)

/** A question and answer card made from saved material, scheduled in Leitner boxes. */
@Serializable
@Entity(
    tableName = "study_cards",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId"), Index("uuid", unique = true), Index("dueDay")],
)
data class StudyCard(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    val itemId: Long,
    val front: String,
    val back: String,
    val box: Int = 0,
    val dueDay: Long,
    val reviewedAt: Long? = null,
    val createdAt: Long,
)

/** One line of a personal plan: a meal, a stop on a trip, a step of a routine. */
@Serializable
@Entity(
    tableName = "plan_entries",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId"), Index("plan"), Index("uuid", unique = true)],
)
data class PlanEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String = UUID.randomUUID().toString(),
    /** The plan's name, such as "Meals" or "Trip to Goa". */
    val plan: String,
    val itemId: Long? = null,
    val day: Long? = null,
    val position: Int = 0,
    val note: String = "",
    val done: Boolean = false,
)

/** The owner's own words for a word: searching for [word] also finds any of [others], which commas separate. */
@Serializable
@Entity(tableName = "aliases")
data class SearchAlias(@PrimaryKey val word: String, val others: String)

enum class SegmentKind { TRANSCRIPT, PAGE, FRAME, REGION, VISION }

/** A located piece of an item's content: a transcript line, a document page, a video frame, an image region. */
@Serializable
@Entity(
    tableName = "segments",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId")],
)
data class ContentSegment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    /** The added file it is from; 0 for the item's own file. */
    @ColumnInfo(defaultValue = "0") val attachmentId: Long = 0,
    val kind: SegmentKind,
    val startMs: Long? = null,
    val endMs: Long? = null,
    /** 1-based. */
    val page: Int? = null,
    /** "left,top,right,bottom" as fractions of the picture. */
    val region: String? = null,
    val text: String,
    /** Who read it: "On this phone" or a provider and model. */
    val source: String,
    /** Hard to read, uncertain or partial. */
    val uncertain: Boolean = false,
    /** The owner corrected the text, so reading again must not replace it. */
    val edited: Boolean = false,
    val createdAt: Long,
)

enum class MediaTask { TRANSCRIBE, VISION }

/** An approved request to read a recording or a picture. Never exported. */
@Entity(tableName = "media_jobs", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class MediaJob(
    @PrimaryKey val itemId: Long,
    val requestId: String,
    val task: MediaTask,
    val provider: String,
    val model: String,
    val revision: Int,
    val privacy: Privacy,
    /** The file in the attachment store, and what of it was approved: a crop, a time range or a frame. */
    val file: String,
    val selection: String,
    /** Digest of exactly the bytes approved for sending. */
    val payloadHash: String,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0,
    val note: String = "",
    val createdAt: Long,
)

/** One turn of the assistant, kept on the phone until deleted. */
@Serializable
@Entity(tableName = "chat_turns")
data class ChatTurn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val question: String,
    val answer: String,
    /** Item uuids the answer is drawn from, space separated. */
    val sources: String,
    /** "On this phone" or the provider that wrote it. */
    val origin: String,
    val createdAt: Long,
)

/** When an item was last resurfaced, and whether the owner asked not to see it again. */
@Entity(tableName = "resurfaced", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class Resurfaced(@PrimaryKey val itemId: Long, val shownAt: Long, val dismissed: Boolean = false)

/** The epoch day typed for an event or project, or when an unpaid bill is due, as SQL over `entries`; else NULL. */
const val ENTRY_DAY = "CASE WHEN json_valid(entries.fields) AND (entries.type IN ('EVENT', 'PROJECT') OR (entries.type = 'BILL' " +
    "AND coalesce(json_extract(entries.fields, '\$.paidOn'), '') = '' AND coalesce(entries.status, '') != 'DONE')) " +
    "THEN CAST(julianday(json_extract(entries.fields, '\$.date')) - 2440587.5 AS INTEGER) END"

/** What resurfacing needs to know about an item, without loading its text. */
data class ResurfaceRow(
    val id: Long,
    val title: String,
    val kind: Kind,
    val createdAt: Long,
    val lastOpenedAt: Long?,
    val dueDay: Long?,
    val completedAt: Long?,
    val userTags: String,
    val linkState: LinkState?,
    val status: EntryStatus?,
)

data class ItemDay(val itemId: Long, val day: Long)

data class TypeCount(val type: EntryType, val total: Int)

@Dao
interface KnowledgeDao {
    @Query("SELECT * FROM entries WHERE itemId = :itemId")
    suspend fun entry(itemId: Long): Entry?

    @Query("SELECT * FROM entries WHERE itemId = :itemId")
    fun observeEntry(itemId: Long): Flow<Entry?>

    @Upsert suspend fun put(entry: Entry)

    @Query("DELETE FROM entries WHERE itemId = :itemId")
    suspend fun dropEntry(itemId: Long)

    @Query(
        "SELECT entries.* FROM entries JOIN items ON items.id = entries.itemId WHERE type IN (:types) AND deletedAt IS NULL " +
            "AND archivedAt IS NULL ORDER BY entries.updatedAt DESC",
    )
    fun observeEntries(types: List<EntryType>): Flow<List<Entry>>

    /** How many [observeEntries] would give of each type, without loading them. */
    @Query(
        "SELECT type, count(*) AS total FROM entries JOIN items ON items.id = entries.itemId WHERE deletedAt IS NULL " +
            "AND archivedAt IS NULL GROUP BY type",
    )
    fun observeTypeCounts(): Flow<List<TypeCount>>

    @Query(
        "SELECT entries.*, items.title, items.kind, items.sourceUrl FROM entries JOIN items ON items.id = entries.itemId " +
            "WHERE type = :type AND deletedAt IS NULL AND archivedAt IS NULL ORDER BY items.title COLLATE NOCASE",
    )
    fun observeShelf(type: EntryType): Flow<List<Shelved>>

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(relation: Relation): Long

    @Query("DELETE FROM relations WHERE id = :id")
    suspend fun dropRelation(id: Long)

    @Query(
        "SELECT relations.id AS relationId, items.id AS itemId, items.title, relations.kind, relations.fromId = :itemId AS outgoing " +
            "FROM relations JOIN items ON items.id = CASE WHEN relations.fromId = :itemId THEN relations.toId ELSE relations.fromId END " +
            "WHERE (relations.fromId = :itemId OR relations.toId = :itemId) AND items.deletedAt IS NULL ORDER BY relations.id",
    )
    fun observeRelated(itemId: Long): Flow<List<Related>>

    @Query("SELECT * FROM relations WHERE fromId = :itemId OR toId = :itemId")
    suspend fun relationsOf(itemId: Long): List<Relation>

    @Query("SELECT * FROM relations ORDER BY id")
    suspend fun relations(): List<Relation>

    @Query(
        "SELECT relations.id AS relationId, items.id AS itemId, items.title, items.completedAt IS NOT NULL AS done " +
            "FROM relations JOIN items ON items.id = relations.toId " +
            "WHERE relations.fromId = :itemId AND relations.kind = 'BLOCKED_BY' AND items.deletedAt IS NULL ORDER BY relations.id",
    )
    fun observeBlockers(itemId: Long): Flow<List<Blocker>>

    @Query("SELECT * FROM relations WHERE kind = 'BLOCKED_BY'")
    suspend fun dependencies(): List<Relation>

    /** What waited on [from] waits on [to] instead. */
    @Query("UPDATE OR IGNORE relations SET toId = :to WHERE toId = :from AND kind = 'BLOCKED_BY'")
    suspend fun moveWaiting(from: Long, to: Long)

    @Insert suspend fun insert(search: SavedSearch): Long

    @Query("SELECT * FROM aliases ORDER BY word")
    suspend fun aliases(): List<SearchAlias>

    @Query("SELECT * FROM aliases ORDER BY word")
    fun observeAliases(): Flow<List<SearchAlias>>

    @Upsert suspend fun put(alias: SearchAlias)

    @Query("DELETE FROM aliases WHERE word = :word")
    suspend fun dropAlias(word: String)

    @Update suspend fun update(search: SavedSearch)

    @Query("DELETE FROM saved_searches WHERE id = :id")
    suspend fun dropSearch(id: Long)

    @Query("SELECT * FROM saved_searches ORDER BY name COLLATE NOCASE")
    suspend fun savedSearches(): List<SavedSearch>

    @Query("SELECT * FROM saved_searches ORDER BY name COLLATE NOCASE")
    fun observeSearches(): Flow<List<SavedSearch>>

    @Insert suspend fun insert(card: StudyCard): Long

    @Update suspend fun update(card: StudyCard)

    @Query("DELETE FROM study_cards WHERE id = :id")
    suspend fun dropCard(id: Long)

    @Query("SELECT uuid FROM study_cards")
    suspend fun cardUuids(): List<String>

    @Query("SELECT * FROM study_cards WHERE itemId = :itemId ORDER BY id")
    suspend fun cards(itemId: Long): List<StudyCard>

    @Query("SELECT * FROM study_cards WHERE itemId = :itemId ORDER BY id")
    fun observeCards(itemId: Long): Flow<List<StudyCard>>

    @Query(
        "SELECT study_cards.* FROM study_cards JOIN items ON items.id = study_cards.itemId WHERE deletedAt IS NULL " +
            "AND study_cards.dueDay <= :today ORDER BY study_cards.dueDay, box, study_cards.id LIMIT :limit",
    )
    fun observeDueCards(today: Long, limit: Int): Flow<List<StudyCard>>

    @Insert suspend fun insert(entry: PlanEntry): Long

    @Update suspend fun update(entry: PlanEntry)

    @Query("SELECT * FROM plan_entries WHERE itemId = :itemId")
    suspend fun planEntries(itemId: Long): List<PlanEntry>

    @Query("SELECT itemId FROM plan_entries WHERE id = :id")
    suspend fun plannedItem(id: Long): Long?

    @Query("DELETE FROM plan_entries WHERE id = :id")
    suspend fun dropPlanEntry(id: Long)

    @Query("SELECT * FROM plan_entries ORDER BY plan COLLATE NOCASE, day IS NULL, day, position, id")
    suspend fun planEntries(): List<PlanEntry>

    @Query("SELECT * FROM plan_entries ORDER BY plan COLLATE NOCASE, day IS NULL, day, position, id")
    fun observePlanEntries(): Flow<List<PlanEntry>>

    @Query(
        "SELECT plan_entries.*, items.title, items.deletedAt IS NOT NULL AS trashed FROM plan_entries " +
            "LEFT JOIN items ON items.id = plan_entries.itemId ORDER BY plan COLLATE NOCASE, day IS NULL, day, position, plan_entries.id",
    )
    fun observePlanned(): Flow<List<Planned>>

    @Query("UPDATE plan_entries SET itemId = :to WHERE itemId = :from")
    suspend fun movePlanEntries(from: Long, to: Long)

    @Query("UPDATE study_cards SET itemId = :to WHERE itemId = :from")
    suspend fun moveCards(from: Long, to: Long)

    @Insert suspend fun insert(segment: ContentSegment): Long

    @Insert suspend fun insertSegments(segments: List<ContentSegment>)

    @Update suspend fun update(segment: ContentSegment)

    @Query("DELETE FROM segments WHERE id = :id")
    suspend fun dropSegment(id: Long)

    @Query("SELECT * FROM segments WHERE id = :id")
    suspend fun segment(id: Long): ContentSegment?

    @Query("SELECT * FROM segments WHERE itemId = :itemId ORDER BY kind, attachmentId, page, startMs, id")
    suspend fun segments(itemId: Long): List<ContentSegment>

    @Query("SELECT * FROM segments WHERE itemId = :itemId ORDER BY kind, attachmentId, page, startMs, id")
    fun observeSegments(itemId: Long): Flow<List<ContentSegment>>

    /** Reading again replaces what was read before, never what the owner corrected. */
    @Query("DELETE FROM segments WHERE itemId = :itemId AND attachmentId = :attachmentId AND kind = :kind AND NOT edited")
    suspend fun clearSegments(itemId: Long, attachmentId: Long, kind: SegmentKind)

    @Query("DELETE FROM segments WHERE itemId = :itemId AND attachmentId = :attachmentId")
    suspend fun dropSegmentsOfFile(itemId: Long, attachmentId: Long)

    @Query("UPDATE segments SET itemId = :to, attachmentId = :attachmentId WHERE id = :id")
    suspend fun moveSegment(id: Long, to: Long, attachmentId: Long)

    @Query("SELECT * FROM media_jobs WHERE itemId = :itemId")
    suspend fun mediaJob(itemId: Long): MediaJob?

    @Query("SELECT * FROM media_jobs WHERE itemId = :itemId")
    fun observeMediaJob(itemId: Long): Flow<MediaJob?>

    @Upsert suspend fun put(job: MediaJob)

    @Query("SELECT * FROM media_jobs ORDER BY createdAt, itemId")
    suspend fun mediaJobs(): List<MediaJob>

    @Query("SELECT * FROM media_jobs ORDER BY createdAt, itemId")
    fun observeMediaJobs(): Flow<List<MediaJob>>

    @Query("DELETE FROM media_jobs WHERE itemId = :itemId")
    suspend fun dropMediaJob(itemId: Long)

    @Query("DELETE FROM media_jobs WHERE itemId = :itemId AND requestId = :requestId")
    suspend fun dropMediaJob(itemId: Long, requestId: String): Int

    @Query("DELETE FROM media_jobs")
    suspend fun clearMediaJobs()

    @Insert suspend fun insert(turn: ChatTurn): Long

    @Query("SELECT * FROM chat_turns ORDER BY id DESC LIMIT :limit")
    fun observeTurns(limit: Int): Flow<List<ChatTurn>>

    @Query("SELECT * FROM chat_turns ORDER BY id")
    suspend fun turns(): List<ChatTurn>

    @Query("UPDATE chat_turns SET sources = :sources WHERE id = :id")
    suspend fun setSources(id: Long, sources: String)

    @Query("DELETE FROM chat_turns")
    suspend fun clearTurns()

    @Query("DELETE FROM chat_turns WHERE id = :id")
    suspend fun dropTurn(id: Long)

    @Query("DELETE FROM chat_turns WHERE instr(sources, :uuid) > 0")
    suspend fun dropTurnsCiting(uuid: String)

    /** Long untouched items, oldest first, for resurfacing. Small columns only. */
    @Query(
        "SELECT items.id, title, kind, createdAt, lastOpenedAt, dueDay, completedAt, userTags, linkState, entries.status AS status " +
            "FROM items LEFT JOIN entries ON entries.itemId = items.id WHERE deletedAt IS NULL AND archivedAt IS NULL " +
            "AND captureStatus = 'SAVED' AND kind != 'TASK' AND COALESCE(lastOpenedAt, createdAt) < :before " +
            "ORDER BY COALESCE(lastOpenedAt, createdAt) LIMIT 300",
    )
    suspend fun forgotten(before: Long): List<ResurfaceRow>

    /** Items that may matter now: dated within [from] to [to], started, a page never opened, or saved since [since]. */
    @Query(
        "SELECT items.id, title, kind, createdAt, lastOpenedAt, dueDay, completedAt, userTags, linkState, entries.status AS status " +
            "FROM items LEFT JOIN entries ON entries.itemId = items.id WHERE deletedAt IS NULL AND archivedAt IS NULL " +
            "AND captureStatus = 'SAVED' AND completedAt IS NULL AND (items.startDay IS NULL OR items.startDay <= :from) " +
            "AND (dueDay BETWEEN :from AND :to OR entries.status = 'ACTIVE' " +
            "OR (lastOpenedAt IS NULL AND linkState IN ('ARTICLE', 'PARTIAL')) OR createdAt >= :since " +
            "OR items.id IN (SELECT itemId FROM facts WHERE type IN ('DATE', 'ACTION') AND state != 'DISMISSED' " +
            "AND value BETWEEN :from AND :to) OR items.id IN (SELECT itemId FROM entries WHERE " + ENTRY_DAY +
            " BETWEEN :from AND :to)) ORDER BY createdAt DESC LIMIT 500",
    )
    suspend fun current(from: Long, to: Long, since: Long): List<ResurfaceRow>

    /** The first dated detail of each item inside the window. */
    @Query(
        "SELECT itemId, MIN(day) AS day FROM (SELECT itemId, value AS day FROM facts WHERE type IN ('DATE', 'ACTION') " +
            "AND state != 'DISMISSED' UNION ALL SELECT itemId, " + ENTRY_DAY + " AS day FROM entries) " +
            "WHERE day BETWEEN :from AND :to GROUP BY itemId",
    )
    suspend fun datedBetween(from: Long, to: Long): List<ItemDay>

    @Upsert suspend fun put(resurfaced: Resurfaced)

    @Query("SELECT * FROM resurfaced")
    suspend fun resurfaced(): List<Resurfaced>
}

/** Reading and writing [Entry.fields] without each caller handling JSON. */
object EntryFields {
    fun read(json: String): Map<String, String> = runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject)
            .mapValues { (it.value as kotlinx.serialization.json.JsonPrimitive).content }
    }.getOrDefault(emptyMap())

    fun write(fields: Map<String, String>): String = kotlinx.serialization.json.JsonObject(
        fields.filterValues { it.isNotBlank() }.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value.trim().take(2_000)) },
    ).toString()

    fun values(json: String): List<String> = read(json).values.toList()
}
