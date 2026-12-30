package dev.tuckcue.app

import dev.tuckcue.app.ui.TextWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextWindowTest {
    private fun textWith(word: String, at: Int, length: Int = 12_000) =
        "a".repeat(at) + word + "a".repeat(length - at - word.length)

    private fun shown(text: String, terms: List<String>): String {
        val start = TextWindow.initialStart(text, terms)
        return text.substring(start, TextWindow.end(text, start))
    }

    @Test
    fun theFirstWindowContainsTheMatchBeforeAtAndAfterTheOldCut() {
        for (at in listOf(0, 100, 3_990, 3_996, 4_000, 4_001, 7_000, 11_990)) {
            val text = textWith("QUARTZ", at)
            assertTrue("match at $at", shown(text, listOf("quartz")).contains("QUARTZ"))
        }
    }

    @Test
    fun theWindowStartsWithContextAndIsBounded() {
        val text = textWith("QUARTZ", 5_000)
        assertEquals(4_700, TextWindow.initialStart(text, listOf("quartz")))
        assertEquals(8_700, TextWindow.end(text, 4_700))
        assertEquals(0, TextWindow.initialStart(text, listOf("absent", " ")))
        assertEquals(0, TextWindow.initialStart(text, emptyList()))
        // The earliest of several terms wins.
        assertEquals(700, TextWindow.initialStart(textWith("QUARTZ", 5_000).replaceRange(1_000, 1_004, "LAMP"), listOf("quartz", "lamp")))
        assertEquals(0, TextWindow.initialStart("", listOf("x")))
        assertEquals(3, TextWindow.end("abc", 0))
    }
}
