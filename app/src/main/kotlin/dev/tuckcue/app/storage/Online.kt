package dev.tuckcue.app.storage

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Update
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** How much of a saved link's page TuckCue actually has. Null on an item means none was asked for. */
enum class LinkState {
    LINK_ONLY, AWAITING, METADATA, ARTICLE, PARTIAL, AUTH_REQUIRED, UNSUPPORTED, FAILED, OFFLINE_PENDING
}

/** Public content retrieved for a link. Removing it never touches the item itself. */
@Serializable
@Entity(tableName = "sources", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class Source(
    @PrimaryKey val itemId: Long,
    val state: LinkState,
    val note: String = "",
    /** The link as saved. */
    val url: String,
    val finalUrl: String = "",
    val canonicalUrl: String = "",
    val title: String = "",
    val description: String = "",
    val siteName: String = "",
    val author: String = "",
    val published: String = "",
    val readingMinutes: Int = 0,
    /** One block per line; see sources/WebExtractor. */
    val article: String = "",
    /** A JSON recipe, or empty. */
    val recipe: String = "",
    val video: Boolean = false,
    /** Preview picture in the encrypted attachment store. */
    @kotlinx.serialization.Transient val imageFile: String? = null,
    val fetchedAt: Long? = null,
    /** Waiting in the retrieval queue. A refresh keeps the old content while it waits. */
    @kotlinx.serialization.Transient val pending: Boolean = false,
    /** The owner asked for this one, which allows a signed or private-looking link. */
    @kotlinx.serialization.Transient val manual: Boolean = false,
    /** Set by a new capture: its first retrieval may be analysed automatically. */
    @kotlinx.serialization.Transient val auto: Boolean = false,
    @kotlinx.serialization.Transient val attempts: Int = 0,
    @kotlinx.serialization.Transient val nextAttemptAt: Long = 0,
    @kotlinx.serialization.Transient val batchId: Long? = null,
    /** Changes every time it is queued, so a fetch started for an earlier request cannot write into a later one. */
    @kotlinx.serialization.Transient @ColumnInfo(defaultValue = "") val requestId: String = "",
) {
    val hasContent get() = fetchedAt != null
}

/** An approved request that has not been answered. Never exported. */
@Entity(tableName = "ai_jobs", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class AiJob(
    @PrimaryKey val itemId: Long,
    /** Random and unique to this approval. Every later change to the job must name it. */
    @ColumnInfo(defaultValue = "") val requestId: String,
    val provider: String,
    val model: String,
    /** The item revision and effective privacy when this was approved. Any change cancels it. */
    val revision: Int,
    val privacy: Privacy,
    val auto: Boolean,
    /** A reviewed redacted excerpt of a private item, without its identifiers. */
    val excerpt: Boolean,
    /** The exact text the owner approved. Empty for automatic jobs, which rebuild it from the page. */
    val payload: String,
    val payloadHash: String,
    val truncated: Boolean,
    val attempts: Int = 0,
    val nextAttemptAt: Long = 0,
    val note: String = "",
    val createdAt: Long,
)

/** A validated reply, kept with what it was made from. */
@Serializable
@Entity(tableName = "ai_results", foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)])
data class AiResult(
    @PrimaryKey val itemId: Long,
    val revision: Int,
    val provider: String,
    val model: String,
    val schema: Int,
    val payloadHash: String,
    val auto: Boolean,
    val excerpt: Boolean,
    /** Only the start of the content was sent. */
    val truncated: Boolean,
    /** Facts left out because their words were not in what was sent. */
    val dropped: Int,
    val json: String,
    val createdAt: Long,
)

