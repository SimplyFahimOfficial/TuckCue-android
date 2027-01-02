package dev.tuckcue.app

import dev.tuckcue.app.assistant.Answer
import dev.tuckcue.app.assistant.AssistantViewModel
import dev.tuckcue.app.assistant.CloudAnswer
import dev.tuckcue.app.assistant.Excerpt
import dev.tuckcue.app.assistant.Hit
import dev.tuckcue.app.assistant.Request
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnippetAndAnswerTest {
    @Test
    fun aLongTextIsScannedOnceAndOnlySoFar() {
        val terms = List(60) { "absent$it" } + "needle"
        val far = "word ".repeat(400_000) + "needle"
        assertEquals(null, Snippet.of(listOf(far), terms))
        val near = "word ".repeat(100) + "Needle, then needle" + " word".repeat(100_000)
        val start = System.nanoTime()
        val snippets = List(60) { Snippet.of(listOf(near), terms)!! }
        // Loose enough for a busy machine.
        assertTrue("${(System.nanoTime() - start) / 1e6} ms", System.nanoTime() - start < 2_000_000_000L)
        val shown = snippets.first()
        assertEquals(listOf("Needle", "needle"), shown.highlights.map { shown.text.substring(it.first, it.last + 1) })
    }

    private fun item(id: Long, title: String, meta: String = "", body: String = "") =
        Item(id = id, kind = Kind.NOTE, title = title, body = body, meta = meta, createdAt = 0)

    @Test
    fun aSavedAnswerGivesNoDatesTasksOrAmounts() {
        val body = "Found 1 item.\n“Pay Rs 900 by 5 March 2027. Call the plumber tomorrow.”"
        assertTrue(LocalFacts.of(item(1, "Note", body = body)).isNotEmpty())
        assertEquals(emptyList<Any>(), LocalFacts.of(item(1, "What is due?", LocalFacts.SAVED_ANSWER, body)))
    }

    @Test
    fun aSavedCloudAnswerListsOnlyWhatItCites() {
        val used = item(1, "Lease")
        val other = item(2, "Locker")
        val answer = Answer(Request(), "Found 2 items.", listOf(Hit(used, "", "deposit 60000"), Hit(other, "", "jewels")), 2)
        val cited = Excerpt("S1", 1, used.uuid, 1, Privacy.PRIVATE, "Lease", "deposit 60000")
        val note = AssistantViewModel.noteText(answer, CloudAnswer("About the rent [S1]", listOf(cited), false, "Groq"))
        assertTrue(note, "Lease" in note && "Locker" !in note && "jewels" !in note)
        assertTrue(note, "do not fully answer" in note)
        val nothing = AssistantViewModel.noteText(answer, CloudAnswer("Unknown", emptyList(), false, "Groq"))
        assertTrue(nothing, "Lease" !in nothing && "Sources" !in nothing)
    }
}
