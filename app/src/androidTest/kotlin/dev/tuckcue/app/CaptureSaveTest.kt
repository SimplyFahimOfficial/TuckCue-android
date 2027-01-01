package dev.tuckcue.app

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.extract.MediaTemp
import dev.tuckcue.app.storage.Kind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import dev.tuckcue.app.storage.Backup
import java.io.ByteArrayOutputStream

/** A finished recording or photo is the only copy until it is saved. */
@RunWith(AndroidJUnit4::class)
class CaptureSaveTest {
    private val dir = File(targetContext.cacheDir, "capture-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val bytes = wav(1)

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun recording(name: String = "Recording synthetic.m4a") = File(dir, name).apply { writeBytes(bytes) }

    private fun TestLibrary.importer(free: Long? = null): Importer {
        val context = if (free == null) targetContext else object : ContextWrapper(targetContext) {
            override fun getFilesDir() = object : File(targetContext.filesDir.path) {
                override fun getUsableSpace() = free
            }
        }
        return Importer(context, repository, {})
    }

    @Test
    fun withoutSpaceTheRecordingIsKeptAndSavedLaterOnce(): Unit = runBlocking {
        TestLibrary().use { library ->
            val file = recording()
            assertTrue(runCatching { library.importer(free = 0).saveCapture(file) }.isFailure)
            assertArrayEquals(bytes, file.readBytes())
            assertTrue(library.repository.items.all().isEmpty())

            val importer = library.importer()
            val item = importer.saveCapture(file)!!
            assertEquals("Recording synthetic.m4a", item.title)
            assertEquals(Kind.AUDIO, item.kind)
            assertFalse(file.exists())
            assertNull(importer.saveCapture(file))
            // The process stopped after saving and before deleting: the same bytes are not imported again.
            importer.saveCapture(recording())
            assertEquals(1, library.repository.items.all().size)
        }
    }

    @Test
    fun aFailedSaveKeepsTheFileAndLeavesNothingBehind(): Unit = runBlocking {
        TestLibrary().use { library ->
            val file = recording()
            library.failOn("INSERT ON items")
            val importer = library.importer()
            repeat(2) {
                val told = importer.saveWaitingCaptures(dir)!!
                assertTrue(told, "kept on this phone" in told)
            }
            assertArrayEquals(bytes, file.readBytes())
            assertTrue(library.repository.items.all().isEmpty())
            assertTrue(library.attachmentDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun anExportCountsWaitingCapturesAndDiscardingRemovesOnlyThoseChosen(): Unit = runBlocking {
        TestLibrary().use { library ->
            val first = recording("a.m4a")
            val second = recording("b.m4a")
            suspend fun waiting() = Backup(library.repository, iterations = 10_000, pending = dir)
                .export(ByteArrayOutputStream(), "synthetic passphrase".toCharArray()).unsavedCaptures
            assertEquals(2, waiting())
            library.importer().discardCaptures(listOf(first))
            assertFalse(first.exists())
            assertTrue(second.exists())
            assertEquals(1, waiting())
        }
    }

    @Test
    fun theStartupSweepTakesOnlyTheRecordingStillBeingMade() {
        val pending = MediaTemp.pending(targetContext).apply { mkdirs() }
        val unfinished = File(pending, "${UUID.randomUUID()}.m4a${MediaTemp.PART}").apply { writeBytes(bytes) }
        val finished = File(pending, "${UUID.randomUUID()}.m4a").apply { writeBytes(bytes) }
        try {
            assertTrue(finished in MediaTemp.finished(pending))
            assertFalse(unfinished in MediaTemp.finished(pending))
            MediaTemp.sweep(targetContext)
            assertFalse(unfinished.exists())
            assertTrue(finished.exists())
        } finally {
            unfinished.delete()
            finished.delete()
        }
    }

    @Test
    fun theStartupSweepLeavesWaitingCaptures() {
        val title = "Photo ${UUID.randomUUID()}.jpg"
        val first = MediaTemp.keep(targetContext, recording("a"), title)
        val second = MediaTemp.keep(targetContext, recording("b"), title)
        try {
            assertFalse(first == second)
            MediaTemp.sweep(targetContext)
            assertTrue(first.exists())
            assertTrue(second.exists())
        } finally {
            first.delete()
            second.delete()
        }
    }
}
