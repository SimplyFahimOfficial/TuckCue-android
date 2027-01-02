package dev.tuckcue.app.analysis

import androidx.room3.withWriteTransaction
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.extract.Payload
import dev.tuckcue.app.extract.mediaFiles
import dev.tuckcue.app.extract.payload
import dev.tuckcue.app.network.Credential
import dev.tuckcue.app.network.Credentials
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.network.OnlineSettings
import dev.tuckcue.app.network.SendCheck
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.policy.UsageMeter
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.MediaJob
import dev.tuckcue.app.storage.MediaTask
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.syncTranscript
import dev.tuckcue.app.storage.transcript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.random.Random

/** What the review screen shows: exactly the bytes that would be sent, and to whom. */
class MediaPreview(
    val file: MediaFile,
    val selection: Selection,
    val task: MediaTask,
    val provider: ProviderId,
    val model: String,
    val payload: Payload,
    val private: Boolean,
    /** Seconds this would take from the audio budget, all parts together; 0 for a picture. */
    val billedSeconds: Long,
    /** Seconds of today's audio budget not yet used. */
    val secondsLeft: Long,
) {
    /** Requests this approval covers. */
    val parts get() = payload.ends.size.coerceAtLeast(1)
}

/**
 * Approved requests to read a recording or a picture, with [AiQueue]'s rules: a request exists only
 * because the owner approved those bytes, every write names its random id, and everything is checked
 * again immediately before sending and before a reply is kept. There is no automatic media request.
 */
