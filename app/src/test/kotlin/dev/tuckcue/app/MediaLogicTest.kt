package dev.tuckcue.app

import dev.tuckcue.app.extract.frameTimes
import dev.tuckcue.app.extract.stripMp3Tags
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaLogicTest {
    private val frames = byteArrayOf(-1, -5, -112, 100) + ByteArray(400) { (it % 100).toByte() }

    private fun id3v2(body: ByteArray, footer: Boolean = false): ByteArray {
        val size = ByteArray(4) { (body.size shr (7 * (3 - it)) and 0x7f).toByte() }
        val head = "ID3".toByteArray() + byteArrayOf(4, 0, if (footer) 0x10 else 0) + size
        // The footer repeats the header with its letters reversed.
        return head + body + if (footer) "3DI".toByteArray() + head.copyOfRange(3, 10) else ByteArray(0)
    }

    private fun id3v1() = "TAGSecret title".toByteArray().copyOf(128)

    /** An APEv2 tag with a header: 32 bytes, the items, then the footer whose size counts items and footer. */
    private fun ape(): ByteArray {
        val items = "Title\u0000Secret place".toByteArray()
        fun block(): ByteArray {
            val out = java.nio.ByteBuffer.allocate(32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put("APETAGEX".toByteArray()).putInt(2000).putInt(items.size + 32).putInt(1).putInt(Int.MIN_VALUE)
            return out.array()
        }
        return block() + items + block()
    }

    @Test
    fun mp3TagsAreRemovedAndOnlyTheFramesRemain() {
        val title = "TIT2 Secret title".toByteArray() + ByteArray(200)
        assertArrayEquals(frames, stripMp3Tags(id3v2(title) + frames + id3v1()))
        assertArrayEquals(frames, stripMp3Tags(id3v2(title, footer = true) + id3v2(title) + frames))
        assertArrayEquals(frames, stripMp3Tags(frames + ape() + id3v1()))
        // Appended tags: ID3v2.4 with its footer, and a Lyrics3 block whose six digits give its length.
        assertArrayEquals(frames, stripMp3Tags(frames + id3v2(title, footer = true) + id3v1()))
        val lyrics = "LYRICSBEGININD0000200AUT00006Secret"
        val block = (lyrics + "%06dLYRICS200".format(lyrics.length)).toByteArray()
        assertArrayEquals(frames, stripMp3Tags(frames + block + id3v1()))
        assertArrayEquals(frames, stripMp3Tags(frames))
    }

    @Test
    fun aTagLongerThanTheFileLeavesNothingRatherThanFailing() {
        val broken = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 127, 127, 127, 127, 1, 2)
        assertEquals(0, stripMp3Tags(broken).size)
        assertArrayEquals("ID3".toByteArray(), stripMp3Tags("ID3".toByteArray()))
    }

    @Test
    fun framesAreSampledEvenlyInsideTheVideo() {
        assertEquals(listOf(5_000L, 15_000L, 25_000L, 35_000L, 45_000L, 55_000L), frameTimes(60_000))
        assertTrue(frameTimes(7).all { it in 0..6 })
        // A very short video does not read the same moment twice.
        assertEquals(frameTimes(2).distinct(), frameTimes(2))
    }
}
