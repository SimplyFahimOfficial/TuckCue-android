package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.extract.MediaFile
import dev.tuckcue.app.extract.MediaProblem
import dev.tuckcue.app.extract.PdfPages
import dev.tuckcue.app.extract.durationMs
import dev.tuckcue.app.extract.videoFrame
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.Playback
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class MediaPlaybackTest {
    @Test
    fun anEncryptedRecordingPreparesAndPlaysFromWhereItWasSought(): Unit = runBlocking {
        app.ready.await()
        val stored = app.repository.attachments.write(wav(60).inputStream())
        val file = MediaFile(0, 0, stored.name, "synthetic.wav", "audio/wav", stored.size, Kind.AUDIO)
        fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
        lateinit var playback: Playback
        onMain { playback = Playback(app, file, 0) }
        try {
            eventually { playback.prepared }
            assertEquals(60_000L, playback.duration)
            onMain {
                playback.seekTo(40_000)
                playback.toggle()
            }
            // Past the mark well before playing from the start could reach it.
            eventually {
                onMain { playback.tick() }
                playback.position > 40_200
            }
            assertFalse(playback.failed)
        } finally {
            onMain { playback.release() }
            app.repository.attachments.delete(stored.name)
        }
    }

    @Test
    fun bytesThatAreNotMediaAreRefusedWithAReason(): Unit = runBlocking {
        TestLibrary().use { library ->
            val store = library.repository.attachments
            val stored = store.write(Random(2).nextBytes(50_000).inputStream())
            val file = MediaFile(1, 0, stored.name, "junk", null, stored.size, Kind.VIDEO)
            assertThrows(MediaProblem::class.java) { durationMs(store, file) }
            assertThrows(MediaProblem::class.java) { videoFrame(store, file, 0) }
            assertThrows(MediaProblem::class.java) { PdfPages(store, stored.name, stored.size).close() }
        }
    }
}
