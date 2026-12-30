package dev.tuckcue.app.analysis

import android.util.Log
import dev.tuckcue.app.extract.ContentExtractor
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
    suspend fun analyze(itemId: Long) {
        val item = repository.items.get(itemId) ?: return
        if (item.captureStatus != CaptureStatus.SAVED) return
        if (item.analyzedRevision < item.revision) local(item)
        readAttachments(itemId)
        provider?.let { remote(it, itemId) }
    }

    private suspend fun readAttachments(itemId: Long) {
        val item = repository.items.get(itemId) ?: return
        for (file in repository.library.attachments(itemId).filter { it.extractedText == null }) {
            // Marked before reading, so a file that crashes a native parser is tried only once.
            repository.setAttachmentText(file.id, "")
            val asItem = item.copy(
                kind = Importer.kindFor(file.mime, file.name), attachment = file.file, mime = file.mime, sizeBytes = file.sizeBytes,
            )
            try {
                repository.setAttachmentText(file.id, extractor.extract(asItem).text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("TuckCue", "Attachment reading failed: ${e.javaClass.simpleName}")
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
            val result = extractor.extract(item)
            val facts = LocalFacts.of(item, result.text)
            repository.applyAnalysis(item.id, item.revision, facts) { current ->
                val firstLine = result.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80)
                current.copy(
                    title = if (!current.titleEdited && current.title == placeholderTitle(current.kind)) firstLine ?: current.title else current.title,
                    extractedText = result.text,
                    meta = result.meta.ifEmpty { current.meta },
                    analysisStatus = result.status,
                    analysisNote = result.note,
                    analyzedRevision = current.revision,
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

        fun placeholderTitle(kind: Kind) = kind.name.lowercase().replaceFirstChar { it.uppercase() }
    }
}
