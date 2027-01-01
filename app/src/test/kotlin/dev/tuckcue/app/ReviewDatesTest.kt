package dev.tuckcue.app

import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.storage.Suggestion
import dev.tuckcue.app.ui.withDates
import org.junit.Assert.assertEquals
import org.junit.Test

class ReviewDatesTest {
    private fun suggestion(id: Long, day: Long) = Suggestion(id, 1, day, null, "Pay", "Pay on the 5th", false, "Notice")

    @Test
    fun aChangedOrRemovedDateReplacesTheOneThatWasRead() {
        val found = listOf(suggestion(1, 100), suggestion(2, 200), suggestion(3, NO_DAY), suggestion(4, 400))
        val shown = withDates(found, mapOf(1L to 150L, 2L to NO_DAY, 3L to 300L))
        assertEquals(listOf(150L, NO_DAY, 300L, 400L), shown.map { it.value })
        assertEquals(found.map { it.quote }, shown.map { it.quote })
    }
}
