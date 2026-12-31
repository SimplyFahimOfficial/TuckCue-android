package dev.tuckcue.app

import dev.tuckcue.app.analysis.AiOutcome
import dev.tuckcue.app.analysis.AiProvider
import dev.tuckcue.app.analysis.ChatCompletionsProvider
import dev.tuckcue.app.analysis.Segment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Manual live check, skipped unless the owner exports their own keys. Sends one synthetic sentence.
 * CI has no keys, so a green CI run says nothing about live inference.
 */
class LiveProviderTest {
    private fun check(provider: AiProvider) = runBlocking {
        val outcome = provider.extract(listOf(Segment("body", "Synthetic test: buy a notebook on 2027-01-05 for ₹40.")))
        println("${provider.id}: ${outcome.javaClass.simpleName} ${(outcome as? AiOutcome.Success)?.usage ?: ""}")
        assertTrue(outcome.toString(), outcome is AiOutcome.Success)
    }

    @Test
    fun cloudflare() {
        val account = System.getenv("CLOUDFLARE_ACCOUNT_ID")
        val token = System.getenv("CLOUDFLARE_API_TOKEN")
        assumeTrue("no Cloudflare credentials", account != null && token != null)
        check(ChatCompletionsProvider.cloudflare(account!!, token!!))
    }

    @Test
    fun groq() {
        val key = System.getenv("GROQ_API_KEY")
        assumeTrue("no Groq credentials", key != null)
        check(ChatCompletionsProvider.groq(key!!))
    }
}
