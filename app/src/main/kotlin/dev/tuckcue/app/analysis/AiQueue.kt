package dev.tuckcue.app.analysis

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.network.Credential
import dev.tuckcue.app.network.Credentials
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.policy.UsageMeter
import dev.tuckcue.app.storage.AiJob
import dev.tuckcue.app.storage.AiResult
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PastResult
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** What the preview screen shows before anything is sent. */
data class Draft(
    val text: String,
    val found: Map<String, Int>,
    val truncated: Boolean,
    /** Characters in the whole text, of which [text] is the start when [truncated]. */
    val total: Int,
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
    private val meter = UsageMeter(repository, settings)
    private val running = Mutex()

    /** The text a request for this item would start from, redacted. Null if there is nothing to send. */
    suspend fun draft(itemId: Long, includeNotes: Boolean = false, redact: Boolean = true): Draft? = withContext(Dispatchers.Default) {
        // Redaction of a long text would stall a caller on the main thread.
        val item = repository.items.get(itemId) ?: return@withContext null
        val excerpt = repository.privacyToSend(item) == Privacy.PRIVATE
        val raw = Outgoing.item(
            item, online.source(itemId), repository.library.attachments(itemId), includeNotes, identifiers = !excerpt,
        )
        if (raw.isBlank()) return@withContext null
        // An excerpt of a private item is always redacted first; the owner can still edit it.
        val redaction = if (redact || excerpt) Redactor.redact(raw, dropLinks = excerpt) else Redaction(raw, emptyMap(), false)
        val (text, truncated) = Outgoing.fit(redaction.text)
        val provider = settings.provider
        Draft(text, redaction.found, truncated, redaction.text.length, excerpt, provider, settings.model(provider), Outgoing.tokens(text))
    }

    /**
     * Queues exactly [text], which the owner has seen. For a private item [reviewed] must be true.
     * Returns why it was not queued, or null.
     */
    suspend fun approve(itemId: Long, text: String, reviewed: Boolean, truncated: Boolean = false): String? =
        repository.db.withWriteTransaction {
            val item = repository.items.get(itemId)?.takeIf { it.deletedAt == null && it.captureStatus == CaptureStatus.SAVED }
                ?: return@withWriteTransaction "This item cannot be analysed."
            val privacy = repository.privacyToSend(item)
            val provider = settings.provider
            val model = settings.model(provider)
            val fitted = text.trim()
            val hash = Outgoing.hash(fitted)
            when {
                settings.mode != NetworkMode.CLOUD -> "Turn on Protected cloud in Intelligence settings first."
                !credentials.has(provider) -> "Add your ${provider.label} key in Intelligence settings first."
                fitted.isEmpty() -> "There is nothing to send."
                // Never cut here: what is sent must be exactly what the owner read.
                Outgoing.tokens(fitted) > Outgoing.MAX_CONTENT_TOKENS ->
                    "The text is too long to send. Shorten it to about ${Outgoing.MAX_CONTENT_TOKENS} tokens."
                privacy == Privacy.PRIVATE && !reviewed -> "Confirm that you have reviewed the excerpt."
                analysed(itemId, hash, provider, model) -> "This exact text was already analysed with this model."
                else -> {
                    online.put(
                        AiJob(
                            itemId, newId(), provider.name, model, item.revision, privacy, auto = false,
                            excerpt = privacy == Privacy.PRIVATE, payload = fitted, payloadHash = hash,
                            truncated = truncated, createdAt = now(),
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
                itemId, newId(), provider.name, model, item.revision, Privacy.PUBLIC, auto = true, excerpt = false,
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
        if (item.kind != Kind.URL || item.deletedAt != null || repository.privacyToSend(item) != Privacy.PUBLIC) return null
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

    /**
     * Cancels the request the owner is looking at. With [requestId] a replacement approved since is left
     * alone; without it, whatever waits for the item goes.
     */
    suspend fun cancel(itemId: Long, requestId: String? = null) {
        if (requestId == null) online.dropJob(itemId) else online.dropJob(itemId, requestId)
        SendCheck.changed()
    }

    suspend fun clear() {
        online.clearJobs()
        SendCheck.changed()
    }

    /** Withdraws automatic consent and cancels everything waiting, approved or automatic. */
    suspend fun revoke() {
        settings.revokeAutomatic()
        online.clearJobs()
    }

    /**
     * Lets the request [requestId] be tried again, if it is still waiting. Read and written in one
     * transaction, so a cancellation, revoked consent or removed key in between is never undone.
     * Returns false if there is nothing to retry.
     */
    suspend fun retry(itemId: Long, requestId: String): Boolean {
        val retried: AiJob = repository.db.withWriteTransaction<AiJob?> {
            val job = online.job(itemId)?.takeIf { it.requestId == requestId } ?: return@withWriteTransaction null
            online.put(job.copy(attempts = 0, nextAttemptAt = 0, note = ""))
            job
        } ?: return false
        ProviderId.entries.find { it.name == retried.provider }?.let { settings.pause(it, null) }
        return true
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
            drop(job)
            return null
        }
        val privacy = repository.privacyToSend(item)
        if (privacy != job.privacy) {
            drop(job)
            return null
        }
        val content = if (job.auto) {
            val current = automaticContent(item)
            if (current == null || Outgoing.hash(current.first) != job.payloadHash) {
                drop(job)
                return null
            }
            current.first
        } else {
            job.payload
        }
        if (analysed(job.itemId, job.payloadHash, provider, job.model)) {
            drop(job)
            return null
        }
        val time = now()
        if (job.nextAttemptAt > time) return job.nextAttemptAt
        val cool = settings.coolUntil(provider)
        if (cool > time) return note(job, "Rate limited. Waiting.", cool)
        if (settings.mode != NetworkMode.CLOUD) return note(job, "Waiting: Protected cloud is off.")
        val credential = credentials.get(provider) ?: return note(job, "Waiting for your ${provider.label} key.")

        val estimate = estimate(content)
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
            withinBudget = meter.fits(used, provider, estimate, job.auto),
            reviewedExcerpt = job.excerpt,
        )
        // Larger than a whole day's budget: waiting for tomorrow would never help.
        if (!Budget.allows(0, 0, estimate, settings.requestBudget(provider), settings.tokenBudget(provider), job.auto)) {
            return giveUp(job, "This request is larger than the daily budget. Raise the budget or shorten the text, then retry.")
        }
        when (decision) {
            Dispatch.BLOCKED_PRIVATE, Dispatch.NEEDS_CONSENT -> {
                drop(job)
                return null
            }
            Dispatch.PAUSED -> return note(job, "Paused. ${settings.paused(provider)}")
            // The connection itself wakes the worker, so no time is set.
            Dispatch.WAIT_OFFLINE -> return note(job, if (open == Gate.METERED) "Waiting for Wi-Fi." else "Waiting for a connection.")
            Dispatch.WAIT_QUOTA -> return note(job, "$BUDGET_NOTE. Waiting until it resets.", Budget.nextDay(time))
            Dispatch.SEND -> Unit
        }
        if (job.attempts >= MAX_ATTEMPTS) return giveUp(job, "Stopped after $MAX_ATTEMPTS attempts. Retry from the item.")
        // Counted before sending: a request cut off by the process dying is not repeated for ever, and
        // its cost is already on the day's count. The checks above took time, so the job, item, privacy,
        // provider, model and consent are read again in the same write.
        val sending = job.copy(attempts = job.attempts + 1, note = "Sending…")
        val day = Budget.day(time)
        var fits = true
        // A cancellation delivered as this commits would keep the reservation for ever.
        val stillWanted = withContext(NonCancellable) {
            repository.db.withWriteTransaction {
                // Another kind of request may have taken the rest of the day since the check above.
                fits = meter.fits(meter.used(day, provider), provider, estimate, job.auto)
                val current = repository.items.get(job.itemId)
                val unchanged = online.job(job.itemId) == job && current != null && current.deletedAt == null &&
                    current.revision == job.revision && repository.privacyToSend(current) == job.privacy &&
                    settings.provider == provider && settings.model(provider) == job.model &&
                    (!job.auto || settings.consent == provider) && settings.mode == NetworkMode.CLOUD
                if (unchanged && fits) {
                    online.put(sending)
                    meter.reserve(day, provider, estimate)
                }
                unchanged
            }
        }
        // Whatever changed it also asks for another run.
        if (!stillWanted) return null
        if (!fits) return note(job, "$BUDGET_NOTE. Waiting until it resets.", Budget.nextDay(time))
        val check = SendCheck {
            repository.db.withWriteTransaction {
                val current = repository.items.get(job.itemId)
                online.job(job.itemId) == sending && current != null && current.deletedAt == null &&
                    current.revision == job.revision && repository.privacyToSend(current) == job.privacy &&
                    (!job.auto || settings.consent == provider && automaticContent(current)?.first == content) &&
                    settings.paused(provider) == null && maySend(provider, job.model, credential) && meter.stillFits(day, provider, estimate, job.auto)
            }
        }
        val outcome = transmit(check, day, provider, estimate, job.model, credential, content) {
            rewrite(sending.copy(attempts = job.attempts, note = ""))
        }
        // Nothing left the phone, so it is not an attempt. The next run decides afresh what to do.
        if (outcome is AiOutcome.Closed) return note(sending.copy(attempts = job.attempts), "Waiting for a connection.")
        if (outcome == AiOutcome.Withdrawn) return note(sending.copy(attempts = job.attempts), "", now())
        return apply(sending, provider, outcome)
    }

    /** What every request needs at the moment it starts, whatever it carries. */
    private fun maySend(provider: ProviderId, model: String, credential: Credential) =
        settings.mode == NetworkMode.CLOUD && settings.provider == provider && settings.model(provider) == model &&
            credentials.current(provider, credential) && settings.coolUntil(provider) <= now() && gate() == Gate.OPEN

    /**
     * Sends [content] under [check] and settles what was reserved for it. Cancelled before anything
     * left, as when the mode changes, the reservation is given back and [unsent] runs.
     */
    private suspend fun transmit(
        check: SendCheck, day: Long, provider: ProviderId, estimate: Long, model: String, credential: Credential,
        content: String, unsent: suspend () -> Unit = {},
    ): AiOutcome {
        val outcome = try {
            withContext(check) { providerFor(provider, model, credential).extract(content) }
        } catch (e: CancellationException) {
            if (!check.started) {
                withContext(NonCancellable) {
                    settle(day, provider, estimate, AiOutcome.Withdrawn)
                    unsent()
                }
            }
            throw e
        } catch (e: Exception) {
            AiOutcome.Rejected("The request could not be made (${e.javaClass.simpleName}).")
        }
        settle(day, provider, estimate, outcome)
        return outcome
    }

    private suspend fun apply(job: AiJob, provider: ProviderId, outcome: AiOutcome): Long? {
        // Cancelled, replaced or revoked while in flight: the reply is thrown away.
        if (online.job(job.itemId)?.requestId != job.requestId) return null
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
            AiOutcome.Withdrawn -> note(job, "", now())
        }
    }

    private suspend fun store(job: AiJob, extraction: AiExtraction): Unit = repository.db.withWriteTransaction {
        // Only the request that was sent may be finished by its reply; a replacement is left alone.
        if (online.dropJob(job.itemId, job.requestId) == 0) return@withWriteTransaction
        val item = repository.items.get(job.itemId) ?: return@withWriteTransaction
        // Checked again inside the write: anything may have changed while the request was out.
        val provider = ProviderId.entries.find { it.name == job.provider }
        val stale = item.deletedAt != null || item.revision != job.revision ||
            repository.effectivePrivacy(item) != job.privacy || provider == null || settings.provider != provider ||
            settings.model(provider) != job.model || !credentials.has(provider) || settings.mode != NetworkMode.CLOUD ||
            (job.auto && settings.consent != provider)
        if (stale) return@withWriteTransaction
        online.result(job.itemId)?.let { online.insert(PastResult(0, it.itemId, it.provider, it.model, it.auto, it.createdAt, it.json)) }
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
        if (online.job(job.itemId)?.requestId == job.requestId) online.put(job)
    }

    /** Removes this request only; a replacement approved meanwhile stays. */
    private suspend fun drop(job: AiJob) = online.dropJob(job.itemId, job.requestId)

    /** After the budget changes, requests held for the next day are looked at again. */
    suspend fun budgetChanged() = online.jobs().filter { it.note.startsWith(BUDGET_NOTE) }.forEach {
        rewrite(it.copy(nextAttemptAt = 0))
    }

    /** 30 s, doubling to 6 h, spread by half either way so retries do not arrive together. */
    fun backoff(attempt: Int): Long {
        val base = (30_000L shl (attempt - 1).coerceIn(0, 10)).coerceAtMost(6 * 3_600_000L)
        return (base * (0.5 + random())).toLong()
    }

    private suspend fun usage(provider: ProviderId): Usage = meter.used(Budget.day(now()), provider)

    /** Content, instructions and the whole output allowance: a reply may use all of it. */
    private fun estimate(content: String) =
        Outgoing.tokens(content) + ChatCompletionsProvider.PROMPT_TOKENS + ChatCompletionsProvider.MAX_OUTPUT_TOKENS

    /**
     * Replaces the reservation with what the provider reported. A call the provider refused before
     * working on it (rate limit, key, model) costs no tokens; one that may have been worked on and
     * reports nothing, such as a timeout or an unreadable reply, stays at the estimate; one that never
     * left is not counted at all.
     */
    private suspend fun settle(day: Long, provider: ProviderId, estimate: Long, outcome: AiOutcome) {
        val reported = when (outcome) {
            is AiOutcome.Success -> outcome.usage
            is AiOutcome.Rejected -> outcome.usage
            else -> null
        }?.takeIf { it.inputTokens + it.outputTokens > 0 }
        val spent = when (outcome) {
            is AiOutcome.Closed, is AiOutcome.RateLimited, AiOutcome.AuthFailed, is AiOutcome.ModelUnavailable,
            AiOutcome.Withdrawn,
            -> AiUsage(0, 0)
            else -> reported ?: AiUsage(estimate, 0)
        }
        meter.settle(day, provider, estimate, spent, sent = outcome !is AiOutcome.Closed && outcome != AiOutcome.Withdrawn)
    }

    /**
     * Sends one synthetic sentence, never anything from the library. It spends the same quota as real
     * requests, so the same budget and cooldown apply.
     */
    suspend fun test(): String = running.withLock { testLocked() }

    private suspend fun testLocked(): String {
        val provider = settings.provider
        if (settings.mode != NetworkMode.CLOUD) return "Choose Protected cloud to test the connection."
        val credential = credentials.get(provider) ?: return "Save your key first."
        val time = now()
        if (settings.coolUntil(provider) > time) return "The provider asked TuckCue to wait. Try again later."
        val estimate = estimate(SYNTHETIC)
        val day = Budget.day(time)
        val allowed = withContext(NonCancellable) {
            repository.db.withWriteTransaction {
                meter.fits(usage(provider), provider, estimate, automatic = false).also { if (it) meter.reserve(day, provider, estimate) }
            }
        }
        if (!allowed) return "$BUDGET_NOTE. Raise the daily budget or try tomorrow."
        val model = settings.model(provider)
        val check = SendCheck {
            repository.db.withWriteTransaction {
                maySend(provider, model, credential) && meter.stillFits(day, provider, estimate, automatic = false)
            }
        }
        val outcome = transmit(check, day, provider, estimate, model, credential, SYNTHETIC)
        return when (outcome) {
            is AiOutcome.Success -> {
                settings.pause(provider, null)
                "Connection works. The synthetic test was read correctly."
            }
            is AiOutcome.RateLimited -> {
                settings.cool(provider, outcome.retryAtMillis ?: (now() + backoff(1)))
                "The provider is rate limiting. The key was accepted."
            }
            AiOutcome.AuthFailed -> "The key or account ID was rejected.".also { settings.pause(provider, it) }
            is AiOutcome.ModelUnavailable -> outcome.reason.also { settings.pause(provider, it) }
            is AiOutcome.Retryable -> outcome.reason
            is AiOutcome.Rejected -> "Reached the provider, but its reply was not usable: ${outcome.reason}"
            is AiOutcome.Closed -> if (outcome.gate == Gate.METERED) "Waiting for Wi-Fi." else "No connection."
            AiOutcome.Withdrawn -> "Settings changed, so nothing was sent. Try again."
        }
    }

    private fun newId() = java.util.UUID.randomUUID().toString()

    companion object {
        const val MAX_ATTEMPTS = 5
        const val NEVER = Long.MAX_VALUE
        const val AUTOMATIC_DELAY = 60_000L
        private const val BUDGET_NOTE = "Today's budget is used"
        const val SYNTHETIC = "Synthetic test: buy a notebook on 5 January 2027 for ₹40."
    }
}
