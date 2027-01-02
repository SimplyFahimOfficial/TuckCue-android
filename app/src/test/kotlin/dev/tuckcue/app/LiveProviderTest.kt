package dev.tuckcue.app

import dev.tuckcue.app.analysis.AiOutcome
import dev.tuckcue.app.analysis.AiProvider
import dev.tuckcue.app.analysis.AiQueue
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.ChatCompletionsProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Manual live check, skipped unless the owner exports their own keys. Sends one synthetic sentence.
 * CI has no keys, so a green CI run says nothing about live inference.
 */
class LiveProviderTest {
    private fun check(name: String, provider: AiProvider) = runBlocking {
        val outcome = provider.extract(AiQueue.SYNTHETIC)
        println("$name: ${outcome.javaClass.simpleName} ${(outcome as? AiOutcome.Success)?.usage ?: ""}")
        assertTrue(outcome.toString(), outcome is AiOutcome.Success)
    }

    @Test
    fun cloudflare() {
        val account = System.getenv("CLOUDFLARE_ACCOUNT_ID")
        val token = System.getenv("CLOUDFLARE_API_TOKEN")
        assumeTrue("no Cloudflare credentials", account != null && token != null)
        ProviderId.CLOUDFLARE.models.forEach {
            check("cloudflare $it", ChatCompletionsProvider.create(ProviderId.CLOUDFLARE, it, account!!, token!!))
        }
    }

    @Test
    fun groq() {
        val key = System.getenv("GROQ_API_KEY")
        assumeTrue("no Groq credentials", key != null)
        ProviderId.GROQ.models.forEach { check("groq $it", ChatCompletionsProvider.create(ProviderId.GROQ, it, "", key!!)) }
    }
}
