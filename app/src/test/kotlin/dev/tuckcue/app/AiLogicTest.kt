package dev.tuckcue.app

import dev.tuckcue.app.analysis.Outgoing
import dev.tuckcue.app.analysis.Redactor
import dev.tuckcue.app.analysis.neurons
import dev.tuckcue.app.policy.Budget
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiLogicTest {
    private fun redacted(text: String) = Redactor.redact(text)

    @Test
    fun identifiersAreRemovedAndRiskyOnesFlagged() {
        val result = redacted(
            "Mail asha@example.org or +91 98765 43210. Card 4111 1111 1111 1111, PAN ABCDE1234F, Aadhaar 1234 5678 9012, " +
                "OTP is 482913, account 00112233445566, at 12.97160, 77.59460, key sk_live_abcdefghij1234567890.",
        )
        listOf("asha@", "98765", "4111", "ABCDE1234F", "5678", "482913", "00112233445566", "12.97160", "sk_live").forEach {
            assertFalse(it, it in result.text)
        }
        assertTrue(result.highRisk)
        assertTrue(redacted("call ९८७६५४३२१०").text.contains("[removed phone]"))
    }

    @Test
    fun ordinaryPublicTextIsLeftAlone() {
        val text = "The 2026 - 2027 season opens on 2027-01-05 at 10:00. Tickets cost ₹2,500 for 100000 seats. " +
            "Order 4111 1111 1111 1112 is not a card."
        val result = redacted(text)
        assertEquals(text, result.text)
        assertFalse(result.highRisk)
    }

    @Test
    fun linksLoseTheirQueryAndExcerptsLoseLinksEntirely() {
        val text = "See https://example.com/doc?token=abc123def#frag and https://user:pw@example.com/x"
        assertEquals("See https://example.com/doc and https://example.com/x", redacted(text).text)
        assertEquals("See [link] and [link]", Redactor.redact(text, dropLinks = true).text)
    }

    @Test
    fun outgoingTextIsBoundedAndNeverCarriesNotesOrIdentifiersUnasked() {
        val source = Source(
            1, LinkState.ARTICLE, url = "https://a.example/", title = "Title", siteName = "Site", author = "Writer",
            article = "Public words", fetchedAt = 1,
        )
        val item = Item(id = 1, kind = Kind.URL, title = "My name for it", body = "my private note", sourceUrl = "https://a.example/", createdAt = 0)
        val page = Outgoing.page(source)
        assertFalse("note" in page)
        assertFalse("my private note" in Outgoing.item(item, source, emptyList(), includeNotes = false, identifiers = true))
        assertTrue("my private note" in Outgoing.item(item, source, emptyList(), includeNotes = true, identifiers = true))
        val excerpt = Outgoing.item(item, source, emptyList(), includeNotes = false, identifiers = false)
        listOf("Title", "My name", "Writer", "Site").forEach { assertFalse(it, it in excerpt) }

        val (fitted, cut) = Outgoing.fit("क".repeat(10_000))
        assertTrue(cut)
        assertEquals(Outgoing.MAX_CONTENT_TOKENS, Outgoing.tokens(fitted))
        assertFalse(Outgoing.fit("short").second)
        // A cut never splits a surrogate pair.
        assertFalse(Outgoing.fit("😀".repeat(10_000)).first.last().isHighSurrogate())
    }

    @Test
    fun budgetsCountRequestsAndTokensAndKeepAShareFromAutomaticWork() {
        assertTrue(Budget.allows(39, 0, 100, 40, 80_000, automatic = false))
        assertFalse(Budget.allows(40, 0, 100, 40, 80_000, automatic = false))
        assertFalse(Budget.allows(32, 0, 100, 40, 80_000, automatic = true))
        assertFalse(Budget.allows(0, 79_950, 100, 40, 80_000, automatic = false))
        assertEquals(2 * Budget.DAY, Budget.nextDay(Budget.DAY + 5))
        assertEquals(50, neurons("@cf/openai/gpt-oss-20b", 2_000, 500))
    }

    @Test
    fun aPrivateExcerptLosesLinksWrittenWithoutAScheme() {
        val text = "See www.private-clinic.example and drive.example.com/d/secretfile, or clinic.co.in/p?x=1. Mail asha@example.org and/or wait."
        val clean = Redactor.redact(text, dropLinks = true).text
        listOf("private-clinic", "secretfile", "clinic.co.in").forEach { assertFalse(clean, it in clean) }
        assertTrue(clean, "and/or wait." in clean)
    }

    @Test
    fun ordinaryDottedWordsWithASlashAreNotLinks() {
        val text = "See Mr.Smith/Mrs.Smith and install node.js/express."
        assertEquals(text, Redactor.redact(text, dropLinks = true).text)
        assertEquals("[link] and [link]", Redactor.redact("youtu.be/abc and forms.gle/xyz", dropLinks = true).text)
        // Removing too much is the safe mistake, so any ending counts as a host.
        for (link in listOf("mybank.de/reset?token=x", "amzn.to/x", "Docs.Example.COM/share?key=x", "files.example.cloud/s/x", "dr.example.com/reset?token=x", "ms.portal.example.com/x")) {
            assertEquals(link, "[link]", Redactor.redact(link, dropLinks = true).text)
        }
    }

    @Test
    fun aPrivateItemsRecipeGoesWithoutItsName() {
        val source = Source(
            1, LinkState.ARTICLE, url = "https://a.example/", fetchedAt = 1,
            recipe = """{"name":"Secretpagetitle","ingredients":["flour"],"steps":["mix"]}""",
        )
        val item = Item(id = 1, kind = Kind.URL, title = "t", createdAt = 0)
        val sent = Outgoing.item(item, source, emptyList(), includeNotes = false, identifiers = false)
        assertTrue(sent, "flour" in sent && "Secretpagetitle" !in sent)
        assertTrue("Secretpagetitle" in Outgoing.item(item, source, emptyList(), includeNotes = false, identifiers = true))
    }
}
