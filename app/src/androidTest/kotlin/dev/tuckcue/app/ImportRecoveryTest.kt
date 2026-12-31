package dev.tuckcue.app

import android.net.Uri
import java.io.File
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import dev.tuckcue.app.storage.BackupException
import dev.tuckcue.app.storage.Backup
import androidx.room3.withWriteTransaction
import android.system.Os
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

    private fun uri(path: String) = Uri.parse("content://dev.tuckcue.testshare/$path")

    private fun unique(extension: String) = "r${UUID.randomUUID().toString().take(8)}.$extension"

    /** How many of this process's descriptors point at the provider's file called [name]. */
    private fun openDescriptors(name: String) = File("/proc/self/fd").list().orEmpty().count {
        runCatching { Os.readlink("/proc/self/fd/$it") }.getOrNull()?.endsWith("/$name") == true
    }

    /** Lets stalled provider calls return, so their threads are free for the next test. */
    private fun releaseProvider() = targetContext.contentResolver.getType(uri("release/x"))

    private suspend fun TestLibrary.rows() = repository.items.all()

    private suspend fun TestLibrary.partialFiles() = attachmentDir.listFiles().orEmpty().filter { it.name.endsWith(".part") }

    @Test
    fun aStreamIsClosedWhenItsMetadataCannotBeStored(): Unit = runBlocking {
        TestLibrary().use { library ->
            val first = unique("png")
            val second = unique("png")
            library.failOn("UPDATE ON items WHEN NEW.title = '$second'")
            val importer = Importer(targetContext, library.repository, {})

            assertTrue(runCatching { importer.importUris(listOf(uri("ok/$first"), uri("ok/$second"))) }.isFailure)

            assertEquals(0, openDescriptors(first) + openDescriptors(second))
            assertEquals(listOf(CaptureStatus.FAILED, CaptureStatus.FAILED), library.rows().map { it.captureStatus })
        }
    }

    @Test
    fun aStreamIsClosedWhenCancelledWhileItsMetadataIsStored(): Unit = runBlocking {
        TestLibrary().use { library ->
            val name = unique("png")
            val importer = Importer(targetContext, library.repository, {})
            val scope = CoroutineScope(Dispatchers.Default)
            val job = scope.launch { importer.importUris(listOf(uri("slow/$name"))) }
            eventually { library.rows().size == 1 }
            // Holding the write lock makes the metadata write wait, after the stream has been opened.
            val release = CompletableDeferred<Unit>()
            val holder = scope.launch { library.db.withWriteTransaction { release.await() } }
            eventually(60_000) { openDescriptors(name) > 0 }
            delay(1_000)
            job.cancel()
            release.complete(Unit)
            job.join()
            holder.join()

            assertEquals(0, openDescriptors(name))
            assertEquals(CaptureStatus.FAILED, library.rows().single().captureStatus)
        }
    }

    @Test
    fun deletingAStalledFileLetsTheBatchFinishAndBackupRun(): Unit = runBlocking {
        TestLibrary().use { library ->
            val stalled = unique("mp4")
            val importer = Importer(targetContext, library.repository, {})
            val backup = Backup(library.repository, iterations = 10_000)
            suspend fun export() = runCatching { backup.export(ByteArrayOutputStream(), "synthetic passphrase".toCharArray()) }
            try {
                val job = CoroutineScope(Dispatchers.Default).async {
                    importer.importUris(listOf(uri("stall/$stalled"), uri("ok/${unique("png")}")))
                }
                eventually { library.rows().size == 2 }
                delay(2_000)
                assertTrue(export().exceptionOrNull() is BackupException)

                // What the Delete button does.
                val row = library.rows().first()
                library.repository.delete(row.id)
                importer.stop(row.id)

                val results = withTimeout(30_000) { job.await() }
                assertEquals(listOf(CaptureStatus.FAILED, CaptureStatus.SAVED), results.map { it.item.captureStatus })
                assertEquals(CaptureStatus.SAVED, library.rows().single().captureStatus)
                assertTrue(export().isSuccess)
            } finally {
                releaseProvider()
            }
            // The abandoned call has now returned a stream, which must not be kept.
            delay(3_000)
            assertEquals(0, openDescriptors(stalled))
        }
    }

    @Test
    fun aCooperativeProviderIsToldToCancel(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {})
            val job = CoroutineScope(Dispatchers.Default).async { importer.importUris(listOf(uri("cooperative/${unique("mp4")}"))) }
            eventually { library.rows().size == 1 }
            delay(2_000)
            importer.stop(library.rows().single().id)
            assertEquals(CaptureStatus.FAILED, withTimeout(30_000) { job.await() }.single().item.captureStatus)
            eventually { targetContext.contentResolver.getType(uri("signalled/x")) == "yes" }
            assertEquals(CaptureStatus.FAILED, library.rows().single().captureStatus)
        }
    }

    @Test
    fun aSourceThatGoesQuietMidCopyIsGivenUpOn(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {}, stallMillis = 2_000)
            try {
                // Not a child of the timeout: a copy stuck in a blocking read must fail the test, not hang it.
                val job = CoroutineScope(Dispatchers.Default).async {
                    importer.importUris(listOf(uri("trickle/${unique("mp4")}"), uri("ok/${unique("png")}")))
                }
                val result = withTimeout(30_000) { job.await() }
                assertEquals(listOf(CaptureStatus.FAILED, CaptureStatus.SAVED), result.map { it.item.captureStatus })
                assertTrue(result[0].item.analysisNote, "stopped sending" in result[0].item.analysisNote)
                assertTrue(library.partialFiles().isEmpty())
            } finally {
                releaseProvider()
            }
        }
    }

    @Test
    fun aDeclaredLengthEndsTheCopyEvenIfThePipeStaysOpen(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {}, stallMillis = 2_000)
            try {
                val job = CoroutineScope(Dispatchers.Default).async { importer.importUris(listOf(uri("bounded/${unique("mp4")}"))) }
                val result = withTimeout(30_000) { job.await() }.single().item
                assertEquals(result.analysisNote, CaptureStatus.SAVED, result.captureStatus)
                assertEquals(3L, result.sizeBytes)
            } finally {
                releaseProvider()
            }
        }
    }

    @Test
    fun providersThatNeverAnswerDoNotStopLaterImports(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {})
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                val stuck = List(5) { scope.async { importer.importUris(listOf(uri("stall/${unique("mp4")}"))) } }
                eventually { library.rows().size == 5 }
                delay(3_000)
                library.rows().forEach { importer.stop(it.id) }
                withTimeout(30_000) { stuck.forEach { it.await() } }
                // Their threads are still blocked in the provider.
                val later = scope.async { importer.importUris(listOf(uri("ok/${unique("png")}"))) }
                assertEquals(CaptureStatus.SAVED, withTimeout(30_000) { later.await() }.single().item.captureStatus)
            } finally {
                releaseProvider()
            }
        }
    }

    @Test
    fun aQuietCopyCanBeStopped(): Unit = runBlocking {
        TestLibrary().use { library ->
            val importer = Importer(targetContext, library.repository, {})
            try {
                val job = CoroutineScope(Dispatchers.Default).async { importer.importUris(listOf(uri("trickle/${unique("mp4")}"))) }
                eventually { library.partialFiles().isNotEmpty() }
                delay(1_000)
                importer.stop(library.rows().single().id)
                assertEquals(CaptureStatus.FAILED, withTimeout(10_000) { job.await() }.single().item.captureStatus)
                assertEquals(CaptureStatus.FAILED, library.rows().single().captureStatus)
                assertTrue(library.partialFiles().isEmpty())
            } finally {
                releaseProvider()
            }
        }
    }

    @Test
    fun stoppingTheShareSheetSettlesEveryRow(): Unit = runBlocking {
        app.ready.await()
        val run = UUID.randomUUID().toString().take(8)
        val started = System.currentTimeMillis()
        suspend fun mine() = app.repository.items.all().filter { it.createdAt >= started }
        try {
            val model = ShareViewModel(app)
            model.start(SharePayload(mime = "video/mp4", uris = listOf(uri("stall/a-$run.mp4"), uri("stall/b-$run.mp4"))))
            eventually { mine().size == 2 }
            delay(1_000)
            model.stop()
            eventually { mine().all { it.captureStatus == CaptureStatus.FAILED } }
            eventually { model.state.value.done }
            assertTrue(model.state.value.problem!!.startsWith("Stopped"))
        } finally {
            releaseProvider()
        }
        mine().forEach { app.repository.delete(it.id) }
    }
}
