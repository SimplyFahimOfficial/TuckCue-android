package dev.tuckcue.app

import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.policy.UsageLedger
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyTest {
    private fun item(privacy: Privacy) = Item(id = 7, kind = Kind.URL, title = "t", privacy = privacy, createdAt = 0)

    private fun decide(
        item: Item,
        consent: Consent? = Consent("cloudflare", standingForPublic = true),
        online: Boolean = true,
        paused: Boolean = false,
        budget: Boolean = true,
    ) = Policy.decide(item, "cloudflare", consent, online, paused, budget)

    @Test
    fun privateNeverLeavesEvenWithConsent() {
        val approved = Consent("cloudflare", true, setOf(7L to 1))
        assertEquals(Dispatch.BLOCKED_PRIVATE, decide(item(Privacy.PRIVATE), approved))
    }

    @Test
    fun consentIsPerProviderAndPerRevision() {
        assertEquals(Dispatch.NEEDS_CONSENT, decide(item(Privacy.PUBLIC), null))
        assertEquals(Dispatch.NEEDS_CONSENT, decide(item(Privacy.PUBLIC), Consent("groq", true)))
        assertEquals(Dispatch.NEEDS_CONSENT, decide(item(Privacy.PREVIEW)))
        val approved = Consent("cloudflare", approved = setOf(7L to 1))
        assertEquals(Dispatch.SEND, decide(item(Privacy.PREVIEW), approved))
        assertEquals(Dispatch.NEEDS_CONSENT, decide(item(Privacy.PREVIEW).copy(revision = 2), approved))
    }

    @Test
    fun blockedStatesWaitInsteadOfFailing() {
        val item = item(Privacy.PUBLIC)
        assertEquals(Dispatch.PAUSED, decide(item, paused = true))
        assertEquals(Dispatch.WAIT_OFFLINE, decide(item, online = false))
        assertEquals(Dispatch.WAIT_QUOTA, decide(item, budget = false))
    }

    @Test
    fun ledgerKeepsAReserveAndResetsDaily() {
        var now = 0L
        val ledger = UsageLedger(dailyLimit = 10_000) { now }
        ledger.record(7_900)
        assertTrue(ledger.canSpend(100))
        assertFalse(ledger.canSpend(101))
        assertEquals(2_100, ledger.remaining())
        now = 86_400_000
        assertTrue(ledger.canSpend(8_000))
    }
}
