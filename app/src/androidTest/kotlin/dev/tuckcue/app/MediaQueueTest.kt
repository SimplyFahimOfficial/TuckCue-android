package dev.tuckcue.app

import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.putReading
import dev.tuckcue.app.storage.deleteSegment
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.analysis.AnalysisPipeline
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.MediaQueue
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Region
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.network.Connection
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.editSegment
import dev.tuckcue.app.storage.transcript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private val AUDIO = Selection(0, Part.AUDIO)

private fun heard(vararg lines: String): HttpReply {
    val segments = JSONArray()
    lines.forEachIndexed { i, line -> segments.put(JSONObject().put("start", i * 2).put("end", i * 2 + 2).put("text", line)) }
    return HttpReply(200, JSONObject().put("text", lines.joinToString(" ")).put("duration", 12).put("segments", segments).toString())
}

/** Approval, privacy, cancellation, replacement, stale replies, budget and restarts, against a fake provider. */
@RunWith(AndroidJUnit4::class)
class MediaQueueTest {
    private fun test(block: suspend OnlineFixture.() -> Unit): Unit = runBlocking {
        OnlineFixture().use {
            it.cloud()
            it.block()
        }
    }

    private suspend fun OnlineFixture.recording(privacy: Privacy = Privacy.PREVIEW): Item =
        repository.media(wav(12), Kind.AUDIO, "audio/wav", privacy = privacy)

    private suspend fun OnlineFixture.approve(item: Item, selection: Selection = AUDIO, reviewed: Boolean = false): String? {
        val hash = online.media.preview(item.id, selection).payload.hash
        return online.media.approve(item.id, selection, hash, reviewed)
    }

    private suspend fun OnlineFixture.mediaJob(id: Long) = repository.knowledge.mediaJob(id)

    private suspend fun OnlineFixture.segments(id: Long) = repository.knowledge.segments(id)

    private suspend fun OnlineFixture.usage() = repository.online.usage(Budget.day(time), settings.provider.name)

    @Test
    fun nothingIsSentWithoutApprovalAndAnApprovedRecordingIsSentOnce() = test {
        val item = recording()
        online.run()
        assertTrue(transport.uploads.isEmpty())
        assertNull(approve(item))
        transport.mediaReplies += heard("buy quokkaline tomorrow", "and milk")
        online.run()
        online.run()
        assertEquals(1, transport.uploads.size)
        assertNull(mediaJob(item.id))
        assertEquals(listOf(0L, 2_000L), segments(item.id).map { it.startMs })
        assertEquals("buy quokkaline tomorrow\nand milk", item(item.id).extractedText)
        assertEquals(listOf(item.title), titles("quokkaline"))
        assertEquals(12L, usage()!!.audioSeconds)
        assertEquals(1, usage()!!.requests)
    }

    @Test
    fun aPrivateRecordingNeedsItsBoxTicked() = test {
        val item = recording(Privacy.PRIVATE)
        assertNotNull(approve(item))
        assertNull(mediaJob(item.id))
        assertNull(approve(item, reviewed = true))
        transport.mediaReplies += heard("words")
        online.run()
        assertEquals(1, transport.uploads.size)
    }

    @Test
    fun aChangeOfPrivacyOrContentAfterApprovalSendsNothing() = test {
        val changes: List<suspend (Item) -> Unit> = listOf(
            { setPrivacy(it.id, Privacy.PRIVATE) },
            { repository.edit(it.id, 2) { item -> item.copy(title = "renamed") } },
            { repository.trash(it.id, 2) },
            { settings.provider = ProviderId.CLOUDFLARE },
            // A job written around the repository is still checked before sending.
            { repository.items.update(item(it.id).copy(privacy = Privacy.PRIVATE)) },
        )
        for (change in changes) {
            settings.provider = ProviderId.GROQ
            val item = recording()
            assertNull(approve(item))
            change(item)
            online.run()
            assertNull(mediaJob(item.id))
        }
        assertTrue(transport.uploads.isEmpty())
    }

    @Test
    fun aReplyThatNoLongerAppliesIsThrownAway() = test {
        val changes: List<suspend (Item) -> Unit> = listOf(
            { online.media.cancel(it.id, mediaJob(it.id)!!.requestId) },
            { setPrivacy(it.id, Privacy.PRIVATE) },
            { repository.edit(it.id, 2) { item -> item.copy(title = "renamed") } },
            { repository.trash(it.id, 2) },
            { settings.mode = NetworkMode.LOCAL },
            { credentials.remove(ProviderId.GROQ) },
        )
        for (change in changes) {
            cloud()
            val item = recording()
            assertNull(approve(item))
            transport.mediaReplies += heard("stale words")
            transport.during = { change(item) }
            online.run()
            transport.during = {}
            assertTrue(segments(item.id).isEmpty())
            assertEquals("", item(item.id).extractedText)
        }
        assertEquals(changes.size, transport.uploads.size)
    }

