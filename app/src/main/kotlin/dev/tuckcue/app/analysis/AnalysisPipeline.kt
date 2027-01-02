package dev.tuckcue.app.analysis

import android.util.Log
import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Extraction
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.transcript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Saved item → local extraction → facts and index. All of it stays on the phone; AI requests are a
 * separate queue ([AiQueue]) that only explicit approval or consent can fill.
 * Each stage writes only if the item still has the revision it read.
 */
class AnalysisPipeline(
    private val repository: Repository,
    private val extractor: ContentExtractor,
    /** Replaceable so a test can act while an added file is being read. */
    private val readFile: suspend (Item) -> Extraction = extractor::extract,
) {
    private val mutex = Mutex()

    /** One item at a time: a second run must never mistake a first one still reading for a crash. */
    suspend fun analyze(itemId: Long) = mutex.withLock {
        val item = repository.items.get(itemId) ?: return@withLock
        if (item.captureStatus != CaptureStatus.SAVED) return@withLock
        when {
            item.analyzedRevision < item.revision || item.extractorVersion < 0 -> local(item)
            // Read by an earlier version: derive what is new from the text already held, with no new OCR.
            item.extractorVersion == 0 -> repository.applyAnalysis(item.id, item.revision, LocalFacts.of(item)) {
                it.copy(extractorVersion = READ_PARTLY)
            }
        }
        readAttachments(itemId)
    }

    private suspend fun readAttachments(itemId: Long) {
        val item = repository.items.get(itemId) ?: return
        val waiting = repository.library.attachments(itemId)
            .filter { it.status == AnalysisStatus.PENDING || it.status == AnalysisStatus.RUNNING }
        for (file in waiting) {
            val previous = file.extractedText.orEmpty()
            // Two starts that never finished: a file that crashes a native parser is not tried forever.
            if (file.attempts >= MAX_ATTEMPTS) {
                repository.setAttachmentText(file.id, previous, AnalysisStatus.FAILED, "Reading stopped unexpectedly twice.")
                continue
            }
            // A merge may have moved the file, or the owner removed it, since the list was read.
            val current = updateAttachment(file.id) { it.copy(status = AnalysisStatus.RUNNING, attempts = it.attempts + 1) }
                ?: continue
            val asItem = item.copy(
                kind = Importer.kindFor(file.mime, file.name), title = file.name, attachment = file.file, mime = file.mime,
                sizeBytes = file.sizeBytes,
            )
            try {
                // A transcript is what is known about a recording; reading the file again cannot replace it.
                val spoken = repository.transcript(current.itemId, file.id)
                val result = if (spoken.isEmpty()) readFile(asItem) else heard(current.itemId, file.id, spoken)
                repository.setAttachmentText(file.id, result.text, result.status, result.note)
            } catch (e: CancellationException) {
                // Stopped by the system, not by the file, so it does not count as an attempt.
                withContext(NonCancellable) {
                    updateAttachment(file.id) { it.copy(status = AnalysisStatus.PENDING, attempts = maxOf(0, it.attempts - 1)) }
                }
                throw e
            } catch (e: Throwable) {
                Log.e("TuckCue", "Attachment reading failed: ${e.javaClass.simpleName}")
                repository.setAttachmentText(file.id, previous, AnalysisStatus.FAILED, "Reading failed (${e.javaClass.simpleName}).")
            }
        }
    }

    /** Changes the row as it is now. Null if it is gone. */
    private suspend fun updateAttachment(id: Long, change: (Attachment) -> Attachment): Attachment? =
        repository.db.withWriteTransaction {
            repository.library.attachment(id)?.let(change)?.also { repository.library.update(it) }
        }

    private suspend fun heard(itemId: Long, attachmentId: Long, spoken: String): Extraction {
        val note = transcriptNote(repository.knowledge.segments(itemId), attachmentId)
        return Extraction(spoken, status = if (note.isEmpty()) AnalysisStatus.LOCAL_COMPLETE else AnalysisStatus.PARTIAL, note = note)
    }

    private suspend fun local(item: Item) {
        // Still RUNNING means an earlier attempt died with the process. Allow one retry, then stop:
        // a file that crashes a native parser would otherwise restart the app forever.
        val died = item.analysisStatus == AnalysisStatus.RUNNING
        if (died && item.analysisNote == RETRYING) {
            repository.applyAnalysis(item.id, item.revision, null) {
                it.copy(
                    analysisStatus = AnalysisStatus.FAILED,
                    analysisNote = "Reading stopped unexpectedly twice. The original is saved.",
                    analyzedRevision = it.revision,
                    extractorVersion = READ_PARTLY,
                )
            }
            return
        }
        // Conditional on the revision, so an edit made meanwhile is never left marked RUNNING.
        val started = repository.applyAnalysis(item.id, item.revision, null) {
            it.copy(analysisStatus = AnalysisStatus.RUNNING, analysisNote = if (died) RETRYING else "")
        }
        if (!started) return
        try {
            // Editing the words around a fully read file does not read the file again.
            val spoken = repository.transcript(item.id, 0)
            val result = when {
                // A transcript is what is known about a recording; reading the file again cannot replace it.
                spoken.isNotEmpty() -> heard(item.id, 0, spoken)
                item.attachment != null && item.extractorVersion == READ -> Extraction(item.extractedText)
                else -> extractor.extract(item)
            }
            val facts = LocalFacts.of(item, result.text, result.note == LocalFacts.HARD_TO_READ)
            repository.applyAnalysis(item.id, item.revision, facts) { current ->
                val firstLine = result.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80)
                current.copy(
                    title = if (!current.titleEdited && current.title == placeholderTitle(current.kind)) firstLine ?: current.title else current.title,
                    extractedText = result.text,
                    meta = result.meta.ifEmpty { current.meta },
                    analysisStatus = result.status,
                    analysisNote = result.note,
                    analyzedRevision = current.revision,
                    extractorVersion = if (result.status == AnalysisStatus.LOCAL_COMPLETE && result.note.isEmpty()) READ else READ_PARTLY,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Includes OutOfMemoryError from large images. The original stays saved; the UI offers retry.
            repository.applyAnalysis(item.id, item.revision, null) {
                it.copy(
                    analysisStatus = AnalysisStatus.FAILED,
                    analysisNote = "Reading failed (${e.javaClass.simpleName}). The original is saved.",
                    analyzedRevision = it.revision,
                    extractorVersion = READ_PARTLY,
                )
            }
        }
    }

    companion object {
        const val RETRYING = "Retrying."
        private const val MAX_ATTEMPTS = 2
        /** [Item.extractorVersion]: read completely, so its text can be reused; or read with gaps. */
        private const val READ = 1
        private const val READ_PARTLY = 2

        /** What the file's newest transcript says is missing from it; empty for nothing. */
        fun transcriptNote(segments: List<ContentSegment>, attachmentId: Long): String {
            val lines = segments.filter { it.kind == SegmentKind.TRANSCRIPT && it.attachmentId == attachmentId }
            // Every part counts. A corrected line keeps the mark of an old run, so it counts only if newest.
            val checked = lines.filterNot { it.edited } + listOfNotNull(lines.maxByOrNull { it.createdAt })
            return when {
                checked.any { it.source.endsWith(MediaQueue.UNFINISHED_SOURCE) } -> MediaQueue.UNFINISHED
                checked.any { MediaQueue.PARTIAL_SOURCE in it.source } -> MediaQueue.PARTIAL
                else -> ""
            }
        }

        fun placeholderTitle(kind: Kind) = kind.name.lowercase().replaceFirstChar { it.uppercase() }
    }
}
