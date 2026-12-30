package dev.tuckcue.app

import dev.tuckcue.app.ui.Holders
import org.junit.Assert.assertEquals
import org.junit.Test

class HoldersTest {
    @Test
    fun aKeyIsReleasedOnlyByItsLastUser() {
        val holders = Holders<String>()
        holders.add(listOf("a", "b"))
        holders.add(listOf("b", "c"))
        assertEquals(listOf("a"), holders.remove(listOf("a", "b")))
        assertEquals(listOf("b", "c"), holders.remove(listOf("b", "c")))
        // Releasing what nobody holds is harmless and reported as free.
        assertEquals(listOf("b"), holders.remove(listOf("b")))
    }
}
