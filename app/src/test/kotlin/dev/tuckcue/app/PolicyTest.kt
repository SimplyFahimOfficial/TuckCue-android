package dev.tuckcue.app

import dev.tuckcue.app.policy.Consent
import dev.tuckcue.app.policy.Dispatch
import dev.tuckcue.app.policy.Policy
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import org.junit.Assert.assertEquals
import org.junit.Test

class PolicyTest {
    private fun item(privacy: Privacy) = Item(id = 7, kind = Kind.URL, title = "t", privacy = privacy, createdAt = 0)

    private fun decide(
        item: Item,
        consent: Consent? = Consent("cloudflare", standingForPublic = true),
        online: Boolean = true,
        paused: Boolean = false,
        budget: Boolean = true,
        excerpt: Boolean = false,
    ) = Policy.decide(item, "cloudflare", consent, online, paused, budget, excerpt)

    @Test
    fun privateLeavesOnlyAsAReviewedExcerptApprovedForThatRevision() {
        val approved = Consent("cloudflare", true, setOf(7L to 1))
        assertEquals(Dispatch.BLOCKED_PRIVATE, decide(item(Privacy.PRIVATE), approved))
        assertEquals(Dispatch.BLOCKED_PRIVATE, decide(item(Privacy.PRIVATE), excerpt = true))
        assertEquals(Dispatch.SEND, decide(item(Privacy.PRIVATE), approved, excerpt = true))
        assertEquals(Dispatch.BLOCKED_PRIVATE, decide(item(Privacy.PRIVATE).copy(revision = 2), approved, excerpt = true))
        assertEquals(Dispatch.BLOCKED_PRIVATE, decide(item(Privacy.PRIVATE), approved.copy(providerId = "groq"), excerpt = true))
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
}
