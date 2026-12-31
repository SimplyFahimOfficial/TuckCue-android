package dev.tuckcue.app.analysis

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.network.Credential
import dev.tuckcue.app.network.Credentials
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.storage.AiJob
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.random.Random

/** What the preview screen shows before anything is sent. */
data class Draft(
    val text: String,
    val found: Map<String, Int>,
    val truncated: Boolean,
    /** A private item: only a reviewed excerpt may be sent. */
    val excerpt: Boolean,
    val provider: ProviderId,
    val model: String,
    val tokens: Long,
)

/**
 * The durable queue of approved requests. Privacy, content, consent, provider, budget and the network
 * are checked immediately before each request, and again before its reply is kept.
 */
class AiQueue(
    private val repository: Repository,
    private val settings: OnlineSettings,
    private val credentials: Credentials,
    private val gate: () -> Gate,
    private val providerFor: (ProviderId, String, Credential) -> AiProvider,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Random::nextDouble,
) {
    private val online = repository.online
    private val running = Mutex()

    /** The text a request for this item would start from, redacted. Null if there is nothing to send. */
    suspend fun draft(itemId: Long, includeNotes: Boolean = false, redact: Boolean = true): Draft? {
        val item = repository.items.get(itemId) ?: return null
        val excerpt = repository.effectivePrivacy(item) == Privacy.PRIVATE
        val raw = Outgoing.item(
            item, online.source(itemId), repository.library.attachments(itemId), includeNotes, identifiers = !excerpt,
        )
        if (raw.isBlank()) return null
        // An excerpt of a private item is always redacted first; the owner can still edit it.
        val redaction = if (redact || excerpt) Redactor.redact(raw, dropLinks = excerpt) else Redaction(raw, emptyMap(), false)
        val (text, truncated) = Outgoing.fit(redaction.text)
        val provider = settings.provider
        return Draft(text, redaction.found, truncated, excerpt, provider, settings.model(provider), Outgoing.tokens(text))
    }

    /**
     * Queues exactly [text], which the owner has seen. For a private item [reviewed] must be true.
     * Returns why it was not queued, or null.
     */
    suspend fun approve(itemId: Long, text: String, reviewed: Boolean, truncated: Boolean = false): String? =
        repository.db.withWriteTransaction {
            val item = repository.items.get(itemId)?.takeIf { it.deletedAt == null && it.captureStatus == CaptureStatus.SAVED }
                ?: return@withWriteTransaction "This item cannot be analysed."
            val privacy = repository.effectivePrivacy(item)
            val provider = settings.provider
            val model = settings.model(provider)
            val (fitted, cut) = Outgoing.fit(text.trim())
            val hash = Outgoing.hash(fitted)
            when {
                settings.mode != NetworkMode.CLOUD -> "Turn on Protected cloud in Intelligence settings first."
                !credentials.has(provider) -> "Add your ${provider.label} key in Intelligence settings first."
                fitted.isEmpty() -> "There is nothing to send."
                privacy == Privacy.PRIVATE && !reviewed -> "Confirm that you have reviewed the excerpt."
                analysed(itemId, hash, provider, model) -> "This exact text was already analysed with this model."
                else -> {
                    online.put(
                        AiJob(
                            itemId, provider.name, model, item.revision, privacy, auto = false,
                            excerpt = privacy == Privacy.PRIVATE, payload = fitted, payloadHash = hash,
                            truncated = truncated || cut, createdAt = now(),
                        ),
                    )
                    null
                }
            }
        }

    /**
     * Queues a newly retrieved public page if the owner allowed that: a public link, saved after
     * consent, in an approved category, with nothing sensitive found. True if queued.
     */
    suspend fun considerAuto(itemId: Long): Boolean = repository.db.withWriteTransaction {
        val item = repository.items.get(itemId) ?: return@withWriteTransaction false
        val content = automaticContent(item) ?: return@withWriteTransaction false
        val provider = settings.provider
        val model = settings.model(provider)
        val hash = Outgoing.hash(content.first)
        if (online.job(itemId) != null || analysed(itemId, hash, provider, model)) return@withWriteTransaction false
        online.put(
            AiJob(
                itemId, provider.name, model, item.revision, Privacy.PUBLIC, auto = true, excerpt = false,
                payload = "", payloadHash = hash, truncated = content.second, createdAt = now(),
                // Time to mark a link just saved as private before anything is sent.
                nextAttemptAt = item.createdAt + AUTOMATIC_DELAY,
            ),
        )
        true
    }

    /** The redacted page text for an automatic request, or null if the item does not qualify right now. */
    private suspend fun automaticContent(item: Item): Pair<String, Boolean>? {
        val provider = settings.provider
        if (settings.mode != NetworkMode.CLOUD || settings.consent != provider || item.createdAt < settings.consentSince) return null
        if (item.kind != Kind.URL || item.deletedAt != null || repository.effectivePrivacy(item) != Privacy.PUBLIC) return null
        if (item.sourceUrl?.let(UrlRules::sensitive) != false) return null
        val source = online.source(item.id)?.takeIf { it.hasContent && !it.manual } ?: return null
        if (Outgoing.category(source) !in settings.categories) return null
        val redaction = Redactor.redact(Outgoing.page(source))
        if (redaction.highRisk || redaction.text.isBlank()) return null
        return Outgoing.fit(redaction.text)
    }

    private suspend fun analysed(itemId: Long, hash: String, provider: ProviderId, model: String): Boolean {
        val result = online.result(itemId) ?: return false
        return result.payloadHash == hash && result.provider == provider.name && result.model == model &&
            result.schema == ResponseValidator.SCHEMA_VERSION
    }

    suspend fun cancel(itemId: Long) = online.dropJob(itemId)

    suspend fun clear() = online.clearJobs()

    /** Withdraws automatic consent and cancels everything waiting, approved or automatic. */
    suspend fun revoke() {
        settings.revokeAutomatic()
        online.clearJobs()
    }

    /** Lets a request that gave up be tried again. */
    suspend fun retry(itemId: Long) {
        online.job(itemId)?.let { online.put(it.copy(attempts = 0, nextAttemptAt = 0, note = "")) }
        settings.pause(settings.provider, null)
    }

    /** Sends what is due. Returns when to run again, or null if nothing is waiting on time. */
    suspend fun run(): Long? = running.withLock {
        var next: Long? = null
        for (queued in online.jobs()) {
            // Read again: it may have been cancelled or replaced while an earlier one was in flight.
            val job = online.job(queued.itemId) ?: continue
            val later = dispatch(job) ?: continue
            next = minOf(next ?: later, later)
        }
        next
    }

    /** Null when nothing is scheduled for this job; otherwise when to look again. */
    private suspend fun dispatch(job: AiJob): Long? {
        if (job.nextAttemptAt == NEVER) return null
        val provider = ProviderId.entries.find { it.name == job.provider }
        val item = repository.items.get(job.itemId)
        // What was approved no longer exists: cancel rather than send something else.
        if (provider == null || item == null || item.deletedAt != null || item.revision != job.revision ||
            provider != settings.provider || job.model != settings.model(provider)
        ) {
            online.dropJob(job.itemId)
            return null
        }
        val privacy = repository.effectivePrivacy(item)
        if (privacy != job.privacy) {
            online.dropJob(job.itemId)
            return null
        }
        val content = if (job.auto) {
            val current = automaticContent(item)
            if (current == null || Outgoing.hash(current.first) != job.payloadHash) {
                online.dropJob(job.itemId)
                return null
            }
            current.first
        } else {
            job.payload
        }
        if (analysed(job.itemId, job.payloadHash, provider, job.model)) {
            online.dropJob(job.itemId)
            return null
        }
        val time = now()
        if (job.nextAttemptAt > time) return job.nextAttemptAt
        val cool = settings.coolUntil(provider)
        if (cool > time) return note(job, "Rate limited. Waiting.", cool)
        if (settings.mode != NetworkMode.CLOUD) return note(job, "Waiting: Protected cloud is off.")
        val credential = credentials.get(provider) ?: return note(job, "Waiting for your ${provider.label} key.")

        val estimate = Outgoing.tokens(content) + ChatCompletionsProvider.PROMPT_TOKENS + EXPECTED_OUTPUT
        val used = usage(provider)
        val open = gate()
        val consent = Consent(
            provider.name,
            standingForPublic = job.auto && settings.consent == provider,
            approved = if (job.auto) emptySet() else setOf(job.itemId to job.revision),
        )
        val decision = Policy.decide(
            item.copy(privacy = privacy), provider.name, consent,
            online = open == Gate.OPEN, paused = settings.paused(provider) != null,
            withinBudget = Budget.allows(
                used.requests, used.inputTokens + used.outputTokens, estimate,
                settings.requestBudget(provider), settings.tokenBudget(provider), job.auto,
            ),
            reviewedExcerpt = job.excerpt,
        )
        when (decision) {
            Dispatch.BLOCKED_PRIVATE, Dispatch.NEEDS_CONSENT -> {
                online.dropJob(job.itemId)
                return null
            }
            Dispatch.PAUSED -> return note(job, "Paused. ${settings.paused(provider)}")
            // The connection itself wakes the worker, so no time is set.
            Dispatch.WAIT_OFFLINE -> return note(job, if (open == Gate.METERED) "Waiting for Wi-Fi." else "Waiting for a connection.")
            Dispatch.WAIT_QUOTA -> return note(job, "$BUDGET_NOTE. Waiting until it resets.", Budget.nextDay(time))
            Dispatch.SEND -> Unit
        }
        if (job.attempts >= MAX_ATTEMPTS) return giveUp(job, "Stopped after $MAX_ATTEMPTS attempts. Retry from the item.")
        // Counted before sending: a request cut off by the process dying is not repeated for ever. The
        // checks above took time, so the job, item and privacy are read again in the same write.
        val sending = job.copy(attempts = job.attempts + 1, note = "Sending…")
        val stillWanted = repository.db.withWriteTransaction {
            val current = repository.items.get(job.itemId)
            val unchanged = online.job(job.itemId) == job && current != null && current.deletedAt == null &&
                current.revision == job.revision && repository.effectivePrivacy(current) == job.privacy
            if (unchanged) online.put(sending)
            unchanged
        }
        // Whatever changed it also asks for another run.
        if (!stillWanted) return null
        val outcome = try {
            providerFor(provider, job.model, credential).extract(content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AiOutcome.Rejected("The request could not be made (${e.javaClass.simpleName}).")
        }
        if (outcome is AiOutcome.Closed) return note(job, "Waiting for a connection.")
        record(provider, outcome, estimate)
        return apply(sending, provider, outcome)
    }

    private suspend fun apply(job: AiJob, provider: ProviderId, outcome: AiOutcome): Long? {
        // Cancelled, replaced or revoked while in flight: the reply is thrown away.
        if (online.job(job.itemId)?.createdAt != job.createdAt) return null
        return when (outcome) {
            is AiOutcome.Success -> {
                store(job, outcome.extraction)
                null
            }
            is AiOutcome.RateLimited -> {
                val at = (outcome.retryAtMillis ?: (now() + backoff(job.attempts))) + (random() * 5_000).toLong()
                settings.cool(provider, at)
                // Waiting out a stated limit is not a failed attempt; without a time, the wait keeps growing.
                val counted = if (outcome.retryAtMillis != null) job.attempts - 1 else job.attempts
                if (counted >= MAX_ATTEMPTS) giveUp(job, "Still rate limited. Retry from the item.")
                else note(job.copy(attempts = counted), "Rate limited. Waiting.", at)
            }
            AiOutcome.AuthFailed -> {
                settings.pause(provider, "The key or account ID was rejected.")
                note(job.copy(attempts = 0), "Paused. The key or account ID was rejected.")
            }
            is AiOutcome.ModelUnavailable -> {
                settings.pause(provider, outcome.reason)
                note(job.copy(attempts = 0), "Paused. ${outcome.reason}")
            }
            is AiOutcome.Retryable ->
                if (job.attempts >= MAX_ATTEMPTS) giveUp(job, "${outcome.reason}. Retry from the item.")
                else note(job, "${outcome.reason}. Will retry.", now() + backoff(job.attempts))
            is AiOutcome.Rejected -> giveUp(job, "The reply was discarded: ${outcome.reason}")
            is AiOutcome.Closed -> note(job, "Waiting for a connection.")
        }
    }

    private suspend fun store(job: AiJob, extraction: AiExtraction): Unit = repository.db.withWriteTransaction {
        val item = repository.items.get(job.itemId) ?: return@withWriteTransaction
        // Checked again inside the write: anything may have changed while the request was out.
        val stale = item.deletedAt != null || item.revision != job.revision ||
            repository.effectivePrivacy(item) != job.privacy || online.job(job.itemId)?.createdAt != job.createdAt ||
            settings.provider.name != job.provider || (job.auto && settings.consent?.name != job.provider)
        online.dropJob(job.itemId)
        if (stale) return@withWriteTransaction
        online.put(
            AiResult(
                job.itemId, job.revision, job.provider, job.model, ResponseValidator.SCHEMA_VERSION, job.payloadHash,
                job.auto, job.excerpt, job.truncated, extraction.dropped,
                Json.encodeToString(AiExtraction.serializer(), extraction), now(),
            ),
        )
        // Kept apart from the owner's words: the summary and tags are search helpers, never edits.
        repository.modify(job.itemId) {
            it.copy(
                summary = listOfNotNull(extraction.shortSummary, extraction.detailedSummary).joinToString("\n\n"),
                tags = Tags.list(Tags.store(extraction.tags)).joinToString(", "),
                aiRevision = it.revision,
            )
        }
    }

    /** Removes the AI result and what search took from it. The item and the owner's tags stay. */
    suspend fun removeResult(itemId: Long) = repository.db.withWriteTransaction {
        online.dropResult(itemId)
        repository.modify(itemId) { it.copy(summary = "", tags = "", aiRevision = 0) }
        Unit
    }

    private suspend fun note(job: AiJob, note: String, at: Long = 0): Long? {
        rewrite(job.copy(note = note, nextAttemptAt = at))
        return at.takeIf { it > 0 }
    }

    private suspend fun giveUp(job: AiJob, note: String): Long? {
        rewrite(job.copy(note = note, nextAttemptAt = NEVER))
        return null
    }

    /** Updates a job only while it is still the one that was read: a cancelled one stays cancelled. */
    private suspend fun rewrite(job: AiJob) = repository.db.withWriteTransaction {
        if (online.job(job.itemId)?.createdAt == job.createdAt) online.put(job)
    }

    /** After the budget changes, requests held for the next day are looked at again. */
    suspend fun budgetChanged() = online.jobs().filter { it.note.startsWith(BUDGET_NOTE) }.forEach {
        rewrite(it.copy(nextAttemptAt = 0))
    }

    /** 30 s, doubling to 6 h, spread by half either way so retries do not arrive together. */
    fun backoff(attempt: Int): Long {
        val base = (30_000L shl (attempt - 1).coerceIn(0, 10)).coerceAtMost(6 * 3_600_000L)
        return (base * (0.5 + random())).toLong()
    }

    private suspend fun usage(provider: ProviderId): Usage {
        val day = Budget.day(now())
        return online.usage(day, provider.name) ?: Usage(day, provider.name)
    }

    private suspend fun record(provider: ProviderId, outcome: AiOutcome, estimate: Long) = repository.db.withWriteTransaction {
        val used = usage(provider)
        val spent = when (outcome) {
            is AiOutcome.Success -> outcome.usage.takeIf { it.inputTokens + it.outputTokens > 0 }
            is AiOutcome.Rejected -> outcome.usage
            else -> null
        }
        // A successful call that reports nothing is counted at the estimate; refused calls cost nothing.
        val input = spent?.inputTokens ?: if (outcome is AiOutcome.Success) estimate else 0
        online.put(
            used.copy(
                requests = used.requests + 1,
                inputTokens = used.inputTokens + input,
                outputTokens = used.outputTokens + (spent?.outputTokens ?: 0),
            ),
        )
    }

    /** Sends one synthetic sentence, never anything from the library. */
    suspend fun test(): String {
        val provider = settings.provider
        if (settings.mode != NetworkMode.CLOUD) return "Choose Protected cloud to test the connection."
        val credential = credentials.get(provider) ?: return "Save your key first."
        val outcome = try {
            providerFor(provider, settings.model(provider), credential).extract(SYNTHETIC)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "The request could not be made (${e.javaClass.simpleName})."
        }
        if (outcome !is AiOutcome.Closed) record(provider, outcome, Outgoing.tokens(SYNTHETIC))
        return when (outcome) {
            is AiOutcome.Success -> {
                settings.pause(provider, null)
                settings.cool(provider, 0)
                "Connection works. The synthetic test was read correctly."
            }
            is AiOutcome.RateLimited -> "The provider is rate limiting. The key was accepted."
            AiOutcome.AuthFailed -> "The key or account ID was rejected.".also { settings.pause(provider, it) }
            is AiOutcome.ModelUnavailable -> outcome.reason.also { settings.pause(provider, it) }
            is AiOutcome.Retryable -> outcome.reason
            is AiOutcome.Rejected -> "Reached the provider, but its reply was not usable: ${outcome.reason}"
            is AiOutcome.Closed -> if (outcome.gate == Gate.METERED) "Waiting for Wi-Fi." else "No connection."
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 5
        const val NEVER = Long.MAX_VALUE
        const val AUTOMATIC_DELAY = 60_000L
        private const val BUDGET_NOTE = "Today's budget is used"
        private const val EXPECTED_OUTPUT = 1_000L
        const val SYNTHETIC = "Synthetic test: buy a notebook on 5 January 2027 for ₹40."
    }
}
