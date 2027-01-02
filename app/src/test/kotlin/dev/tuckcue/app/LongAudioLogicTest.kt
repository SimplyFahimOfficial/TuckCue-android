package dev.tuckcue.app

import dev.tuckcue.app.analysis.AudioParts
import dev.tuckcue.app.analysis.Part
import dev.tuckcue.app.analysis.ProviderId
import dev.tuckcue.app.analysis.Selection
import dev.tuckcue.app.analysis.SpokenLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongAudioLogicTest {
    /** One 256-byte frame every 64 ms, as 16 kHz AAC at 32 kbit/s has. */
    private fun plan(minutes: Int, maxBytes: Long): List<Long> {
        val planner = AudioParts.Planner(maxBytes)
        var time = 0L
        while (time < minutes * 60_000L) {
            planner.add(time, 256)
            time += 64
        }
        return planner.ends(minutes * 60_000L)
    }

    @Test
    fun partsAreCutByLengthAndBySize() {
        val byTime = plan(25, 100_000_000)
        assertEquals(3, byTime.size)
        assertEquals(1_500_000L, byTime.last())
        assertTrue(byTime[0] in 600_000..600_064)
        // 1 MB holds about 250 seconds; every part with its overlap stays inside it.
        val bySize = plan(25, 1_000_000)
        assertTrue(bySize.size >= 6)
        bySize.indices.forEach { i ->
            assertTrue((bySize[i] - AudioParts.from(bySize, i)) / 64 * 256 <= 1_000_000)
        }
        assertEquals(listOf(60_000L), plan(1, 100_000_000))
    }

    @Test
    fun theOverlapIsCountedInWhatAnApprovalCovers() {
        assertEquals(listOf(600L, 602L, 10L), AudioParts.seconds(ProviderId.GROQ, listOf(600_000, 1_200_000, 1_201_000)))
        assertEquals(listOf(600L, 602L, 3L), AudioParts.seconds(ProviderId.CLOUDFLARE, listOf(600_000, 1_200_000, 1_201_000)))
    }

    @Test
    fun wordsHeardInBothPartsAreKeptOnce() {
        fun line(start: Long, end: Long, text: String) = SpokenLine(start, end, text, false)
        val next = listOf(
            line(598_000, 599_500, "we will meet"),
            line(599_500, 601_000, "Meet on Tuesday, at the library."),
            line(601_000, 603_000, "Bring the forms."),
        )
        val kept = AudioParts.stitch("we will meet on tuesday", next, 600_000)
        assertEquals(listOf("at the library.", "Bring the forms."), kept.map { it.text })
        assertEquals(600_000L, kept.first().startMs)
        // Nothing is repeated, so nothing is removed, and the first part passes through untouched.
        assertEquals("Meet on Tuesday, at the library.", AudioParts.stitch("something else", next, 600_000).first().text)
        assertEquals(next, AudioParts.stitch("", next, 0))
        assertEquals(emptyList<SpokenLine>(), AudioParts.stitch("किताब खरीदनी है", listOf(line(599_000, 600_500, "खरीदनी है")), 600_000))
    }

    @Test
    fun aSelectionKeepsItsPartsAndProgress() {
        val selection = Selection(3, Part.AUDIO, ends = listOf(600_000, 900_000), done = 1)
        assertEquals(selection, Selection.parse(selection.encode()))
        assertEquals("0;AUDIO", Selection(0, Part.AUDIO).encode())
        assertNull(Selection.parse("0;AUDIO;p=10;d=1"))
    }
}
