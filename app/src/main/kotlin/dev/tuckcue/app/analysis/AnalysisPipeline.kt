package dev.tuckcue.app.analysis

import android.util.Log
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Extraction
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.policy.UsageLedger
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Saved item → local extraction → facts and index → optional approved AI → validated metadata.
 * Each stage writes only if the item still has the revision it read. M0 wires no AI provider.
 */
class AnalysisPipeline(
    private val repository: Repository,
    private val extractor: ContentExtractor,
    private val provider: AiProvider? = null,
    private val consent: () -> Consent? = { null },
    private val online: () -> Boolean = { false },
    private val ledger: UsageLedger? = null,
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
        provider?.let { remote(it, itemId) }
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
            repository.library.update(file.copy(status = AnalysisStatus.RUNNING, attempts = file.attempts + 1))
            val asItem = item.copy(
                kind = Importer.kindFor(file.mime, file.name), attachment = file.file, mime = file.mime, sizeBytes = file.sizeBytes,
            )
            try {
                val result = extractor.extract(asItem)
                repository.setAttachmentText(file.id, result.text, result.status, result.note)
            } catch (e: CancellationException) {
                // Stopped by the system, not by the file, so it does not count as an attempt.
                withContext(NonCancellable) { repository.library.update(file.copy(status = AnalysisStatus.PENDING)) }
                throw e
            } catch (e: Throwable) {
                Log.e("TuckCue", "Attachment reading failed: ${e.javaClass.simpleName}")
                repository.setAttachmentText(file.id, previous, AnalysisStatus.FAILED, "Reading failed (${e.javaClass.simpleName}).")
            }
        }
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
            val result = if (item.attachment != null && item.extractorVersion == READ) {
                Extraction(item.extractedText)
            } else {
                extractor.extract(item)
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

    private suspend fun remote(provider: AiProvider, itemId: Long) {
        val stored = repository.items.get(itemId) ?: return
        if (stored.deletedAt != null) return
        // Folders and collections can only make an item stricter.
        val item = stored.copy(privacy = repository.effectivePrivacy(stored))
        if (item.aiRevision >= item.revision || item.analysisStatus == AnalysisStatus.FAILED) return
        // Source text only: earlier AI summaries are never fed back in.
        val source = listOf("body" to item.body, "extracted" to item.extractedText)
            .filter { it.second.isNotBlank() }
            .map { Segment(it.first, it.second.take(MAX_SEGMENT)) }
        if (source.isEmpty()) return

        suspend fun status(status: AnalysisStatus, note: String) {
            repository.applyAnalysis(item.id, item.revision, null) { it.copy(analysisStatus = status, analysisNote = note) }
        }

        when (Policy.decide(item, provider.id, consent(), online(), provider.paused, withinBudget = ledger?.canSpend(ESTIMATED_TOKENS) ?: true)) {
            Dispatch.BLOCKED_PRIVATE -> return
            Dispatch.NEEDS_CONSENT -> return status(AnalysisStatus.AWAITING_CONSENT, "Waiting for your approval.")
            Dispatch.WAIT_OFFLINE -> return status(AnalysisStatus.QUEUED, "Waiting for a connection.")
            Dispatch.WAIT_QUOTA -> return status(AnalysisStatus.QUEUED, "Daily allowance used. Waiting.")
            Dispatch.PAUSED -> return status(AnalysisStatus.QUEUED, "Provider paused. Check the key.")
            Dispatch.SEND -> Unit
        }
        val outcome = provider.extract(source)
        // Tokens are spent whether or not the result is still wanted.
        if (outcome is AiOutcome.Success) ledger?.record(outcome.usage.inputTokens + outcome.usage.outputTokens)
        when (outcome) {
            is AiOutcome.Success -> repository.applyAnalysis(item.id, item.revision, null) { current ->
                // Privacy may have changed while the request was in flight.
                if (repository.effectivePrivacy(current) != item.privacy) {
                    current
                } else {
                    current.copy(
                        title = outcome.extraction.title?.takeUnless { current.titleEdited } ?: current.title,
                        summary = outcome.extraction.summary.orEmpty(),
                        tags = outcome.extraction.tags.joinToString(", "),
                        aiRevision = current.revision,
                        analysisStatus = AnalysisStatus.AI_COMPLETE,
                        analysisNote = "",
                    )
                }
            }
            is AiOutcome.RateLimited -> status(AnalysisStatus.QUEUED, "Rate limited. Will wait.")
            AiOutcome.AuthFailed -> status(AnalysisStatus.QUEUED, "Provider rejected the key.")
            is AiOutcome.Retryable -> status(AnalysisStatus.QUEUED, outcome.reason)
            is AiOutcome.Rejected -> status(AnalysisStatus.PARTIAL, "AI result discarded. Local results are kept.")
        }
    }

    companion object {
        private const val MAX_SEGMENT = 12_000
        private const val ESTIMATED_TOKENS = 2_500L
        const val RETRYING = "Retrying."
        private const val MAX_ATTEMPTS = 2
        /** [Item.extractorVersion]: read completely, so its text can be reused; or read with gaps. */
        private const val READ = 1
        private const val READ_PARTLY = 2

        fun placeholderTitle(kind: Kind) = kind.name.lowercase().replaceFirstChar { it.uppercase() }
    }
}
