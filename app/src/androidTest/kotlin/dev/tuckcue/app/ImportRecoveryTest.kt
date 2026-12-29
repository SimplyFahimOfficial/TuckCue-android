package dev.tuckcue.app

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.capture.SharePayload
import dev.tuckcue.app.capture.ShareViewModel
import dev.tuckcue.app.storage.CaptureStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ImportRecoveryTest {

    @Test
    fun everyFileHasARowWhileAProviderIsStillOpening(): Unit = runBlocking {
        app.ready.await()
        val run = UUID.randomUUID().toString().take(8)
        val started = System.currentTimeMillis()
        val uris = listOf("ok/a-$run.png", "slow/b-$run.png").map { Uri.parse("content://dev.tuckcue.testshare/$it") }
        ShareViewModel(app).start(SharePayload(mime = "image/png", uris = uris))

        // The second provider call blocks for 15 seconds; both rows must exist well before it returns.
        eventually(9_000) {
            app.repository.items.all().count { it.createdAt >= started && it.captureStatus == CaptureStatus.COPYING } == 2
        }
        fun mine(title: String) = run in title
        eventually(120_000) {
            app.repository.items.all().count { mine(it.title) && it.captureStatus != CaptureStatus.COPYING } == 2
        }
        app.repository.items.all().filter { mine(it.title) }.forEach { app.repository.delete(it.id) }
    }

    @Test
    fun aBatchIsRecordedWholeOrNotAtAllAndStreamsAreClosed(): Unit = runBlocking {
        TestLibrary().use { library ->
            var closed = 0
            library.failOn("INSERT ON items WHEN NEW.title = 'second.mp4'")
            val importer = Importer(targetContext, library.repository, {})
            val failure = runCatching {
                importer.saveFiles(listOf("first.mp4", "second.mp4").map { syntheticSource(it, onClose = { closed++ }) })
            }
            assertTrue(failure.isFailure)
            assertEquals(2, closed)
            assertEquals(0, library.repository.items.all().size)
            assertEquals(0, indexRows(library))
        }
    }

    @Test
    fun aCancelledBatchClosesEveryStreamAndLeavesNoRowCopying(): Unit = runBlocking {
        TestLibrary().use { library ->
            var closed = 0
            val importer = Importer(targetContext, library.repository, {})
            val job = CoroutineScope(Dispatchers.Default).launch {
                val slow = syntheticSource("first.mp4", onClose = { closed++ }) { delay(3_000) }
                importer.saveFiles(listOf(slow, syntheticSource("second.mp4", onClose = { closed++ })))
            }
            eventually { library.repository.items.all().size == 2 }
            job.cancelAndJoin()
            assertTrue("streams closed: $closed", closed >= 2)
            assertTrue(library.repository.items.all().none { it.captureStatus == CaptureStatus.COPYING })
        }
    }
}
