package dev.tuckcue.app

import dev.tuckcue.app.ui.ReadingPlace
import dev.tuckcue.app.ui.ReadingPlaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingPlacesTest {
    @Test
    fun placesRoundTripNewestFirst() {
        val page = ReadingPlace(itemId = 7, pdf = false, attachmentId = 0, index = 12, offset = 40, total = 90, at = 1_000)
        val pdf = ReadingPlace(itemId = 7, pdf = true, attachmentId = 3, index = 4, offset = 0, total = 10, at = 2_000)
        val stored = listOf(page, pdf).associate { ReadingPlaces.key(it.itemId, it.pdf, it.attachmentId) to ReadingPlaces.value(it) }
        assertEquals(listOf(pdf, page), ReadingPlaces.all(stored))
    }

    @Test
    fun entriesThatCannotBeReadAreSkipped() {
        val stored = mapOf(
            "page:1" to "1,2,3", "page:2" to "a,b,c,d", "page:x" to "1,0,3,4", "pdf:1" to "1,0,3,4",
            "other:1" to "1,0,3,4", "page:3" to 5, "page" to "1,0,3,4",
        )
        assertTrue(ReadingPlaces.all(stored).isEmpty())
    }

    @Test
    fun theStartAndTheEndAreNotPlacesToReturnTo() {
        assertFalse(ReadingPlaces.unfinished(index = 0, offset = 0, lastShown = 3, total = 20))
        assertTrue(ReadingPlaces.unfinished(index = 0, offset = 30, lastShown = 3, total = 20))
        assertTrue(ReadingPlaces.unfinished(index = 5, offset = 0, lastShown = 8, total = 20))
        assertFalse(ReadingPlaces.unfinished(index = 15, offset = 0, lastShown = 19, total = 20))
        assertFalse("a page that fits the screen", ReadingPlaces.unfinished(0, 0, 0, 1))
    }
}