class MediaQueue(
    private val repository: Repository,
    private val settings: OnlineSettings,
    private val credentials: Credentials,
    private val gate: () -> Gate,
    private val clientFor: (ProviderId, Credential) -> MediaClient,
    /** Where the sound of a video is separated, for a moment. */
    private val tmp: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Random::nextDouble,
) {
    private val knowledge = repository.knowledge
    private val meter = UsageMeter(repository, settings)
    private val running = Mutex()

    fun task(selection: Selection) =
        if (selection.part == Part.AUDIO || selection.part == Part.TRACK) MediaTask.TRANSCRIBE else MediaTask.VISION

    /** Null when the selected provider is not offered for this task. TuckCue never switches by itself. */
    fun model(task: MediaTask, provider: ProviderId): String? = when (task) {
        MediaTask.TRANSCRIBE -> MediaModels.transcription(provider)
        MediaTask.VISION -> MediaModels.VISION.takeIf { provider == ProviderId.CLOUDFLARE }
    }

    /** Prepares what would be sent, on the phone. Throws [MediaProblem] with a reason to show. */
    suspend fun preview(itemId: Long, selection: Selection): MediaPreview {
        val item = sendable(itemId) ?: throw MediaProblem("This item cannot be sent.")
        val file = file(item, selection) ?: throw MediaProblem("That file is no longer there.")
        val provider = settings.provider
        val task = task(selection)
        val model = model(task, provider) ?: throw MediaProblem(VISION_PROVIDER)
        val built = build(file, selection, provider)
        val used = ProviderId.entries.sumOf { meter.used(Budget.day(now()), it).audioSeconds }
        return MediaPreview(
            file, selection, task, provider, model, built,
            repository.privacyToSend(item) == Privacy.PRIVATE,
            if (built.ends.isEmpty()) billed(task, provider, built) else AudioParts.seconds(provider, built.ends).sum(),
            (audioLimit() - used).coerceAtLeast(0),
        )
    }

    /**
     * Queues exactly what [preview] showed, identified by [hash]. For a private item [reviewed] must be
     * true. Replaces any earlier request for the item. Returns why it was not queued, or null.
     */
    suspend fun approve(itemId: Long, selection: Selection, hash: String, reviewed: Boolean): String? {
        if (settings.mode != NetworkMode.CLOUD) return "Turn on Protected cloud in Intelligence settings first."
        val provider = settings.provider
        val task = task(selection)
        val model = model(task, provider) ?: return VISION_PROVIDER
        if (!credentials.has(provider)) return "Add your ${provider.label} key in Intelligence settings first."
        val shown = sendable(itemId)?.let { file(it, selection) } ?: return "That file is no longer there."
        val built = try { build(shown, selection, provider) } catch (e: MediaProblem) { return e.message }
        if (built.hash != hash) return "The content changed. Check it again before sending."
        // Parts are sent one at a time, over later days if need be, so only the longest must fit a day.
        val seconds = if (built.ends.isEmpty()) billed(task, provider, built) else AudioParts.seconds(provider, built.ends).max()
        return repository.db.withWriteTransaction {
            val item = sendable(itemId) ?: return@withWriteTransaction "This item cannot be sent."
            val privacy = repository.privacyToSend(item)
            when {
                file(item, selection)?.file != shown.file -> "That file is no longer there."
                settings.mode != NetworkMode.CLOUD || settings.provider != provider -> "Settings changed. Review it again."
                privacy == Privacy.PRIVATE && !reviewed -> "Confirm that you have checked what will be sent."
                seconds > audioLimit() -> (if (built.ends.isEmpty()) "This is" else "One part is") +
                    " longer than the daily audio budget of ${settings.audioMinutes} minutes."
                else -> {
                    knowledge.put(
                        MediaJob(
                            itemId, UUID.randomUUID().toString(), task, provider.name, model, item.revision, privacy,
                            shown.file, selection.copy(ends = built.ends, done = 0).encode(), hash, createdAt = now(),
                        ),
                    )
                    null
                }
            }
        }
    }

    suspend fun cancel(itemId: Long, requestId: String) {
        knowledge.dropMediaJob(itemId, requestId)
        SendCheck.changed()
    }

    suspend fun clear() {
        knowledge.clearMediaJobs()
        SendCheck.changed()
    }

    /** Holds [requestId] until [retry]. The parts already transcribed are kept. */
    suspend fun pause(itemId: Long, requestId: String) {
        repository.withdrawing {
            knowledge.mediaJob(itemId)?.takeIf { it.requestId == requestId }?.let {
                knowledge.put(it.copy(note = PAUSED, nextAttemptAt = AiQueue.NEVER))
            }
        }
    }

    /** Lets [requestId] be tried again if it is still waiting. */
    suspend fun retry(itemId: Long, requestId: String): Boolean {
        val retried: MediaJob = repository.db.withWriteTransaction<MediaJob?> {
            val job = knowledge.mediaJob(itemId)?.takeIf { it.requestId == requestId } ?: return@withWriteTransaction null
            knowledge.put(job.copy(attempts = 0, nextAttemptAt = 0, note = ""))
            job
        } ?: return false
        ProviderId.entries.find { it.name == retried.provider }?.let { settings.pause(it, null) }
        return true
    }

    /** After the budget changes, requests held for the next day are looked at again. */
    suspend fun budgetChanged() = knowledge.mediaJobs().filter { it.note.startsWith(BUDGET_NOTE) }.forEach {
        rewrite(it.copy(nextAttemptAt = 0))
    }

    /** Sends what is due. Returns when to run again, or null if nothing is waiting on time. */
    suspend fun run(): Long? = running.withLock {
        var next: Long? = null
        for (queued in knowledge.mediaJobs()) {
            // Read again: it may have been cancelled or replaced while an earlier one was in flight.
            val job = knowledge.mediaJob(queued.itemId) ?: continue
            val later = dispatch(job) ?: continue
            next = minOf(next ?: later, later)
        }
        next
    }

    private suspend fun dispatch(job: MediaJob): Long? {
        if (job.nextAttemptAt == AiQueue.NEVER) return null
        val current = current(job) ?: run {
            // What was approved no longer exists: cancel rather than send something else.
            drop(job)
            return null
        }
        val (item, provider, selection, file) = current
        val time = now()
        if (job.nextAttemptAt > time) return job.nextAttemptAt
        val cool = settings.coolUntil(provider)
        if (cool > time) return note(job, "Rate limited. Waiting.", cool)
        if (settings.mode != NetworkMode.CLOUD) return note(job, "Waiting: Protected cloud is off.")
        val credential = credentials.get(provider) ?: return note(job, "Waiting for your ${provider.label} key.")
        val open = gate()
        if (open != Gate.OPEN) return note(job, if (open == Gate.METERED) "Waiting for Wi-Fi." else "Waiting for a connection.")
        settings.paused(provider)?.let { return note(job, "Paused. $it") }
        if (job.attempts >= MAX_ATTEMPTS) return giveUp(job, "Stopped after $MAX_ATTEMPTS attempts. Retry from the item.")

        val content = try {
            build(file, selection, provider)
        } catch (e: MediaProblem) {
            return giveUp(job, e.message.orEmpty())
        }
        if (content.hash != approvedHash(job, selection)) {
            // Part of a recording is already transcribed, so the rest does not vanish without a word.
            if (selection.ends.isNotEmpty()) return giveUp(job, "This part differs from what you approved, so it was not sent.")
            drop(job)
            return null
        }
        val seconds = billed(job.task, provider, content)
        val estimate = if (job.task == MediaTask.VISION) MediaModels.VISION_ESTIMATE else 0
        // Larger than a whole day's budget: waiting for tomorrow would never help.
        if (seconds > audioLimit() || !Budget.allows(0, 0, estimate, settings.requestBudget(provider), settings.tokenBudget(provider), false)) {
            return giveUp(job, "This request is larger than the daily budget. Raise the budget, then retry.")
        }
        val decision = Policy.decide(
            item.copy(privacy = job.privacy), provider.name,
            Consent(provider.name, approved = setOf(job.itemId to job.revision)),
            online = true, paused = false, withinBudget = fits(provider, estimate, seconds),
            // A private item's job can only come from the review screen with its box ticked.
            reviewedExcerpt = job.privacy == Privacy.PRIVATE,
        )
        when (decision) {
            Dispatch.WAIT_QUOTA -> return note(job, "$BUDGET_NOTE. Waiting until it resets.", Budget.nextDay(time))
            Dispatch.SEND -> Unit
            else -> {
                drop(job)
                return null
            }
        }
        // Counted before sending, so a request cut off by the process dying is not repeated for ever.
        // Preparing the bytes took time, so everything is read again in the same write.
        val sending = job.copy(attempts = job.attempts + 1, note = "Sending…")
        val day = Budget.day(time)
        var fits = true
        // A cancellation delivered as this commits would keep the reservation for ever.
        val stillWanted = withContext(NonCancellable) {
            repository.db.withWriteTransaction {
                // Another kind of request may have taken the rest of the day since the check above.
                fits = fits(provider, estimate, seconds)
                val unchanged = knowledge.mediaJob(job.itemId) == job && current(job) != null &&
                    settings.mode == NetworkMode.CLOUD && credentials.has(provider) && settings.paused(provider) == null
                if (unchanged && fits) {
                    knowledge.put(sending)
                    meter.reserve(day, provider, estimate, seconds)
                }
                unchanged
            }
        }
        if (!stillWanted) return null
        if (!fits) return note(job, "$BUDGET_NOTE. Waiting until it resets.", Budget.nextDay(time))
        // The bytes are fixed (their hash was checked above); what may have changed is everything about them.
        val check = SendCheck {
            repository.db.withWriteTransaction {
                knowledge.mediaJob(job.itemId) == sending && current(job) != null && settings.mode == NetworkMode.CLOUD &&
                    credentials.current(provider, credential) && settings.paused(provider) == null &&
                    settings.coolUntil(provider) <= now() && gate() == Gate.OPEN && stillFits(day, provider, estimate, seconds)
            }
        }
        val outcome = try {
            withContext(check) {
                val client = clientFor(provider, credential)
                if (job.task == MediaTask.TRANSCRIBE) client.transcribe(content.bytes, content.extension) else client.see(content.bytes)
            }
        } catch (e: CancellationException) {
            // Stopped before anything left, as when the mode changes: give back what was set aside.
            if (!check.started) {
                withContext(NonCancellable) {
                    settle(day, provider, estimate, seconds, MediaOutcome.Failed(AiOutcome.Withdrawn))
                    rewrite(sending.copy(attempts = job.attempts, note = ""))
                }
            }
            throw e
        } catch (e: Exception) {
            MediaOutcome.Failed(AiOutcome.Rejected("The request could not be made (${e.javaClass.simpleName})."))
        }
        settle(day, provider, estimate, seconds, outcome)
        if (outcome is MediaOutcome.Failed && outcome.why is AiOutcome.Closed) {
            return note(sending.copy(attempts = job.attempts), "Waiting for a connection.")
        }
        // Nothing left the phone, so it is not an attempt. The next run decides afresh what to do.
        if (outcome is MediaOutcome.Failed && outcome.why == AiOutcome.Withdrawn) {
            return note(sending.copy(attempts = job.attempts), "", now())
        }
        return apply(sending, provider, outcome)
    }

    private data class Current(val item: Item, val provider: ProviderId, val selection: Selection, val file: MediaFile)

    /** The job's item, provider and file, only if all of them are still what was approved. */
    private suspend fun current(job: MediaJob): Current? {
        val provider = ProviderId.entries.find { it.name == job.provider } ?: return null
        val selection = Selection.parse(job.selection) ?: return null
        val item = sendable(job.itemId) ?: return null
        if (item.revision != job.revision || repository.privacyToSend(item) != job.privacy) return null
        if (provider != settings.provider || task(selection) != job.task || model(job.task, provider) != job.model) return null
        val file = file(item, selection)?.takeIf { it.file == job.file } ?: return null
        return Current(item, provider, selection, file)
    }

    /** The hash the owner approved for what is next to be sent. */
    private fun approvedHash(job: MediaJob, selection: Selection) =
        if (selection.ends.isEmpty()) job.payloadHash else job.payloadHash.split(',').getOrNull(selection.done)

    private suspend fun apply(job: MediaJob, provider: ProviderId, outcome: MediaOutcome): Long? {
        // Cancelled, replaced or revoked while in flight: the reply is thrown away.
        val stored = knowledge.mediaJob(job.itemId)?.takeIf { it.requestId == job.requestId } ?: return null
        if (outcome !is MediaOutcome.Failed) return store(job, provider, outcome)
        // Paused while in flight: a failure must not set it going again.
        if (stored.nextAttemptAt == AiQueue.NEVER) return null
        return when (val why = outcome.why) {
            is AiOutcome.RateLimited -> {
                val at = (why.retryAtMillis ?: (now() + backoff(job.attempts))) + (random() * 5_000).toLong()
                settings.cool(provider, at)
                // Waiting out a stated limit is not a failed attempt.
                val counted = if (why.retryAtMillis != null) job.attempts - 1 else job.attempts
                if (counted >= MAX_ATTEMPTS) giveUp(job, "Still rate limited. Retry from the item.")
                else note(job.copy(attempts = counted), "Rate limited. Waiting.", at)
            }
            AiOutcome.AuthFailed -> {
                settings.pause(provider, "The key or account ID was rejected.")
                note(job.copy(attempts = 0), "Paused. The key or account ID was rejected.")
            }
            // Only this model is affected, so text analysis is not paused with it.
            is AiOutcome.ModelUnavailable -> giveUp(job, why.reason)
            is AiOutcome.Retryable ->
                if (job.attempts >= MAX_ATTEMPTS) giveUp(job, "${why.reason}. Retry from the item.")
                else note(job, "${why.reason}. Will retry.", now() + backoff(job.attempts))
            is AiOutcome.Rejected -> giveUp(job, "Failed: ${why.reason}")
            is AiOutcome.Closed -> note(job, "Waiting for a connection.")
            AiOutcome.Withdrawn -> note(job, "", now())
            is AiOutcome.Success -> null
        }
    }

    /** Returns when the next part is due, or null if nothing of this request is left to send. */
    private suspend fun store(job: MediaJob, provider: ProviderId, outcome: MediaOutcome): Long? {
        // The bytes are made again, so a reply is never attached to content that changed meanwhile.
        val before = current(job)
        val unchanged = before != null && try {
            build(before.file, before.selection, provider).hash == approvedHash(job, before.selection)
        } catch (e: MediaProblem) {
            false
        }
        if (!unchanged) {
            drop(job)
            return null
        }
        // A silent part of a long recording is not a failure.
        if (outcome is MediaOutcome.Heard && outcome.transcript.lines.isEmpty() && before.selection.ends.isEmpty()) {
            return giveUp(job, "No speech was found. Nothing was saved.")
        }
        return repository.db.withWriteTransaction<Long?> {
            val current = current(job) ?: run {
                drop(job)
                return@withWriteTransaction null
            }
            // Only the request that was sent may be finished by its reply; a replacement is left alone.
            val stored = knowledge.mediaJob(job.itemId)?.takeIf { it.requestId == job.requestId }
                ?: return@withWriteTransaction null
            if (!credentials.has(provider) || settings.mode != NetworkMode.CLOUD) {
                drop(job)
                return@withWriteTransaction null
            }
            val selection = current.selection
            val source = "${provider.label} · ${job.model.substringAfterLast('/')}"
            when (outcome) {
                is MediaOutcome.Heard -> storeTranscript(job.itemId, selection, outcome.transcript, source)
                is MediaOutcome.Seen -> storeSight(job.itemId, selection, outcome.sight, source)
                is MediaOutcome.Failed -> Unit
            }
            if (selection.done + 1 >= selection.ends.size) {
                if (selection.ends.isNotEmpty() && repository.transcript(job.itemId, selection.attachmentId).isEmpty()) {
                    giveUp(job, "No speech was found in any part. Nothing was saved.")
                } else {
                    drop(job)
                    null
                }
            } else {
                // Progress is saved with the words, so a process that dies resumes at the next part.
                val paused = stored.nextAttemptAt == AiQueue.NEVER
                knowledge.put(
                    stored.copy(
                        selection = selection.copy(done = selection.done + 1).encode(), attempts = 0,
                        nextAttemptAt = if (paused) AiQueue.NEVER else 0, note = if (paused) PAUSED else "",
                    ),
                )
                now().takeUnless { paused }
            }
        }
    }

    /**
     * Replaces the earlier transcript of the file, or of the stretch one part owns, keeping every line
     * the owner corrected.
     */
    private suspend fun storeTranscript(itemId: Long, selection: Selection, transcript: Transcript, source: String) {
        val ends = selection.ends
        val whole = ends.isEmpty()
        val last = whole || selection.done == ends.lastIndex
        val start = if (whole) 0 else AudioParts.start(ends, selection.done)
        val end = if (last) Long.MAX_VALUE else ends[selection.done]
        val offset = if (whole) 0 else AudioParts.from(ends, selection.done)
        val earlier = knowledge.segments(itemId)
            .filter { it.kind == SegmentKind.TRANSCRIPT && it.attachmentId == selection.attachmentId }
        val (kept, replaced) = earlier.filter { whole || (it.startMs ?: 0) in start until end }.partition { it.edited }
        replaced.forEach { knowledge.dropSegment(it.id) }
        val before = earlier.filter { (it.startMs ?: 0) < start }.sortedBy { it.startMs }.takeLast(5).joinToString(" ") { it.text }
        val lines = AudioParts.stitch(
            before, transcript.lines.map { it.copy(startMs = it.startMs + offset, endMs = it.endMs + offset) }, start,
        )
        val time = now()
        // Lines of an unfinished transcript are marked, so reading the item again does not call it complete.
        val from = source + (if (transcript.partial) PARTIAL_SOURCE else "") + (if (last) "" else UNFINISHED_SOURCE)
        knowledge.insertSegments(
            lines.filterNot { line ->
                kept.any { line.startMs < (it.endMs ?: 0) && (it.startMs ?: 0) < line.endMs }
            }.map {
                ContentSegment(
                    itemId = itemId, attachmentId = selection.attachmentId, kind = SegmentKind.TRANSCRIPT,
                    startMs = it.startMs, endMs = it.endMs, text = it.text, source = from, uncertain = it.uncertain,
                    createdAt = time,
                )
            },
        )
        val all = knowledge.segments(itemId)
            .filter { it.kind == SegmentKind.TRANSCRIPT && it.attachmentId == selection.attachmentId }
        if (last && !whole) {
            all.filter { it.source.endsWith(UNFINISHED_SOURCE) }
                .forEach { knowledge.update(it.copy(source = it.source.removeSuffix(UNFINISHED_SOURCE))) }
        }
        val note = when {
            !last -> "Only ${selection.done + 1} of ${ends.size} parts are transcribed."
            // Any part of this run with an unusable reply leaves the whole transcript partial.
            transcript.partial || !whole && all.any { !it.edited && it.source.contains(PARTIAL_SOURCE) } -> PARTIAL
            else -> ""
        }
        repository.syncTranscript(itemId, selection.attachmentId, note)
    }

    /** Suggestions only: nothing here creates an item, a task or a record. */
    private suspend fun storeSight(itemId: Long, selection: Selection, sight: Sight, source: String) {
        val region = selection.region?.toString()
        knowledge.segments(itemId).filter {
            !it.edited && it.kind == SegmentKind.VISION && it.attachmentId == selection.attachmentId &&
                it.startMs == selection.atMs && it.region == region
        }.forEach { knowledge.dropSegment(it.id) }
        val lines = listOfNotNull(
            sight.description.takeIf { it.isNotEmpty() }?.let { "Description: $it" to sight.uncertain },
            sight.visibleText.takeIf { it.isNotEmpty() }?.let { "Visible text: $it" to sight.uncertain },
            sight.objects.takeIf { it.isNotEmpty() }?.let { "Objects: ${it.joinToString()}" to sight.uncertain },
        ) + sight.candidates.map {
            "Possible ${it.type}: ${it.name} (confidence ${(it.confidence * 100).toInt()}%)" to (sight.uncertain || it.confidence < 0.8)
        }
        val time = now()
        knowledge.insertSegments(
            lines.map { (text, unsure) ->
                ContentSegment(
                    itemId = itemId, attachmentId = selection.attachmentId, kind = SegmentKind.VISION, startMs = selection.atMs,
                    region = region, text = text, source = source, uncertain = unsure, createdAt = time,
                )
            },
        )
        repository.refreshIndex(itemId)
    }

    private suspend fun sendable(itemId: Long): Item? =
        repository.items.get(itemId)?.takeIf { it.deletedAt == null && it.captureStatus == CaptureStatus.SAVED }

    private suspend fun file(item: Item, selection: Selection): MediaFile? =
        repository.mediaFiles(item).find { it.attachmentId == selection.attachmentId }

    private suspend fun build(file: MediaFile, selection: Selection, provider: ProviderId): Payload = withContext(Dispatchers.IO) {
        try {
            payload(repository.attachments, file, selection, provider, tmp)
        } catch (e: MediaProblem) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw MediaProblem("The file could not be read (${e.javaClass.simpleName}).")
        } catch (e: OutOfMemoryError) {
            throw MediaProblem("There is not enough memory to prepare this file.")
        }
    }

    private fun billed(task: MediaTask, provider: ProviderId, content: Payload) =
        if (task == MediaTask.TRANSCRIBE) MediaModels.billedSeconds(provider, content.durationMs) else 0

    /** The owner's daily minutes, across providers. */
    private fun audioLimit() = settings.audioMinutes * 60L

    private suspend fun fits(provider: ProviderId, estimate: Long, seconds: Long): Boolean {
        val day = Budget.day(now())
        val used = meter.used(day, provider)
        if (!meter.fits(used, provider, estimate, automatic = false)) return false
        if (seconds == 0L) return true
        val sent = ProviderId.entries.sumOf { meter.used(day, it).audioSeconds }
        // Groq's free plan also stops at 7,200 audio seconds a day.
        return sent + seconds <= audioLimit() && (provider != ProviderId.GROQ || used.audioSeconds + seconds <= 7_200)
    }

    /** [fits] for a request already counted: the budget may have been lowered since. */
    private suspend fun stillFits(day: Long, provider: ProviderId, estimate: Long, seconds: Long): Boolean {
        if (!meter.stillFits(day, provider, estimate, automatic = false)) return false
        if (seconds == 0L) return true
        return ProviderId.entries.sumOf { meter.used(day, it).audioSeconds } <= audioLimit() &&
            (provider != ProviderId.GROQ || meter.used(day, provider).audioSeconds <= 7_200)
    }

    /** As [AiQueue] settles; audio seconds are given back when the provider refused before working. */
    private suspend fun settle(day: Long, provider: ProviderId, estimate: Long, seconds: Long, outcome: MediaOutcome) {
        val why = (outcome as? MediaOutcome.Failed)?.why
        val unsent = why is AiOutcome.Closed || why == AiOutcome.Withdrawn
        val refused = unsent || why is AiOutcome.RateLimited || why == AiOutcome.AuthFailed || why is AiOutcome.ModelUnavailable
        val reported = when {
            outcome is MediaOutcome.Seen -> outcome.usage
            why is AiOutcome.Rejected -> why.usage
            else -> null
        }?.takeIf { it.inputTokens + it.outputTokens > 0 }
        val spent = if (refused) AiUsage(0, 0) else reported ?: AiUsage(estimate, 0)
        meter.settle(
            day, provider, estimate, spent, sent = !unsent, audioSeconds = seconds, processed = !refused,
        )
    }

    private suspend fun note(job: MediaJob, note: String, at: Long = 0): Long? {
        rewrite(job.copy(note = note, nextAttemptAt = at))
        return at.takeIf { it > 0 }
    }

    private suspend fun giveUp(job: MediaJob, note: String): Long? {
        rewrite(job.copy(note = note, nextAttemptAt = AiQueue.NEVER))
        return null
    }

    /** Updates a job only while it is still the one that was read and is not held: cancelled and paused stay so. */
    private suspend fun rewrite(job: MediaJob) = repository.db.withWriteTransaction {
        val stored = knowledge.mediaJob(job.itemId)
        if (stored?.requestId == job.requestId && stored.nextAttemptAt != AiQueue.NEVER) knowledge.put(job)
    }

    private suspend fun drop(job: MediaJob) {
        knowledge.dropMediaJob(job.itemId, job.requestId)
    }

    private fun backoff(attempt: Int): Long {
        val base = (30_000L shl (attempt - 1).coerceIn(0, 10)).coerceAtMost(6 * 3_600_000L)
        return (base * (0.5 + random())).toLong()
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        const val PAUSED = "Paused by you."
        const val VISION_PROVIDER = "Reading pictures in the cloud works with Cloudflare Workers AI only. " +
            "Choose it in Intelligence settings, or read the text on this phone."
        const val PARTIAL = "The transcript is partial: some of the reply could not be used."
        /** Ends the source of a partial transcript's lines, which is all that outlives "Read again". */
        const val PARTIAL_SOURCE = " · partial"
        const val UNFINISHED_SOURCE = " · unfinished"
        const val UNFINISHED = "Only part of this recording is transcribed."
        private const val BUDGET_NOTE = "Today's budget is used"
    }
}