/** An earlier reply for an item, kept when a newer one replaced it until the owner deletes it. */
@Serializable
@Entity(
    tableName = "ai_history",
    foreignKeys = [ForeignKey(Item::class, ["id"], ["itemId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("itemId")],
)
data class PastResult(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val itemId: Long,
    val provider: String,
    val model: String,
    /** Made from the public page alone, so a change to the owner's words does not remove it. */
    val auto: Boolean,
    val createdAt: Long,
    val json: String,
)

/** What TuckCue itself sent. The provider's own counters are not visible to it. */
@Entity(tableName = "usage", primaryKeys = ["day", "provider"])
data class Usage(
    val day: Long,
    val provider: String,
    val requests: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** Seconds of audio sent for transcription. */
    @ColumnInfo(defaultValue = "0") val audioSeconds: Long = 0,
)

enum class BatchState { RUNNING, PAUSED, CANCELLED, DONE }

enum class EntryState { PENDING, SAVED, DUPLICATE, SKIPPED, FAILED }

@Entity(tableName = "import_batches")
data class ImportBatch(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val state: BatchState,
    val createdAt: Long,
)

@Entity(
    tableName = "import_entries",
    foreignKeys = [ForeignKey(ImportBatch::class, ["id"], ["batchId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("batchId")],
)
data class ImportEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val batchId: Long,
    val url: String,
    val title: String,
    /** Folder names from the bookmark file, one per line, outermost first. */
    val folder: String,
    val tags: String,
    val state: EntryState = EntryState.PENDING,
    val note: String = "",
    val itemId: Long? = null,
)

data class BatchProgress(
    val id: Long,
    val name: String,
    val state: BatchState,
    val total: Int,
    val pending: Int,
    val saved: Int,
    val duplicates: Int,
    val failed: Int,
    /** Entries that are shared files, not links. Only their rows can be opened; there is no address to retry. */
    val files: Int,
    /** Saved links still waiting for their page. */
    val retrieving: Int,
    /** Saved links whose page could not be had. */
    val unretrieved: Int,
)

data class Failure(val url: String, val reason: String)

data class PendingRequest(val itemId: Long, val requestId: String, val title: String, val provider: String, val auto: Boolean, val note: String)

@Dao
interface OnlineDao {
    @Query("SELECT * FROM sources WHERE itemId = :itemId")
    suspend fun source(itemId: Long): Source?

    @Query("SELECT * FROM sources WHERE itemId = :itemId")
    fun observeSource(itemId: Long): Flow<Source?>

    @Upsert suspend fun put(source: Source)

    @Query("DELETE FROM sources WHERE itemId = :itemId")
    suspend fun dropSource(itemId: Long)

    /** Queued retrievals that may run now; a paused import waits. */
    @Query(
        "SELECT sources.* FROM sources LEFT JOIN import_batches ON import_batches.id = sources.batchId " +
            "WHERE pending AND nextAttemptAt <= :now AND (import_batches.state IS NULL OR import_batches.state NOT IN ('PAUSED', 'CANCELLED')) " +
            "ORDER BY nextAttemptAt, itemId LIMIT :limit",
    )
    suspend fun dueSources(now: Long, limit: Int): List<Source>

    @Query(
        "SELECT min(nextAttemptAt) FROM sources LEFT JOIN import_batches ON import_batches.id = sources.batchId " +
            "WHERE pending AND (import_batches.state IS NULL OR import_batches.state NOT IN ('PAUSED', 'CANCELLED'))",
    )
    suspend fun nextRetrieval(): Long?

    @Query("SELECT * FROM sources WHERE pending")
    suspend fun pendingSources(): List<Source>

    /** Pages of the links this import saved, including ones the owner later asked to refresh. */
    @Query(
        "SELECT * FROM sources WHERE batchId = :batchId OR itemId IN " +
            "(SELECT itemId FROM import_entries WHERE batchId = :batchId AND state = 'SAVED')",
    )
    suspend fun sourcesOfBatch(batchId: Long): List<Source>

    /** A permanently deleted item leaves no copy of its link in an import record. */
    @Query("DELETE FROM import_entries WHERE itemId = :itemId")
    suspend fun dropEntries(itemId: Long)

    @Query("UPDATE import_entries SET itemId = :to WHERE itemId = :from")
    suspend fun moveEntries(from: Long, to: Long)

    @Query("SELECT * FROM ai_jobs WHERE itemId = :itemId")
    suspend fun job(itemId: Long): AiJob?

    @Query("SELECT * FROM ai_jobs WHERE itemId = :itemId")
    fun observeJob(itemId: Long): Flow<AiJob?>

    @Upsert suspend fun put(job: AiJob)

    @Query("DELETE FROM ai_jobs WHERE itemId = :itemId")
    suspend fun dropJob(itemId: Long)

    /** Removes the job only if it is still [requestId]. Returns how many rows went. */
    @Query("DELETE FROM ai_jobs WHERE itemId = :itemId AND requestId = :requestId")
    suspend fun dropJob(itemId: Long, requestId: String): Int

    @Query("DELETE FROM ai_jobs")
    suspend fun clearJobs()

    @Query("SELECT * FROM ai_jobs ORDER BY createdAt, itemId")
    suspend fun jobs(): List<AiJob>

    @Query(
        "SELECT ai_jobs.itemId, requestId, items.title, provider, auto, note FROM ai_jobs JOIN items ON items.id = ai_jobs.itemId " +
            "ORDER BY ai_jobs.createdAt",
    )
    fun observePending(): Flow<List<PendingRequest>>

    @Query("SELECT * FROM ai_results WHERE itemId = :itemId")
    suspend fun result(itemId: Long): AiResult?

    @Query("SELECT * FROM ai_results WHERE itemId = :itemId")
    fun observeResult(itemId: Long): Flow<AiResult?>

    @Upsert suspend fun put(result: AiResult)

    @Query("DELETE FROM ai_results WHERE itemId = :itemId")
    suspend fun dropResult(itemId: Long)

    @Insert suspend fun insert(past: PastResult)

    @Query("SELECT * FROM ai_history WHERE itemId = :itemId ORDER BY createdAt DESC, id DESC")
    suspend fun history(itemId: Long): List<PastResult>

    @Query("SELECT * FROM ai_history WHERE itemId = :itemId ORDER BY createdAt DESC, id DESC")
    fun observeHistory(itemId: Long): Flow<List<PastResult>>

    @Query("DELETE FROM ai_history WHERE id = :id")
    suspend fun dropPast(id: Long)

    /** Those that may quote the owner's own words or files. */
    @Query("DELETE FROM ai_history WHERE itemId = :itemId AND auto = 0")
    suspend fun dropOwnHistory(itemId: Long)

    @Query("UPDATE ai_history SET itemId = :to WHERE itemId = :from")
    suspend fun moveHistory(from: Long, to: Long)

    @Query("SELECT * FROM usage WHERE day = :day AND provider = :provider")
    suspend fun usage(day: Long, provider: String): Usage?

    @Query("SELECT * FROM usage WHERE day = :day AND provider = :provider")
    fun observeUsage(day: Long, provider: String): Flow<Usage?>

    @Upsert suspend fun put(usage: Usage)

    @Insert suspend fun insert(batch: ImportBatch): Long

    @Insert suspend fun insert(entries: List<ImportEntry>)

    @Update suspend fun update(entry: ImportEntry)

    @Query("SELECT * FROM import_batches WHERE id = :id")
    suspend fun batch(id: Long): ImportBatch?

    @Query("UPDATE import_batches SET state = :state WHERE id = :id")
    suspend fun setBatchState(id: Long, state: BatchState)

    @Query("DELETE FROM import_batches WHERE id = :id")
    suspend fun deleteBatch(id: Long)

    @Query(
        "SELECT import_entries.* FROM import_entries JOIN import_batches ON import_batches.id = batchId " +
            "WHERE import_batches.state = 'RUNNING' AND import_entries.state = 'PENDING' ORDER BY import_entries.id LIMIT :limit",
    )
    suspend fun pendingEntries(limit: Int): List<ImportEntry>

    @Query("SELECT * FROM import_entries WHERE batchId = :batchId ORDER BY id")
    suspend fun entries(batchId: Long): List<ImportEntry>

    @Query("UPDATE import_entries SET state = 'SKIPPED', note = 'Cancelled.' WHERE batchId = :batchId AND state = 'PENDING'")
    suspend fun skipPending(batchId: Long)

    @Query("UPDATE import_entries SET state = 'PENDING', note = '' WHERE batchId = :batchId AND state = 'FAILED' AND url != ''")
    suspend fun retryFailed(batchId: Long)

    /** Marks running imports with nothing left to save as done. */
    @Query(
        "UPDATE import_batches SET state = 'DONE' WHERE state = 'RUNNING' AND " +
            "id NOT IN (SELECT batchId FROM import_entries WHERE state = 'PENDING')",
    )
    suspend fun finishBatches()

    @Query(
        "SELECT b.id, b.name, b.state, count(e.id) AS total, " +
            "coalesce(sum(e.state = 'PENDING'), 0) AS pending, coalesce(sum(e.state = 'SAVED'), 0) AS saved, " +
            "coalesce(sum(e.state = 'DUPLICATE'), 0) AS duplicates, coalesce(sum(e.state = 'FAILED'), 0) AS failed, " +
            "coalesce(sum(e.url = ''), 0) AS files, coalesce(sum(s.pending), 0) AS retrieving, " +
            "coalesce(sum(NOT s.pending AND s.state IN ('FAILED', 'AUTH_REQUIRED', 'UNSUPPORTED')), 0) AS unretrieved " +
            // A duplicate points at an item this import did not fetch, so only its own saves are counted.
            "FROM import_batches b LEFT JOIN import_entries e ON e.batchId = b.id " +
            "LEFT JOIN sources s ON s.itemId = e.itemId AND e.state = 'SAVED' " +
            "GROUP BY b.id ORDER BY b.createdAt DESC, b.id DESC",
    )
    fun observeBatches(): Flow<List<BatchProgress>>

    @Query(
        "SELECT e.url, CASE WHEN e.state = 'FAILED' THEN e.note ELSE s.note END AS reason FROM import_entries e " +
            "LEFT JOIN sources s ON s.itemId = e.itemId AND e.state = 'SAVED' WHERE e.batchId = :batchId AND " +
            "(e.state = 'FAILED' OR (NOT s.pending AND s.state IN ('FAILED', 'AUTH_REQUIRED', 'UNSUPPORTED'))) ORDER BY e.id LIMIT 200",
    )
    suspend fun failures(batchId: Long): List<Failure>
}

/** The words of a stored recipe, without its JSON. */
object SourceText {
    /** [named] false leaves out the recipe's name, which is usually the page's title. */
    fun recipe(json: String, named: Boolean = true): List<String> {
        if (json.isEmpty()) return emptyList()
        val recipe = runCatching { kotlinx.serialization.json.Json.decodeFromString(dev.tuckcue.app.sources.Recipe.serializer(), json) }
            .getOrNull() ?: return emptyList()
        return listOfNotNull(recipe.name.takeIf { named }) + recipe.ingredients + recipe.steps
    }
}
