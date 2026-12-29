package dev.tuckcue.app

import com.sun.net.httpserver.HttpServer
import dev.tuckcue.app.analysis.AiOutcome
import dev.tuckcue.app.analysis.ChatCompletionsProvider
import dev.tuckcue.app.analysis.HttpReply
import dev.tuckcue.app.analysis.HttpTransport
import dev.tuckcue.app.analysis.InvalidResponseException
import dev.tuckcue.app.analysis.OutputMode
import dev.tuckcue.app.analysis.ResponseValidator
import dev.tuckcue.app.analysis.Segment
import dev.tuckcue.app.analysis.UrlConnectionTransport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** All provider behaviour here is mocked. None of it is evidence of live API behaviour. */
class AiProviderTest {
    private val segments = listOf(Segment("body", "Registration ₹2,500 due Friday"))

    private val valid = """{"version":1,"title":"College registration","summary":null,"tags":["education"],
        "entities":[{"type":"amount","value":"2500","currency":"INR","evidence":"body"}],
        "actions":[{"text":"Pay registration fee","dateText":"Friday","date":null,"time":null,"evidence":"body"}]}"""

    private fun completion(content: String) =
        """{"choices":[{"message":{"content":${JsonPrimitive(content)}}}],"usage":{"prompt_tokens":120,"completion_tokens":40}}"""

    private class Script(vararg val replies: Any) : HttpTransport {
        var calls = 0
        override suspend fun post(url: String, apiKey: String, body: String): HttpReply =
            when (val reply = replies[minOf(calls++, replies.size - 1)]) {
                is HttpReply -> reply
                else -> throw reply as IOException
            }
    }

    private val waits = mutableListOf<Long>()

    private fun provider(transport: HttpTransport, now: () -> Long = { 1_000L }) =
        ChatCompletionsProvider("p", "https://example.invalid", "m", "k", OutputMode.STRICT, transport, now) { waits += it }

    private fun extract(provider: ChatCompletionsProvider) = runBlocking { provider.extract(segments) }

    @Test
    fun successIsValidatedAndUsageCounted() {
        val outcome = extract(provider(Script(HttpReply(200, completion(valid))))) as AiOutcome.Success
        assertEquals("College registration", outcome.extraction.title)
        assertEquals(120L to 40L, outcome.usage.inputTokens to outcome.usage.outputTokens)
    }

    @Test
    fun shortRetryAfterIsHonouredInline() {
        val transport = Script(HttpReply(429, "", retryAfterSeconds = 2), HttpReply(200, completion(valid)))
        assertTrue(extract(provider(transport)) is AiOutcome.Success)
        assertEquals(listOf(2_000L), waits)
    }

    @Test
    fun longRetryAfterQueuesAndBlocksFurtherCalls() {
        val transport = Script(HttpReply(429, "", retryAfterSeconds = 600))
        val provider = provider(transport)
        assertEquals(AiOutcome.RateLimited(601_000), extract(provider))
        assertEquals(AiOutcome.RateLimited(601_000), extract(provider))
        assertEquals(1, transport.calls)
    }

    @Test
    fun spentDailyAllowanceWaitsForUtcMidnight() {
        val body = """{"errors":[{"code":3036,"message":"used up your daily free allocation"}]}"""
        val outcome = extract(provider(Script(HttpReply(429, body)), now = { 86_400_000L + 5 }))
        assertEquals(AiOutcome.RateLimited(2 * 86_400_000L), outcome)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun badKeyPausesButAPaidModelDoesNot() {
        val rejected = Script(HttpReply(401, ""))
        val provider = provider(rejected)
        assertEquals(AiOutcome.AuthFailed, extract(provider))
        assertEquals(AiOutcome.AuthFailed, extract(provider))
        assertTrue(provider.paused)
        assertEquals(1, rejected.calls)

        val paid = provider(Script(HttpReply(403, """{"errors":[{"code":5035}]}""")))
        assertTrue(extract(paid) is AiOutcome.Rejected)
        assertTrue(!paid.paused)
    }

    @Test
    fun serverAndNetworkErrorsAreRetriedAFixedNumberOfTimes() {
        val server = Script(HttpReply(503, ""))
        assertTrue(extract(provider(server)) is AiOutcome.Retryable)
        assertEquals(3, server.calls)
        val network = Script(IOException("offline"))
        assertTrue(extract(provider(network)) is AiOutcome.Retryable)
        assertEquals(3, network.calls)
    }

    @Test
    fun invalidOutputIsRejectedWithoutEchoingIt() {
        listOf("not json SECRET", "{}", valid.replace("\"body\"", "\"other\""), valid.replace("\"2500\"", "\"-1\"")).forEach {
            val outcome = extract(provider(Script(HttpReply(200, completion(it))))) as AiOutcome.Rejected
            assertTrue("SECRET" !in outcome.reason)
        }
        assertTrue(extract(provider(Script(HttpReply(200, "<html>")))) is AiOutcome.Rejected)
    }

    @Test
    fun validatorAcceptsFencedJsonAndRejectsBadTypes() {
        assertEquals(1, ResponseValidator.validate("```json\n$valid\n```", setOf("body")).actions.size)
        listOf(
            valid.replace("\"version\":1", "\"version\":2"),
            valid.replace("\"amount\"", "\"password\""),
            valid.replace("\"date\":null", "\"date\":\"next week\""),
            valid.replace("\"tags\":[\"education\"]", "\"tags\":[1]"),
        ).forEach {
            val failure = runCatching { ResponseValidator.validate(it, setOf("body")) }.exceptionOrNull()
            assertTrue(it, failure is InvalidResponseException)
        }
    }

    @Test
    fun onlyTheStrictRequestCarriesASchema() {
        val strict = Json.parseToJsonElement(ChatCompletionsProvider.groq("k").requestBody(segments)).toString()
        val prompt = ChatCompletionsProvider.cloudflare("0".repeat(32), "k").requestBody(segments)
        assertTrue("json_schema" in strict && "\"stream\":false" in strict)
        assertTrue("response_format" !in prompt)
    }

    @Test
    fun realHttpClientSendsAuthAndRefusesRedirects() = withServer({ exchange ->
        val authorised = exchange.requestHeaders.getFirst("Authorization") == "Bearer synthetic-key"
        exchange.responseHeaders.add("Location", "https://example.invalid/steal")
        exchange.responseHeaders.add("Retry-After", "9")
        exchange.sendResponseHeaders(if (authorised) 302 else 500, -1)
        exchange.close()
    }) { url ->
        val reply = UrlConnectionTransport.post(url, "synthetic-key", "{}")
        assertEquals(302, reply.status)
        assertEquals(9L, reply.retryAfterSeconds)
    }

    @Test
    fun cancellingAbandonsAHangingRequest() {
        val release = CountDownLatch(1)
        withServer({ release.await(10, TimeUnit.SECONDS); it.close() }) { url ->
            kotlinx.coroutines.coroutineScope {
                val job = launch(start = CoroutineStart.UNDISPATCHED) { UrlConnectionTransport.post(url, "k", "{}") }
                delay(200)
                withTimeout(2_000) { job.cancelAndJoin() }
            }
        }
        release.countDown()
    }

    @Test(expected = IllegalArgumentException::class)
    fun cleartextHostsAreRefused() {
        runBlocking { UrlConnectionTransport.post("http://example.org", "k", "{}") }
    }

    private fun withServer(
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
        block: suspend (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", handler)
        server.start()
        try {
            runBlocking { block("http://127.0.0.1:${server.address.port}/") }
        } finally {
            server.stop(0)
        }
    }
}
