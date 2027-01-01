package dev.tuckcue.app.sources

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.capture.SharedText
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.BatchState
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.ImportBatch
import dev.tuckcue.app.storage.ImportEntry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Tags
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URI

/**
 * Saves a chosen list of links. Every link and its progress are recorded together, so an interrupted
 * import carries on where it stopped without saving anything twice.
 */
class BatchImport(
    private val repository: Repository,
    private val retriever: Retriever,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val online = repository.online

    private suspend fun saved(): MutableMap<String, Long> =
        repository.items.links().associateTo(HashMap()) { SharedText.comparisonUrl(it.sourceUrl) to it.id }

    /** Parses [text] and marks what is already here, without saving anything. */
    suspend fun preview(text: String): Parsed = mark(BookmarkParser.parse(text))

    /** [parsed] with what is already saved, or listed twice, marked. Saves nothing. */
    suspend fun mark(parsed: Parsed): Parsed {
        val seen = saved().keys.toHashSet()
        return parsed.copy(candidates = parsed.candidates.map { it.copy(duplicate = !seen.add(SharedText.comparisonUrl(it.url))) })
    }

    suspend fun start(name: String, chosen: List<ImportCandidate>): Long = repository.db.withWriteTransaction {
        val batch = online.insert(ImportBatch(name = name.take(120), state = BatchState.RUNNING, createdAt = now()))
        online.insert(
            chosen.map {
                ImportEntry(
                    batchId = batch, url = it.url, title = it.title, folder = it.folder.joinToString("\n"),
                    tags = it.tags.joinToString(","),
                )
            },
        )
        batch
    }

    /** Saves everything waiting in running imports. */
    suspend fun save() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val more = repository.db.withWriteTransaction {
                val entries = online.pendingEntries(CHUNK)
                if (entries.isEmpty()) {
                    online.finishBatches()
                    return@withWriteTransaction false
                }
                val existing = saved()
                entries.forEach { saveOne(it, existing) }
                true
            }
            if (!more) return
        }
    }

    private suspend fun saveOne(entry: ImportEntry, existing: MutableMap<String, Long>) {
        val key = SharedText.comparisonUrl(entry.url)
        val twin = existing[key]
        if (twin != null) {
            online.update(entry.copy(state = EntryState.DUPLICATE, note = "Already saved.", itemId = twin))
            return
        }
        val title = entry.title.ifBlank { runCatching { URI(entry.url).host }.getOrNull() ?: entry.url.take(80) }
        val item = repository.insert(
            Item(
                kind = Kind.URL, title = title, titleEdited = entry.title.isNotBlank(), body = entry.url, sourceUrl = entry.url,
                folderId = folder(entry.folder.split('\n').filter { it.isNotBlank() }),
                userTags = Tags.store(entry.tags.split(',')),
                // There is nothing to read on the phone, so no analysis job is needed for thousands of links.
                analysisStatus = AnalysisStatus.LOCAL_COMPLETE, analyzedRevision = 1, extractorVersion = 1,
                createdAt = now(),
            ),
        )
        existing[key] = item.id
        online.update(entry.copy(state = EntryState.SAVED, itemId = item.id))
        retriever.captured(item.id, entry.batchId)
    }

    /** The folder at [path], making the ones that do not exist. */
    private suspend fun folder(path: List<String>): Long? {
        var parent: Long? = null
        for (name in path) {
            parent = repository.library.folders().find { it.parentId == parent && it.name.equals(name, ignoreCase = true) }?.id
                ?: repository.library.insert(Folder(name = name.take(80), parentId = parent))
        }
        return parent
    }

    /** Saving stops, and links already saved but not yet fetched wait too. */
    suspend fun pause(batch: Long) {
        val state = online.batch(batch)?.state
        if (state == BatchState.RUNNING || state == BatchState.DONE) online.setBatchState(batch, BatchState.PAUSED)
    }

    suspend fun resume(batch: Long) {
        if (online.batch(batch)?.state == BatchState.PAUSED) online.setBatchState(batch, BatchState.RUNNING)
    }

    /** Stops what has not happened yet. Links already saved stay. */
    suspend fun cancel(batch: Long) = repository.db.withWriteTransaction {
        online.skipPending(batch)
        // A refresh the owner asked for separately is not part of the import's queue.
        online.sourcesOfBatch(batch).filter { it.pending && it.batchId == batch }
            .forEach { retriever.drop(it, "Import cancelled before it was fetched.") }
        online.setBatchState(batch, BatchState.CANCELLED)
    }

    /** Queues the failed entries and unreadable pages again. */
    suspend fun retry(batch: Long) = repository.db.withWriteTransaction {
        online.retryFailed(batch)
        online.sourcesOfBatch(batch)
            .filter { !it.pending && !it.hasContent && it.state in RETRYABLE }
            .forEach {
                repository.putSource(
                    it.copy(
                        state = LinkState.AWAITING, note = "", pending = true, attempts = 0, nextAttemptAt = 0,
                        batchId = batch, requestId = Retriever.newRequest(),
                        // Permission the owner gave for one link does not carry into a bulk retry.
                        manual = false,
                    ),
                )
            }
        online.setBatchState(batch, BatchState.RUNNING)
    }

    /** Forgets the record of an import; the links stay saved. */
    suspend fun remove(batch: Long) = repository.db.withWriteTransaction {
        cancel(batch)
        online.deleteBatch(batch)
    }

    private companion object {
        const val CHUNK = 50
        val RETRYABLE = setOf(LinkState.FAILED, LinkState.AUTH_REQUIRED, LinkState.UNSUPPORTED)
    }
}
