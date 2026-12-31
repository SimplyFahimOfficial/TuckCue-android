package dev.tuckcue.app

import android.net.Uri
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.capture.Saved
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Files that arrive incomplete are never saved, and batches of any size are imported whole. */
@RunWith(AndroidJUnit4::class)
class ImportIntegrityTest {
    private val run = UUID.randomUUID().toString().take(8)

    private fun uri(behaviour: String, name: String) = Uri.parse("content://dev.tuckcue.testshare/$behaviour/$run-$name")

    private fun content(name: String) = "synthetic bytes of $run-$name".toByteArray()

    /** Descriptors this process holds on the provider's files from this run. */
    private fun openFiles() = File("/proc/self/fd").list().orEmpty().count {
        runCatching { Os.readlink("/proc/self/fd/$it") }.getOrNull()?.contains("/$run-") == true
    }

    private suspend fun import(library: TestLibrary, uris: List<Uri>, onSaved: (Saved) -> Unit = {}) =
        Importer(targetContext, library.repository, {}).importUris(uris, onSaved = onSaved)

    private fun TestLibrary.files() = attachmentDir.listFiles().orEmpty().toList()

    private fun assertFailed(saved: Saved, reason: String) {
        assertEquals(saved.item.title, CaptureStatus.FAILED, saved.item.captureStatus)
        assertTrue(saved.item.analysisNote, reason in saved.item.analysisNote)
        assertEquals(null, saved.item.attachment)
    }

    @Test
    fun aPipeThatEndsBeforeItsReportedSizeIsNotSaved(): Unit = runBlocking {
        TestLibrary().use { library ->
            val saved = import(library, listOf(uri("short", "a.mp4"))).single()
            assertFailed(saved, "arrived")
            assertFailed(Saved(library.repository.items.get(saved.item.id)!!), "Share it again")
            assertTrue("no stored or partial file", library.files().isEmpty())
        }
    }

    @Test
    fun aDescriptorThatEndsBeforeItsOwnLengthIsNotSaved(): Unit = runBlocking {
        TestLibrary().use { library ->
            assertFailed(import(library, listOf(uri("shortbounded", "a.mp4"))).single(), "arrived")
            assertTrue(library.files().isEmpty())
        }
    }

    @Test
    fun anEmptyFileIsNotSaved(): Unit = runBlocking {
        TestLibrary().use { library ->
            assertFailed(import(library, listOf(uri("empty", "a.png"))).single(), "empty")
            assertTrue(library.files().isEmpty())
        }
    }

    @Test
    fun completeFilesAreSavedWhateverTheAppReportsForARegularFile(): Unit = runBlocking {
        TestLibrary().use { library ->
            // A pipe with no reported size, and regular files whose reported size is wrong both ways.
            val names = listOf("unknownpipe" to "a.mp4", "bigger" to "b.mp4", "smaller" to "c.mp4", "ok" to "d.mp4")
            val saved = import(library, names.map { (behaviour, name) -> uri(behaviour, name) })
            saved.zip(names).forEach { (result, name) ->
                assertEquals(name.first, CaptureStatus.SAVED, result.item.captureStatus)
                assertEquals(name.first, content(name.second).size.toLong(), result.item.sizeBytes)
            }
            assertEquals(4, library.files().size)
        }
    }

    @Test
    fun a49FileBatchIsSavedWhole() = batch(49)

    @Test
    fun a50FileBatchIsSavedWhole() = batch(50)

    @Test
    fun a51FileBatchIsSavedWhole() = batch(51)

    @Test
    fun a60FileBatchIsSavedWhole() = batch(60)

    @Test
    fun a130FileBatchIsSavedWhole() = batch(130)

    /** Every file is saved, and no more than 50 provider streams are open at once. */
    private fun batch(count: Int): Unit = runBlocking {
        TestLibrary().use { library ->
            val mostOpen = AtomicInteger()
            val saved = import(library, List(count) { uri("ok", "$it.png") }) { mostOpen.accumulateAndGet(openFiles(), ::maxOf) }
            assertEquals(count, saved.size)
            assertEquals(List(count) { CaptureStatus.SAVED }, saved.map { it.item.captureStatus })
            assertEquals(count, library.repository.items.all().count { it.captureStatus == CaptureStatus.SAVED })
            assertEquals(count, library.files().size)
            assertTrue("open at once: ${mostOpen.get()}", mostOpen.get() in 1..50)
            assertEquals(0, openFiles())
        }
    }

    @Test
    fun aLargeBatchWithMixedFailuresReportsEachFileOnItsOwn(): Unit = runBlocking {
        TestLibrary().use { library ->
            val behaviours = List(75) {
                when {
                    it % 10 == 3 -> "denied"
                    it % 10 == 7 -> "short"
                    it == 52 -> "missing"
                    else -> "ok"
                }
            }
            val saved = import(library, behaviours.mapIndexed { i, behaviour -> uri(behaviour, "$i.png") })
            saved.zip(behaviours).forEach { (result, behaviour) ->
                val expected = if (behaviour == "ok") CaptureStatus.SAVED else CaptureStatus.FAILED
                assertEquals("$behaviour ${result.item.title}", expected, result.item.captureStatus)
            }
            val rows = library.repository.items.all()
            assertEquals(75, rows.size)
            assertEquals(behaviours.count { it == "ok" }, rows.count { it.captureStatus == CaptureStatus.SAVED })
            assertEquals(behaviours.count { it == "ok" }, library.files().size)
            assertTrue(rows.none { it.captureStatus == CaptureStatus.COPYING })
            assertEquals(0, openFiles())
        }
    }

    @Test
    fun cancellingALargeBatchSettlesEveryRowAndClosesEveryStream(): Unit = runBlocking {
        TestLibrary().use { library ->
            val saved = AtomicInteger()
            lateinit var job: kotlinx.coroutines.Job
            job = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.LAZY) {
                // Cancelled once the first group is saved, before the second one is opened.
                import(library, List(120) { uri("ok", "$it.png") }) { if (saved.incrementAndGet() == 50) job.cancel() }
            }
            job.start()
            job.join()
            val rows = library.repository.items.all()
            assertEquals(120, rows.size)
            assertTrue(rows.none { it.captureStatus == CaptureStatus.COPYING })
            assertEquals(50, rows.count { it.captureStatus == CaptureStatus.SAVED })
            assertTrue(rows.filter { it.captureStatus == CaptureStatus.FAILED }.all { "Share it again" in it.analysisNote })
            assertEquals(50, library.files().size)
            assertEquals(0, openFiles())
        }
    }

    @Test
    fun aProcessKilledAfterRecordingLeavesAShareAgainRowForEveryFile(): Unit = runBlocking {
        TestLibrary().use { library ->
            // The first file takes 15 seconds to open, so the rest of the batch waits behind it.
            val uris = listOf(uri("slow", "0.png")) + List(59) { uri("ok", "${it + 1}.png") }
            val batch = async(Dispatchers.Default) { import(library, uris) }
            eventually(10_000) { library.repository.items.all().size == 60 }
            val recorded = library.repository.items.all()
            assertTrue(recorded.all { it.captureStatus == CaptureStatus.COPYING })
            // What the next process does at start for rows the dead one left behind.
            Importer(targetContext, library.repository, {}).failInterrupted(recorded.maxOf(Item::createdAt) + 1)
            val after = library.repository.items.all()
            assertEquals(60, after.size)
            assertTrue(after.all { it.captureStatus == CaptureStatus.FAILED && "Share it again" in it.analysisNote })
            batch.cancelAndJoin()
        }
    }
}
