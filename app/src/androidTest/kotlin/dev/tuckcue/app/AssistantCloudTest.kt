package dev.tuckcue.app

import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.ContentSegment
import org.junit.Assert.assertNull
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.assistant.CloudResult
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Cloud answers against a fake provider: what leaves the phone, and what is refused. */
@RunWith(AndroidJUnit4::class)
class AssistantCloudTest {
    private val fixture = OnlineFixture()
    private val repository get() = fixture.repository
    private val answers get() = fixture.online.answers

    @After fun tearDown() = fixture.close()

    private suspend fun add(title: String, body: String, privacy: Privacy) =
        repository.insert(Item(kind = Kind.NOTE, title = title, body = body, privacy = privacy, createdAt = fixture.time))

    private fun answer(text: String, vararg cited: String): HttpReply {
        val content = JSONObject().put("answer", text).put("citations", JSONArray(cited.toList())).put("enough", true)
        val body = JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content.toString()))))
            .put("usage", JSONObject().put("prompt_tokens", 120).put("completion_tokens", 30))
        return HttpReply(200, body.toString())
    }

    private suspend fun library(): List<Item> {
        fixture.cloud()
        return listOf(
            add("Public timetable", "The exam is on Monday. Write to owner@example.com.", Privacy.PREVIEW),
            add("Secretnametitle", "Privatemarker fee is due. Card 4111 1111 1111 1111.", Privacy.PRIVATE),
        )
    }

    @Test
    fun aPrivateItemIsSentOnlyAsATickedRedactedExcerpt(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when is the exam", listOf("exam"), items.map { it.id })
        assertTrue(fixture.transport.bodies.isEmpty())
        val (private, open) = preview.excerpts.partition { it.isPrivate }
        assertEquals(listOf(items[1].id), private.map { it.itemId })
        assertFalse("owner@example.com" in open.single().text)
        assertFalse("4111" in private.single().text)
        assertFalse("Secretnametitle" in private.single().text)

        fixture.transport.replies.add(answer("Monday [${open.single().id}].", open.single().id))
        val result = answers.send(preview, open) as CloudResult.Answered
        assertEquals(listOf(items[0].id), result.answer.cited.map { it.itemId })
        val sent = fixture.transport.bodies.single()
        assertFalse("Privatemarker" in sent)
        assertFalse("Secretnametitle" in sent)
        assertFalse("owner@example.com" in sent)

        fixture.transport.replies.add(answer("A fee is due [${private.single().id}].", private.single().id))
        assertTrue(answers.send(preview, preview.excerpts) is CloudResult.Answered)
        assertTrue("Privatemarker" in fixture.transport.bodies.last())
        assertFalse("4111 1111" in fixture.transport.bodies.last())
        assertFalse("Secretnametitle" in fixture.transport.bodies.last())
    }

    @Test
    fun unknownCitationsAreRefused(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        fixture.transport.replies.add(answer("See [S9].", "S9"))
        val result = answers.send(preview, preview.excerpts) as CloudResult.Refused
        assertEquals("The reply was discarded: The reply cites a source that was not sent.", result.reason)
    }

    @Test
    fun aChangeBeforeSendingSendsNothingAndOneWhileWaitingDiscardsTheReply(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        repository.edit(items[0].id, fixture.time) { it.copy(body = "Changed.") }
        assertTrue(answers.send(preview, preview.excerpts) is CloudResult.Refused)
        assertTrue(fixture.transport.bodies.isEmpty())

        val again = answers.preview("when", emptyList(), listOf(items[0].id))
        fixture.transport.during = { fixture.setPrivacy(items[0].id, Privacy.PRIVATE) }
        fixture.transport.replies.add(answer("Yes [S1].", "S1"))
        val result = answers.send(again, again.excerpts) as CloudResult.Refused
        assertTrue(result.reason, result.reason.startsWith("The reply was discarded"))
    }

    /**
     * The excerpts were checked and the request reserved; the item is made private while the connection
     * is being opened. Nothing may leave, and nothing stays counted.
     */
    @Test
    fun aChangeAfterTheChecksButBeforeTransmissionSendsNothing(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        fixture.transport.connecting = { fixture.setPrivacy(items[0].id, Privacy.PRIVATE) }
        val result = answers.send(preview, preview.excerpts)
        assertTrue(fixture.transport.bodies.isEmpty())
        assertTrue(result is CloudResult.Refused)
        val used = repository.online.usage(Budget.day(fixture.time), ProviderId.GROQ.name)!!
        assertEquals(0 to 0L, used.requests to used.inputTokens)
    }

    @Test
    fun offlinePausedCoolingOrOverBudgetSendsNothing(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        suspend fun refused() = assertTrue(answers.send(preview, preview.excerpts) is CloudResult.Refused)
        fixture.settings.pause(ProviderId.GROQ, "test")
        refused()
        fixture.settings.pause(ProviderId.GROQ, null)
        fixture.settings.cool(ProviderId.GROQ, fixture.time + 60_000)
        refused()
        fixture.settings.cool(ProviderId.GROQ, 0)
        fixture.settings.setBudget(ProviderId.GROQ, 0, 100_000)
        refused()
        fixture.settings.setBudget(ProviderId.GROQ, 50, 100_000)
        fixture.settings.mode = dev.tuckcue.app.network.NetworkMode.OFFLINE
        refused()
        assertTrue(fixture.transport.bodies.isEmpty())
    }

    @Test
    fun usageIsSettledToWhatTheProviderReports(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        fixture.transport.replies.add(answer("Monday [S1].", "S1"))
        answers.send(preview, preview.excerpts)
        val used = repository.online.usage(Budget.day(fixture.time), ProviderId.GROQ.name)!!
        assertEquals(1, used.requests)
        assertEquals(120L to 30L, used.inputTokens to used.outputTokens)
    }

    @Test
    fun aRateLimitCoolsDownForAsLongAsAskedAndSpendsNoTokens(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        fixture.transport.replies.add(HttpReply(429, "", retryAfterSeconds = 90))
        assertTrue(answers.send(preview, preview.excerpts) is CloudResult.Refused)
        assertEquals(fixture.time + 90_000, fixture.settings.coolUntil(ProviderId.GROQ))
        assertNull(fixture.settings.paused(ProviderId.GROQ))
        val used = repository.online.usage(Budget.day(fixture.time), ProviderId.GROQ.name)!!
        assertEquals(0L to 0L, used.inputTokens to used.outputTokens)
    }

    @Test
    fun aRejectedKeyPausesTheProviderAndSpendsNoTokens(): Unit = runBlocking {
        val items = library()
        val preview = answers.preview("when", listOf("exam"), listOf(items[0].id))
        fixture.transport.replies.add(HttpReply(401, ""))
        val result = answers.send(preview, preview.excerpts) as CloudResult.Refused
        assertEquals("The key or account ID was rejected.", result.reason)
        assertEquals(result.reason, fixture.settings.paused(ProviderId.GROQ))
        val used = repository.online.usage(Budget.day(fixture.time), ProviderId.GROQ.name)!!
        assertEquals(0L to 0L, used.inputTokens to used.outputTokens)
    }

    @Test
    fun aPrivateExcerptCarriesNoBareLinkAndNoAiReading(): Unit = runBlocking {
        fixture.cloud()
        val item = add("Hidden", "Fee due, see www.privatehost.example and files.example.com/secretpath", Privacy.PRIVATE)
        repository.knowledge.insert(
            ContentSegment(itemId = item.id, kind = SegmentKind.VISION, text = "Description: guessedthing", source = "synthetic", createdAt = 1),
        )
        val text = answers.preview("fee", listOf("fee"), listOf(item.id)).excerpts.single().text
        listOf("privatehost", "secretpath", "guessedthing").forEach { assertFalse(text, it in text) }
    }
}