    @Test
    fun aReplacementApprovedInFlightKeepsItsOwnReply() = test {
        val item = recording()
        assertNull(approve(item))
        val first = mediaJob(item.id)!!.requestId
        transport.mediaReplies += heard("from the first")
        transport.during = { assertNull(approve(item)) }
        online.run()
        transport.during = {}
        assertTrue(segments(item.id).isEmpty())
        assertNotEquals(first, mediaJob(item.id)!!.requestId)
        transport.mediaReplies += heard("from the second")
        online.run()
        assertEquals("from the second", repository.transcript(item.id, 0))
    }

    @Test
    fun theDailyAudioBudgetHoldsAndRefusesWhatCanNeverFit() = test {
        val item = recording()
        settings.audioMinutes = 0
        assertNotNull(approve(item))
        settings.audioMinutes = 1
        online.media.run()
        assertNull(approve(item))
        repository.online.put(dev.tuckcue.app.storage.Usage(Budget.day(time), "CLOUDFLARE", audioSeconds = 55))
        online.run()
        assertTrue(transport.uploads.isEmpty())
        assertTrue(mediaJob(item.id)!!.note.startsWith("Today's budget"))
        settings.audioMinutes = 2
        online.media.budgetChanged()
        transport.mediaReplies += heard("fits now")
        online.run()
        assertEquals(1, transport.uploads.size)
    }

    @Test
    fun anInterruptedRequestIsCountedAndNotRepeatedForEver() = test {
        val item = recording()
        assertNull(approve(item))
        // The process going away in the middle of a send.
        transport.during = { throw CancellationException("process stopped") }
        repeat(MediaQueue.MAX_ATTEMPTS) { attempt ->
            restart()
            runCatching { online.media.run() }
            assertEquals(attempt + 1, mediaJob(item.id)!!.attempts)
        }
        restart()
        online.media.run()
        assertEquals(MediaQueue.MAX_ATTEMPTS, transport.uploads.size)
        assertEquals(AiQueue.NEVER, mediaJob(item.id)!!.nextAttemptAt)
        assertEquals(12L * MediaQueue.MAX_ATTEMPTS, usage()!!.audioSeconds)
    }

    @Test
    fun aRateLimitWaitsWithoutSpendingTheAudioAllowance() = test {
        val item = recording()
        assertNull(approve(item))
        transport.mediaReplies += HttpReply(429, "", 60)
        online.run()
        val job = mediaJob(item.id)!!
        assertEquals(0, job.attempts)
        assertTrue(job.nextAttemptAt >= time + 60_000)
        assertEquals(0L, usage()!!.audioSeconds)
        online.run()
        assertEquals(1, transport.uploads.size)
        time = job.nextAttemptAt + 1
        transport.mediaReplies += heard("later")
        online.run()
        assertEquals("later", repository.transcript(item.id, 0))
    }

    @Test
    fun aRejectedKeyPausesAndSilenceIsReported() = test {
        val item = recording()
        assertNull(approve(item))
        transport.mediaReplies += HttpReply(401, "")
        online.run()
        online.run()
        assertEquals(1, transport.uploads.size)
        assertNotNull(settings.paused(ProviderId.GROQ))
        assertTrue(mediaJob(item.id)!!.note.startsWith("Paused"))

        assertTrue(online.media.retry(item.id, mediaJob(item.id)!!.requestId))
        transport.mediaReplies += heard()
        online.run()
        assertEquals("No speech was found. Nothing was saved.", mediaJob(item.id)!!.note)
        assertTrue(segments(item.id).isEmpty())
    }

    @Test
    fun withdrawingPermissionClearsWaitingMedia() = test {
        val withdrawals: List<suspend () -> Unit> = listOf(
            { online.revoke() },
            { online.setMode(NetworkMode.LOCAL) },
            { online.removeCredentials(ProviderId.GROQ) },
            { online.clearPending() },
        )
        for (withdraw in withdrawals) {
            cloud()
            val item = recording()
            assertNull(approve(item))
            withdraw()
            assertNull(mediaJob(item.id))
        }
        assertTrue(transport.uploads.isEmpty())
    }

    @Test
    fun noNetworkMeansWaiting() = test {
        val item = recording()
        assertNull(approve(item))
        connection = Connection.NONE
        online.run()
        assertTrue(transport.uploads.isEmpty())
        assertEquals("Waiting for a connection.", mediaJob(item.id)!!.note)
        assertEquals(0, mediaJob(item.id)!!.attempts)
    }

