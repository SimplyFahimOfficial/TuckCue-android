package dev.tuckcue.app

import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.assistant.Excerpt
import dev.tuckcue.app.assistant.CloudPreview
import dev.tuckcue.app.analysis.InvalidResponseException
import dev.tuckcue.app.assistant.AnswerValidator
import dev.tuckcue.app.assistant.Reason
import dev.tuckcue.app.assistant.Resurfacing
import dev.tuckcue.app.assistant.Summarizer
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.ItemDay
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.ResurfaceRow
import dev.tuckcue.app.storage.Resurfaced
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class AssistantLogicTest {
    private val ids = setOf("S1", "S2")

    private fun reply(answer: String, citations: String, extra: String = "") =
        """{"answer": "$answer", "citations": $citations$extra}"""

    @Test
    fun aReplyMayCiteOnlyWhatWasSent() {
        val valid = AnswerValidator.validate("```json\n" + reply("Pay by Friday [S1].", """["S1"]""") + "\n```", ids)
        assertEquals(listOf("S1"), valid.cited)
        assertTrue(valid.enough)
        for (bad in listOf(
            reply("Yes [S3].", """["S1"]"""),
            reply("Yes [S1, S9].", """["S1"]"""),
            reply("Yes.", """["S3"]"""),
            reply("Yes.", """[1]"""),
            reply("Yes.", "[]"),
            reply("", """["S1"]"""),
            """{"answer": "Yes."}""",
            "Yes, see S1.",
        )) {
            assertThrows(bad, InvalidResponseException::class.java) { AnswerValidator.validate(bad, ids) }
        }
        // Saying there is not enough needs no citation.
        assertFalse(AnswerValidator.validate(reply("Not in the excerpts.", "[]", ""","enough": false"""), ids).enough)
        // Direction overrides cannot reorder what is shown.
        assertEquals("ab [S1]", AnswerValidator.validate(reply("a\\u202eb [S1]", """["S1"]"""), ids).text)
    }

    private val now = LocalDate.of(2027, 3, 10).toEpochDay() * 86_400_000 + 43_200_000
    private val today = LocalDate.of(2027, 3, 10).toEpochDay()

    private fun row(
        id: Long, ageDays: Long, kind: Kind = Kind.NOTE, opened: Long? = null, due: Long? = null, done: Long? = null,
        tags: String = "", link: LinkState? = null, status: EntryStatus? = null,
    ) = ResurfaceRow(id, "item $id", kind, now - ageDays * 86_400_000, opened, due, done, tags, link, status)

    @Test
    fun resurfacingPicksEachReasonAndNeverADismissedItem() {
        val rows = listOf(
            row(1, 1, Kind.TASK, due = today + 2),
            row(2, 5, Kind.URL, link = LinkState.ARTICLE),
            row(3, 3, status = EntryStatus.ACTIVE, opened = now),
            row(4, 90, tags = " physics "),
            row(5, 2, tags = " physics "),
            row(6, 60),
            row(7, 60),
            row(8, 60, status = EntryStatus.DONE),
            row(9, 1, Kind.TASK, due = today, done = now),
            row(10, 60, opened = now - 86_400_000),
            row(11, 2),
        )
        fun select(seen: List<Resurfaced>, limit: Int = 10, unseenSince: Long? = null) =
            Resurfacing.select(rows, listOf(ItemDay(11, today + 7)), seen, now, today, limit, unseenSince)

        val picks = select(emptyList()).associateBy { it.id }
        assertEquals(Reason.DEADLINE, picks[1]!!.reason)
        assertEquals(today + 7, picks[11]!!.day)
        assertEquals(Reason.UNFINISHED, picks[2]!!.reason)
        assertEquals(Reason.UNFINISHED, picks[3]!!.reason)
        assertEquals(Reason.RELATED, picks[4]!!.reason)
        assertEquals(Reason.FORGOTTEN, picks[6]!!.reason)
        // Finished, completed and recently opened things stay away.
        assertTrue(listOf(8L, 9L, 10L).none { it in picks })
        // Every reason gets a turn before any gets a second.
        assertEquals(setOf(Reason.DEADLINE, Reason.UNFINISHED, Reason.RELATED, Reason.FORGOTTEN), select(emptyList(), 4).map { it.reason }.toSet())

        val dismissed = listOf(Resurfaced(6, 0, dismissed = true), Resurfaced(1, 0, dismissed = true))
        assertTrue(select(dismissed).none { it.id == 6L || it.id == 1L })
        // A recently notified item waits; the Home list still shows it.
        val shown = listOf(Resurfaced(7, now - 86_400_000))
        assertTrue(select(shown, unseenSince = now - 30L * 86_400_000).none { it.id == 7L })
        assertTrue(select(shown).any { it.id == 7L })
    }

    @Test
    fun quietHoursCrossMidnightAndOnlyPutThingsOff() {
        assertTrue(Resurfacing.quiet(23 * 60, 22 * 60, 7 * 60))
        assertTrue(Resurfacing.quiet(0, 22 * 60, 7 * 60))
        assertFalse(Resurfacing.quiet(7 * 60, 22 * 60, 7 * 60))
        assertFalse(Resurfacing.quiet(12 * 60, 22 * 60, 7 * 60))
        assertTrue(Resurfacing.quiet(13 * 60, 12 * 60, 14 * 60))
        assertFalse(Resurfacing.quiet(8 * 60, 8 * 60, 8 * 60))
        fun after(time: String) = Resurfacing.afterQuiet(LocalDateTime.parse(time), 22 * 60, 7 * 60)
        assertEquals(LocalDateTime.parse("2027-03-11T07:00"), after("2027-03-10T23:30"))
        assertEquals(LocalDateTime.parse("2027-03-10T07:00"), after("2027-03-10T05:00"))
        assertEquals(LocalDateTime.parse("2027-03-10T08:00"), after("2027-03-10T08:00"))
        assertTrue(Resurfacing.weeklyDue(LocalDate.ofEpochDay(today), today - 7))
        assertFalse(Resurfacing.weeklyDue(LocalDate.ofEpochDay(today), today - 6))
    }

    @Test
    fun aSummaryIsTheItemsOwnSentences() {
        val text = "Photosynthesis makes food from light. Chlorophyll absorbs light for photosynthesis. " +
            "My pen is blue. Light reactions of photosynthesis happen in the thylakoid.\nLunch at noon."
        val summary = Summarizer.summarize(text, 2)
        assertEquals(2, summary.size)
        assertTrue(summary.all { it in text && "photosynthesis" in it.lowercase() })
        assertEquals(emptyList<String>(), Summarizer.summarize("", 2))
    }

    @Test
    fun privateExcerptsStartUnticked() {
        fun excerpt(id: String, privacy: Privacy) = Excerpt(id, 1, "uuid", 1, privacy, "label", "text")
        val preview = CloudPreview(
            "question", listOf(excerpt("S1", Privacy.PRIVATE), excerpt("S2", Privacy.PREVIEW), excerpt("S3", Privacy.PUBLIC)),
            emptyList(), ProviderId.GROQ, "model", 0,
        )
        assertEquals(setOf("S2", "S3"), preview.defaultIncluded)
        assertTrue(preview.excerpts.filter { it.isPrivate }.none { it.id in preview.defaultIncluded })
    }
}
