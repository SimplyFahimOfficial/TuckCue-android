package dev.tuckcue.app.capture

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.text.format.Formatter
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.BatchState
import dev.tuckcue.app.storage.EntryState
import dev.tuckcue.app.storage.ImportBatch
import dev.tuckcue.app.storage.ImportEntry
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.FileTooLargeException
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.defaultPrivacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.StoredFile
import dev.tuckcue.app.storage.isOutOfSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class Saved(val item: Item, val duplicate: Boolean = false)

/** An incoming URI whose stream was opened while the permission grant was certainly alive. */
class OpenedSource(
    val name: String,
    val mime: String?,
    /** What the app reported in its metadata, which can be wrong. */
    val declaredSize: Long?,
    val stream: InputStream?,
    val error: String?,
    /** A length the descriptor itself guarantees; the stream is incomplete if it ends sooner. */
    val exactSize: Long? = null,
)

/** Saves originals durably first, then queues analysis. */
class Importer(
    private val context: Context,
    private val repository: Repository,
    private val analyze: (Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    /** A copy gives up after this long without a single byte. */
    private val stallMillis: Long = 120_000,
    /** Whether a new bare link starts as public; the owner chooses this in Intelligence settings. */
    private val publicLink: (String) -> Boolean = { false },
    /** A new link was saved; queues its page if the mode allows. */
    private val linkSaved: suspend (Long) -> Unit = {},
) {
    /** Rows being opened or copied right now, so one can be abandoned without ending its batch. */
    private val running = ConcurrentHashMap<Long, Job>()

    /** Abandons the file of [rowId], if it is the one being opened or copied. */
    fun stop(rowId: Long) {
        running[rowId]?.cancel()
    }

    suspend fun saveText(text: String, subject: String? = null, kind: Kind? = null): Saved = withContext(Dispatchers.IO) {
        val url = SharedText.urls(text).firstOrNull()
        val actualKind = kind ?: if (url != null) Kind.URL else Kind.TEXT
        val body = text.trim()
        // Only shares are deduplicated: something typed twice was meant twice.
        if (kind == null) duplicateText(actualKind, body, url)?.let { return@withContext Saved(it, duplicate = true) }
        val item = repository.insert(
            Item(
                kind = actualKind,
                title = SharedText.title(body, subject),
                body = body,
                sourceUrl = url,
                privacy = if (actualKind == Kind.URL && body == url && publicLink(url)) Privacy.PUBLIC else defaultPrivacy(actualKind),
                createdAt = now(),
            ),
        )
        analyze(item.id)
        // The link is saved either way; only its page depends on this.
        if (actualKind == Kind.URL && url != null) runCatching { linkSaved(item.id) }
        Saved(item)
    }

    private suspend fun duplicateText(kind: Kind, body: String, url: String?): Item? {
        repository.items.sameText(kind, body)?.let { return it }
        // A bare link shared again with different tracking parameters is the same bookmark.
        if (kind != Kind.URL || url == null || body != url) return null
        val wanted = SharedText.comparisonUrl(url)
        return repository.items.bareLinks().find { SharedText.comparisonUrl(it.body) == wanted }
    }

    /** Call while the sharing activity is alive; an open descriptor outlives the URI grant. */
    suspend fun open(uris: List<Uri>, fallbackMime: String? = null): List<OpenedSource> = withContext(Dispatchers.IO) {
        uris.map { openOne(it, fallbackMime) }
    }

    /**
     * Provider calls block, and one that never returns cannot be interrupted. Cancelling ends the wait
     * and tells the provider through its CancellationSignal; a stream that arrives late is closed.
     */
    private suspend fun openOne(uri: Uri, fallbackMime: String?): OpenedSource = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        val call = Runnable {
            if (continuation.isActive) {
                continuation.resume(openBlocking(uri, fallbackMime, signal)) { _, late, _ -> runCatching { late.stream?.close() } }
            }
        }
        try {
            providerCalls.execute(call)
        } catch (_: RejectedExecutionException) {
            continuation.resume(OpenedSource(UNNAMED, fallbackMime, null, null, TOO_MANY_HUNG)) { _, _, _ -> }
        }
    }

    private fun openBlocking(uri: Uri, fallbackMime: String?, signal: CancellationSignal): OpenedSource {
        var name = UNNAMED
        var size: Long? = null
        var mime: String? = fallbackMime
        return try {
            val resolver = context.contentResolver
            mime = resolver.getType(uri) ?: fallbackMime
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameColumn >= 0) cursor.getString(nameColumn)?.let { name = it.take(200) }
                        if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                    }
                }
            signal.throwIfCanceled()
            val descriptor = resolver.openAssetFileDescriptor(uri, "r", signal) ?: throw FileNotFoundException()
            val exact = descriptor.length.takeIf { it >= 0 }
            OpenedSource(name, mime, size, descriptor.createInputStream(), null, exact)
        } catch (e: Exception) {
            OpenedSource(name, mime, size, null, reason(e))
        }
    }

    /**
     * Imports shared or picked URIs. Every file gets a row before any provider is asked for anything,
     * so a kill during a slow open still leaves a visible "share it again" row for each one.
     * [onOpened] runs once all streams are open and the URI grant is no longer needed.
     */
    suspend fun importUris(
        uris: List<Uri>,
        fallbackMime: String? = null,
        caption: String? = null,
        onOpened: () -> Unit = {},
        onSaved: (Saved) -> Unit = {},
    ): List<Saved> = withContext(Dispatchers.IO) {
        // Every file is recorded before any is opened, however many there are.
        val rows = record(List(uris.size) { UNNAMED to fallbackMime }, caption)
        val groups = uris.zip(rows).chunked(OPEN_AT_ONCE)
        finishing(emptyList(), rows) {
            groups.flatMapIndexed { index, group ->
                // At most OPEN_AT_ONCE streams are open at a time.
                val owned = mutableListOf<OpenedSource>()
                finishing(owned, group.map { it.second }) {
                    val sources = group.map { (uri, row) ->
                        var source: OpenedSource? = null
                        val opened = stoppable(row.id) {
                            // Deleted meanwhile: its provider is not asked for anything.
                            if (repository.items.get(row.id) != null) {
                                // Owned the moment it exists, so a failure below still closes it.
                                source = openOne(uri, fallbackMime).also { owned += it }
                                describe(row.id, source!!)
                            }
                        }
                        source?.takeIf { opened != null } ?: OpenedSource(UNNAMED, fallbackMime, null, null, INTERRUPTED)
                    }
                    if (index == groups.lastIndex) onOpened()
                    copyAll(sources, group.map { it.second }, onSaved)
                }
            }
        }
    }

    /** For sources that are already open. */
    suspend fun saveFiles(
        sources: List<OpenedSource>,
        caption: String? = null,
        onSaved: (Saved) -> Unit = {},
    ): List<Saved> = withContext(Dispatchers.IO) {
        val rows = mutableListOf<Item>()
        finishing(sources, rows) {
            rows += record(sources.map { it.name to it.mime }, caption)
            copyAll(sources, rows, onSaved)
        }
    }

    suspend fun saveFile(source: OpenedSource, caption: String? = null): Saved = saveFiles(listOf(source), caption).single()

    private val savingCapture = Mutex()

    /**
     * Saves a finished recording or photo from app-private storage, and deletes that plaintext only
     * once an item holds it. No row exists before the copy is complete, so a retry leaves nothing
     * behind. Null if the file is already gone. Throws if it cannot be saved now; the file then stays.
     */
    suspend fun saveCapture(file: File): Item? = savingCapture.withLock {
        withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext null
            if (file.length() > context.filesDir.usableSpace - SPARE_BYTES) throw IOException("ENOSPC")
            val stored = file.inputStream().use { repository.attachments.write(it) }
            try {
                val mime = if (file.extension == "jpg") "image/jpeg" else "audio/mp4"
                // The same bytes already saved: an earlier run stopped before deleting the plaintext.
                val item = repository.items.bySha(stored.sha256, 0) ?: repository.insert(
                    Item(
                        kind = kindFor(mime, file.name), title = file.name, attachment = stored.name, sizeBytes = stored.size,
                        sha256 = stored.sha256, mime = mime, createdAt = now(),
                    ),
                ).also { analyze(it.id) }
                file.delete()
                item
            } finally {
                withContext(NonCancellable) { repository.discardIfUnused(stored.name) }
            }
        }
    }

    /** Throws away waiting captures the owner chose to. Waits for a save already reading one. */
    suspend fun discardCaptures(files: List<File>): Unit = savingCapture.withLock {
        withContext(Dispatchers.IO) { files.forEach { it.delete() } }
    }

    /** Tries again for every capture still waiting in [dir]. Returns what to tell the owner, if anything. */
    suspend fun saveWaitingCaptures(dir: File): String? {
        var saved = 0
        var problem: String? = null
        MediaTemp.finished(dir).forEach { file ->
            try {
                if (saveCapture(file) != null) saved++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = captureNotSaved("A recording or photo", e)
            }
        }
        return problem ?: "Saved $saved waiting recording(s) or photo(s).".takeIf { saved > 0 }
    }

    /** Not cancellable: rows committed but never returned would stay COPYING until the next start. */
    private suspend fun record(files: List<Pair<String, String?>>, caption: String?): List<Item> = withContext(NonCancellable) {
        repository.insertAll(
            files.map { (name, mime) ->
                val kind = kindFor(mime, name)
                Item(
                    kind = kind,
                    title = titleFor(name, kind),
                    body = caption?.trim().orEmpty(),
                    sourceUrl = caption?.let { SharedText.urls(it).firstOrNull() },
                    mime = mime,
                    captureStatus = CaptureStatus.COPYING,
                    createdAt = now(),
                )
            },
        )
    }

    private suspend fun copyAll(sources: List<OpenedSource>, rows: List<Item>, onSaved: (Saved) -> Unit): List<Saved> =
        sources.zip(rows).map { (source, row) ->
            (stoppable(row.id) { copy(source, row) } ?: Saved(row.interrupted())).also(onSaved)
        }

    /** Runs [block] as the work of one row. Returns null if only that row was stopped. */
    private suspend fun <T : Any> stoppable(rowId: Long, block: suspend () -> T): T? = supervisorScope {
        val work = async(start = CoroutineStart.LAZY) { block() }
        running[rowId] = work
        try {
            work.await()
        } catch (e: CancellationException) {
            // Throws if it was the whole batch that was cancelled.
            ensureActive()
            null
        } finally {
            running.remove(rowId)
        }
    }

    /**
     * However a batch ends, its streams are closed and no row is left COPYING in a living process,
     * where it would look busy and block backups until the next start.
     */
    private suspend fun <T> finishing(sources: List<OpenedSource>, rows: List<Item>, block: suspend () -> T): T = try {
        block()
    } finally {
        // Closing an already consumed stream again is harmless.
        sources.forEach { runCatching { it.stream?.close() } }
        withContext(NonCancellable) {
            rows.forEach { row ->
                // A failure here must not hide the error that ended the batch; the next start retries.
                runCatching {
                    if (repository.items.get(row.id)?.captureStatus == CaptureStatus.COPYING) {
                        repository.modify(row.id) { it.interrupted() }
                    }
                }
            }
        }
    }

    private fun Item.interrupted(reason: String = INTERRUPTED) = if (captureStatus != CaptureStatus.COPYING) {
        this
    } else {
        copy(captureStatus = CaptureStatus.FAILED, analysisStatus = AnalysisStatus.UNSUPPORTED, analysisNote = reason)
    }

    private fun titleFor(name: String, kind: Kind) = if (name == UNNAMED) AnalysisPipeline.placeholderTitle(kind) else name

    /** Fills in what the provider reported, without replacing a title the owner already typed. */
    private suspend fun describe(rowId: Long, source: OpenedSource) {
        repository.modify(rowId) {
            val kind = kindFor(source.mime, source.name)
            it.copy(kind = kind, mime = source.mime, title = if (it.titleEdited) it.title else titleFor(source.name, kind))
        }
    }

    /**
     * The owner can edit, hide or delete a row while its file copies, so the result is applied to
     * the current row and only to the columns the copy owns.
     */
    private suspend fun copy(source: OpenedSource, row: Item): Saved {
        suspend fun fail(reason: String): Saved {
            // A row that already finished is left as it is.
            val failed = repository.modify(row.id) { it.interrupted(reason) }
            return Saved(failed ?: row.copy(captureStatus = CaptureStatus.FAILED, analysisNote = reason))
        }
        val job = currentCoroutineContext().job
        val done = try {
            when (val received = receive(source, job) { repository.items.get(row.id) != null }) {
                null -> return deleted(row)
                is Received.Refused -> return fail(received.reason)
                is Received.Stored -> try {
                    repository.completeCopy(row.id, received.file, now()) ?: return deleted(row)
                } finally {
                    // Asks the database rather than trusting how the call above ended.
                    withContext(NonCancellable) { repository.discardIfUnused(received.file.name) }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { fail(INTERRUPTED) }
            throw e
        } catch (e: Exception) {
            return fail(reason(e))
        }
        if (done.item.analyzedRevision < done.item.revision) analyze(done.item.id)
        return Saved(done.item, done.duplicate)
    }

    private sealed interface Received {
        data class Stored(val file: StoredFile) : Received
        data class Refused(val reason: String) : Received
    }

    /**
     * Copies an open source into the encrypted store, refusing empty, short and oversized input.
     * Null when [wanted] says nothing is waiting for the file any more.
     */
    private suspend fun receive(source: OpenedSource, job: Job, wanted: suspend () -> Boolean): Received? {
        val stream = source.stream ?: return Received.Refused(source.error ?: "Could not open the file.")
        return stream.use { opened ->
            // A length the descriptor guarantees, or the size of a regular file, can be trusted.
            val expected = source.exactSize ?: (opened as? FileInputStream)?.let(::regularFileRemaining)
            val input = if (opened is FileInputStream) PatientStream(opened, job, stallMillis, source.exactSize) else opened
            val needed = expected ?: source.declaredSize
            if (needed != null && needed > context.filesDir.usableSpace - SPARE_BYTES) {
                return Received.Refused(NO_SPACE)
            }
            if (!wanted()) return null
            val stored = repository.attachments.write(input)
            // Only the app's metadata is left to compare with when the source is a pipe.
            val promised = expected ?: source.declaredSize
            val incomplete = when {
                stored.size == 0L -> "The app sent an empty file. Share it again."
                promised != null && stored.size < promised ->
                    "Only ${size(stored.size)} of ${size(promised)} arrived. Share it again."
                else -> null
            }
            if (incomplete != null) {
                repository.attachments.delete(stored.name)
                Received.Refused(incomplete)
            } else {
                Received.Stored(stored)
            }
        }
    }

    /**
     * Adds files to an existing item, one at a time. Returns a reason for each file that was not
     * added; the item itself is never changed by a failure.
     */
    suspend fun attach(itemId: Long, uris: List<Uri>): List<String> = withContext(Dispatchers.IO) {
        val problems = uris.mapNotNull { uri ->
            val source = openOne(uri, null)
            try {
                when (val received = receive(source, currentCoroutineContext().job) { repository.items.get(itemId) != null }) {
                    null -> "The item was deleted."
                    is Received.Refused -> "${source.name}: ${received.reason}"
                    is Received.Stored -> try {
                        val row = repository.attach(itemId, received.file, source.name, source.mime)
                        if (row == null) "The item was deleted." else null
                    } finally {
                        withContext(NonCancellable) { repository.discardIfUnused(received.file.name) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "${source.name}: ${reason(e)}"
            } finally {
                runCatching { source.stream?.close() }
            }
        }
        analyze(itemId)
        problems
    }

    /** Records which files arrived together, with how each one went, under Imports. Returns the record's id. */
    suspend fun group(results: List<Saved>): Long = repository.db.withWriteTransaction {
        val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(now()))
        val batch = repository.online.insert(ImportBatch(name = "Shared files, $time", state = BatchState.DONE, createdAt = now()))
        repository.online.insert(results.map { entry(batch, it) })
        batch
    }

    private fun entry(batch: Long, saved: Saved): ImportEntry {
        val failed = saved.item.captureStatus != CaptureStatus.SAVED
        return ImportEntry(
            batchId = batch, url = "", title = saved.item.title, folder = "", tags = "",
            state = when {
                failed -> EntryState.FAILED
                saved.duplicate -> EntryState.DUPLICATE
                else -> EntryState.SAVED
            },
            note = if (failed) saved.item.analysisNote else "", itemId = saved.item.id,
        )
    }

    /**
     * Tries one failed file of a share again, while its grant is still alive. The new row is there before
     * the failed one goes, so nothing is lost if this is interrupted.
     */
    suspend fun retry(uri: Uri, mime: String?, caption: String?, failed: Saved, batch: Long?): Saved {
        val saved = importUris(listOf(uri), mime, caption).single()
        repository.db.withWriteTransaction {
            if (batch != null) {
                repository.online.entries(batch).find { it.itemId == failed.item.id }
                    ?.let { repository.online.update(entry(batch, saved).copy(id = it.id)) }
            }
        }
        repository.delete(failed.item.id)
        return saved
    }

    private fun deleted(row: Item) =
        Saved(row.copy(captureStatus = CaptureStatus.FAILED, analysisNote = "Deleted while it was being copied."))

    /** Rows still COPYING from an earlier process can never finish: their grants and streams are gone. */
    suspend fun failInterrupted(processStart: Long) = withContext(Dispatchers.IO) {
        repository.items.interrupted(processStart).forEach { repository.update(it.interrupted()) }
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    /** Bytes left in a regular file, which its size describes reliably. Null for pipes and sockets. */
    private fun regularFileRemaining(input: FileInputStream): Long? = runCatching {
        val stat = Os.fstat(input.fd)
        if (OsConstants.S_ISREG(stat.st_mode)) stat.st_size - input.channel.position() else null
    }.getOrNull()

    private fun reason(e: Exception) = when {
        e.isOutOfSpace() -> NO_SPACE
        else -> reasonFor(e)
    }

    private fun reasonFor(e: Exception) = when (e) {
        is SecurityException -> "Access to the file was denied or has expired. Share it again."
        is FileNotFoundException -> "The file is no longer available."
        is FileTooLargeException -> e.message!!
        is SourceStalledException -> e.message!!
        // Exception messages can contain paths or provider data, so only the type is kept.
        else -> "Copy failed (${e.javaClass.simpleName}). Share it again."
    }

    companion object {
        /**
         * A call to a provider that never answers keeps its thread until the process ends. The pool is
         * capped and queues nothing, so hung calls neither delay healthy ones nor pile up without bound.
         */
        private val providerCalls = ThreadPoolExecutor(0, 32, 60, TimeUnit.SECONDS, SynchronousQueue())
        private const val TOO_MANY_HUNG = "Too many apps are not responding. Restart TuckCue and share it again."
        private const val SPARE_BYTES = 50L shl 20
        private const val OPEN_AT_ONCE = 50
        private const val NO_SPACE = "Not enough free storage. Free some space and share it again."
        private const val UNNAMED = "Shared file"
        private const val INTERRUPTED = "Copy was interrupted. Share it again."

        fun captureNotSaved(what: String, e: Exception): String {
            val why = if (e.isOutOfSpace()) "not enough free storage" else e.javaClass.simpleName
            return "$what not saved ($why). It is kept on this phone and tried again when TuckCue next starts."
        }

        fun kindFor(mime: String?, name: String): Kind = when {
            mime?.startsWith("image/") == true -> Kind.IMAGE
            mime?.startsWith("audio/") == true -> Kind.AUDIO
            mime?.startsWith("video/") == true -> Kind.VIDEO
            mime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true) -> Kind.PDF
            else -> Kind.FILE
        }
    }
}

private class SourceStalledException : IOException("The source stopped sending data. Share it again.")

/**
 * A provider that streams through a pipe can go quiet for ever. Waiting in poll() rather than in a
 * blocking read lets the copy be stopped, and lets it give up when no byte arrives.
 */
private class PatientStream(
    private val input: FileInputStream,
    private val job: Job,
    private val stallMillis: Long,
    /** The descriptor's own length. Once it is reached the stream ends, even if the pipe stays open. */
    private val exactSize: Long?,
) : InputStream() {
    private var consumed = 0L

    override fun read(): Int {
        if (await()) return -1
        return input.read().also { if (it >= 0) consumed++ }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (await()) return -1
        return input.read(buffer, offset, length).also { if (it > 0) consumed += it }
    }

    /** Waits for data. Returns true when the guaranteed length has been read. */
    private fun await(): Boolean {
        if (exactSize != null && consumed >= exactSize) return true
        val request = StructPollfd().apply {
            fd = input.fd
            events = OsConstants.POLLIN.toShort()
        }
        val deadline = SystemClock.elapsedRealtime() + stallMillis
        while (true) {
            job.ensureActive()
            // A regular file is always ready; only pipes and sockets wait here.
            if (Os.poll(arrayOf(request), 250) != 0) return false
            if (SystemClock.elapsedRealtime() > deadline) throw SourceStalledException()
        }
    }
}