    @Test
    fun linesTheOwnerCorrectedSurviveAnotherTranscription() = test {
        val item = recording()
        assertNull(approve(item))
        transport.mediaReplies += heard("frist line", "second line")
        online.run()
        repository.editSegment(segments(item.id).first().id, "first line")
        assertEquals("first line\nsecond line", item(item.id).extractedText)
        assertNull(approve(item))
        transport.mediaReplies += heard("frist again", "second again")
        online.run()
        assertEquals("first line\nsecond again", item(item.id).extractedText)
    }

    @Test
    fun removingTranscriptWordsCancelsWhatWasApprovedWithThem() = test {
        val item = recording()
        assertNull(approve(item))
        transport.mediaReplies += heard("keep this", "secret words")
        online.run()
        assertNull(online.ai.approve(item.id, online.ai.draft(item.id)!!.text, reviewed = false))
        assertTrue(repository.online.job(item.id) != null)
        repository.deleteSegment(segments(item.id).last().id)
        assertNull(repository.online.job(item.id))
    }

    @Test
    fun readingAPlaceAgainKeepsTheCorrectionAlone() = test {
        val item = recording()
        val read = ContentSegment(itemId = item.id, kind = SegmentKind.FRAME, startMs = 1_000, text = "wrnog", source = "x", createdAt = 1)
        assertTrue(repository.putReading(read))
        repository.editSegment(segments(item.id).single().id, "wrong")
        assertTrue(repository.putReading(read))
        assertEquals(listOf("wrong"), segments(item.id).map { it.text })
    }

    @Test
    fun anApprovedAreaOfAPictureIsReadAsSuggestionsOnly() = test {
        val item = repository.media(words("Synthetic poster").png(), Kind.IMAGE, "image/png")
        val area = Selection(0, Part.IMAGE, Region(0f, 0f, 1f, 0.5f))
        // GroqCloud is not offered for pictures, and nothing is switched on its behalf.
        assertTrue(runCatching { online.media.preview(item.id, area) }.exceptionOrNull() is MediaProblem)
        settings.provider = ProviderId.CLOUDFLARE
        assertNull(credentials.put(ProviderId.CLOUDFLARE, SYNTHETIC_ACCOUNT, SYNTHETIC_KEY))
        val preview = online.media.preview(item.id, area)
        assertEquals(300, preview.payload.height)
        assertNull(online.media.approve(item.id, area, preview.payload.hash, reviewed = false))
        val content = """{"description":"A poster","visibleText":"Synthetic poster","objects":[],"uncertain":false,
            "candidates":[{"type":"film","name":"Zorblat","confidence":0.5}]}"""
        transport.mediaReplies += HttpReply(
            200,
            JSONObject().put(
                "choices",
                JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content))),
            ).toString(),
        )
        val before = repository.items.all().size
        online.run()
        val read = segments(item.id)
        assertEquals(setOf(SegmentKind.VISION), read.map { it.kind }.toSet())
        assertTrue(read.all { it.region == area.region.toString() })
        assertTrue(read.single { it.text.startsWith("Possible film: Zorblat") }.uncertain)
        assertEquals(before, repository.items.all().size)
        assertEquals("", item(item.id).extractedText)
        assertEquals(listOf(item.title), titles("zorblat"))
    }

    @Test
    fun readingAPartialTranscriptAgainKeepsItMarkedPartial() = test {
        val item = recording()
        assertNull(approve(item))
        // A segment that ends before it starts is unusable, so the transcript is partial.
        val segments = JSONArray()
            .put(JSONObject().put("start", 0).put("end", 2).put("text", "kept words"))
            .put(JSONObject().put("start", 5).put("end", 1).put("text", "lost"))
        transport.mediaReplies += HttpReply(200, JSONObject().put("text", "kept words lost").put("duration", 12).put("segments", segments).toString())
        online.run()
        assertEquals(MediaQueue.PARTIAL, item(item.id).analysisNote)
        repository.requestReading(item.id)
        AnalysisPipeline(repository, ContentExtractor(repository.attachments, Ocr(targetContext))).analyze(item.id)
        assertEquals(MediaQueue.PARTIAL, item(item.id).analysisNote)
        assertEquals(AnalysisStatus.PARTIAL, item(item.id).analysisStatus)
    }

    @Test
    fun aRecordingPausedWhileConnectingStaysPausedAndIsNotSent() = test {
        val item = recording()
        assertNull(approve(item))
        transport.connecting = { online.media.pause(item.id, mediaJob(item.id)!!.requestId) }
        online.run()
        transport.connecting = {}
        time += 60_000
        online.run()
        assertTrue(transport.uploads.isEmpty())
        assertEquals(AiQueue.NEVER, mediaJob(item.id)!!.nextAttemptAt)
        assertEquals(MediaQueue.PAUSED, mediaJob(item.id)!!.note)
        assertEquals(0L, usage()!!.audioSeconds)
    }
}
