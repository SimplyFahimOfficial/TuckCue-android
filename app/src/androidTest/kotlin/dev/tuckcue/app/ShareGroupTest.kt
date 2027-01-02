package dev.tuckcue.app

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.EntryState
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Files shared together stay listed together, each with how it went, and a failed one can be tried again. */
@RunWith(AndroidJUnit4::class)
class ShareGroupTest {
    private val run = UUID.randomUUID().toString().take(8)
    private fun uri(behaviour: String, name: String) = Uri.parse("content://dev.tuckcue.testshare/$behaviour/$run-$name")

    @Test
    fun aFailedFileOfAShareIsRetriedInPlace(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val importer = Importer(targetContext, repository, {})
            val results = importer.importUris(listOf(uri("ok", "a.png"), uri("missing", "b.pdf")))
            val batch = importer.group(results)
            suspend fun states() = repository.online.entries(batch).map { it.state }
            assertEquals(listOf(EntryState.SAVED, EntryState.FAILED), states())
            repository.online.observeBatches().first().single().let { assertEquals(2 to 1, it.files to it.failed) }
            // A record of files has no addresses to queue again.
            repository.online.retryFailed(batch)
            assertEquals(listOf(EntryState.SAVED, EntryState.FAILED), states())

            val saved = importer.retry(uri("ok", "b.pdf"), null, null, results[1], batch)
            assertEquals(CaptureStatus.SAVED, saved.item.captureStatus)
            assertEquals(listOf(EntryState.SAVED, EntryState.SAVED), states())
            assertEquals(saved.item.id, repository.online.entries(batch)[1].itemId)
            assertEquals(setOf(results[0].item.id, saved.item.id), repository.items.all().map { it.id }.toSet())
            // Deleting an item takes its name out of the record.
            repository.delete(saved.item.id)
            assertEquals(listOf(EntryState.SAVED), states())
        }
    }
}
