package dev.tuckcue.app

import dev.tuckcue.app.sources.rowSample
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.candidateOf
import dev.tuckcue.app.tasks.changedTasks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRulesTest {
    @Test
    fun aRowPictureIsBoundedOnBothEdges() {
        // Width, height: a tall screenshot, a wide panorama, a photo and a small picture.
        for ((width, height) in listOf(1080 to 40_000, 40_000 to 1080, 4000 to 3000, 300 to 200)) {
            val sample = rowSample(width, height)
            assertTrue("$width×$height", maxOf(width, height) / sample <= 1440)
        }
        assertEquals(8, rowSample(4000, 3000))
        assertEquals(1, rowSample(300, 200))
    }

    @Test
    fun anAiReadingOffersItsTypeAndName() {
        assertEquals(EntryType.MOVIE to "The Synthetic (1999)", candidateOf("Possible film: The Synthetic (1999) (confidence 80%)"))
        assertEquals(EntryType.PLACE to "Quokka Point", candidateOf("Possible place: Quokka Point"))
        assertNull(candidateOf("Visible text: Possible film: no"))
        assertNull(candidateOf("Possible weapon: x (confidence 10%)"))
    }

    private fun task(body: String) = Item(id = 1, kind = Kind.TASK, title = body, body = body, createdAt = 1)

    private fun action(text: String, state: FactState = FactState.FOUND) =
        Fact(id = 7, itemId = 2, type = FactType.ACTION, value = 0, quote = text, text = text, state = state)

    @Test
    fun aChangedLineIsMatchedToItsTask() {
        val tasks = listOf(task("Pay the rent by 5 June"))
        val changed = action("Pay the rent by 9 June")
        assertEquals(listOf(tasks[0] to changed), changedTasks(tasks, listOf(action("Call the plumber"), changed)))
        // Unchanged, unrelated or already decided lines offer nothing.
        assertTrue(changedTasks(tasks, listOf(action("Pay the rent by 5 June", FactState.ACCEPTED), changed)).isEmpty())
        assertTrue(changedTasks(tasks, listOf(action("Call the plumber"))).isEmpty())
        assertTrue(changedTasks(tasks, listOf(action("Pay the rent by 9 June", FactState.ACCEPTED))).isEmpty())
    }
}
