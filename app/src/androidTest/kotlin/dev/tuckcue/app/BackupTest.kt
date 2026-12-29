package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Reminder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BackupTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository
    private val passphrase = "synthetic passphrase".toCharArray()

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private suspend fun note(body: String) = repository.insert(Item(kind = Kind.NOTE, title = body, body = body, createdAt = 1))

    private suspend fun remind(itemId: Long, text: String) =
        repository.reminders.insert(Reminder(itemId = itemId, text = text, startLocal = "2099-01-01T09:00", nextAt = Long.MAX_VALUE / 2))

    private fun backup() = Backup(repository, iterations = 10_000)

    private suspend fun restoredContents(archive: ByteArray): Pair<List<String>, List<String>> = TestLibrary().use { clean ->
        Backup(clean.repository).restore(archive.inputStream(), passphrase)
        clean.repository.items.all().map { it.body } to clean.repository.reminders.all().map { it.text }
    }

    @Test
    fun anExportDuringAnImportIsRefusedAndWritesNothing(): Unit = runBlocking {
        val importer = Importer(targetContext, repository, {})
        var refusal: Throwable? = null
        var written = -1
        importer.saveFiles(
            listOf(
                syntheticSource("video.mp4") {
                    remind(repository.items.all().single().id, "on the copying file")
                    val out = ByteArrayOutputStream()
                    refusal = runCatching { backup().export(out, passphrase) }.exceptionOrNull()
                    written = out.size()
                },
            ),
            "caption",
        )
        assertTrue(refusal.toString(), refusal is BackupException && "still being imported" in refusal!!.message!!)
        assertEquals(0, written)

        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        assertEquals(listOf("caption") to listOf("on the copying file"), restoredContents(archive))
    }

    /** Runs [duringExport] on another thread once the archive has started to be written. */
    private class Interfering(private val duringExport: suspend () -> Unit) : OutputStream() {
        val bytes = ByteArrayOutputStream()
        private var job: Job? = null
        val finished = CountDownLatch(1)

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (job == null) {
                job = GlobalScope.launch(Dispatchers.Default) {
                    duringExport()
                    finished.countDown()
                }
                // Later writes must not be held up by the export.
                assertTrue("a write was blocked by the export", finished.await(20, TimeUnit.SECONDS))
            }
            bytes.write(b, off, len)
        }
    }

    @Test
    fun theArchiveIsOneSnapshotAndReportsWhatWasAddedLater(): Unit = runBlocking {
        val kept = note("kept")
        remind(kept.id, "original reminder")
        val doomed = note("deleted during export")
        remind(doomed.id, "reminder of the deleted one")
        val out = Interfering {
            repository.delete(doomed.id)
            val late = note("added during export")
            remind(late.id, "late reminder")
            repository.edit(kept.id, 99) { it.copy(body = "edited during export") }
        }
        val report = backup().export(out, passphrase)

        assertEquals(1, report.addedSinceStart)
        val (bodies, reminders) = restoredContents(out.bytes.toByteArray())
        assertEquals(listOf("kept", "deleted during export"), bodies)
        assertEquals(listOf("original reminder", "reminder of the deleted one"), reminders)
    }

    @Test
    fun aFileDeletedDuringTheExportIsNotRestoredAsABrokenItem(): Unit = runBlocking {
        note("stays")
        val stored = repository.attachments.write("deleted bytes".byteInputStream())
        val doomed = repository.insert(
            Item(kind = Kind.FILE, title = "doomed", body = "doomed", attachment = stored.name, sha256 = stored.sha256, createdAt = 1),
        )
        val out = Interfering { repository.delete(doomed.id) }
        assertEquals(0, backup().export(out, passphrase).unreadableFiles)
        assertEquals(listOf("stays") to emptyList<String>(), restoredContents(out.bytes.toByteArray()))
    }

    @Test
    fun aFailedCaptureKeepsItsNoteAndReminder(): Unit = runBlocking {
        val failed = repository.insert(
            Item(kind = Kind.VIDEO, title = "lost", body = "its caption", captureStatus = CaptureStatus.FAILED, createdAt = 1),
        )
        remind(failed.id, "still wanted")
        val archive = ByteArrayOutputStream().also { backup().export(it, passphrase) }.toByteArray()
        assertEquals(listOf("its caption") to listOf("still wanted"), restoredContents(archive))
    }

    @Test
    fun anInterruptedExportIsNotRestorableAndLeavesNoScratchFile(): Unit = runBlocking {
        // Random, so the ZIP cannot compress it below the point where the output fails.
        val stored = repository.attachments.write(java.util.Random(1).let { r -> ByteArray(600_000).also(r::nextBytes) }.inputStream())
        repository.insert(Item(kind = Kind.FILE, title = "big", attachment = stored.name, sha256 = stored.sha256, createdAt = 1))
        val partial = ByteArrayOutputStream()
        val breaking = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (partial.size() + len > 100_000) throw IOException("synthetic: storage full")
                partial.write(b, off, len)
            }
        }
        assertThrows(IOException::class.java) { runBlocking { backup().export(breaking, passphrase) } }
        assertTrue(targetContext.cacheDir.listFiles().orEmpty().none { it.name.startsWith("snapshot") })
        assertEquals(1, repository.items.all().size)

        TestLibrary().use { clean ->
            assertThrows(BackupException::class.java) {
                runBlocking { Backup(clean.repository).restore(partial.toByteArray().inputStream(), passphrase) }
            }
            assertEquals(0, clean.repository.items.all().size)
            assertTrue(clean.attachmentDir.listFiles().orEmpty().isEmpty())
        }
    }
}
