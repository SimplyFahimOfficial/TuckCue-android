package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.Importer
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Reminder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** A second copy of a saved file is folded into it: all of that happens, or none of it. */
@RunWith(AndroidJUnit4::class)
class DuplicateMergeTest {
    private lateinit var library: TestLibrary
    private lateinit var importer: Importer
    private val repository get() = library.repository

    @Before fun setUp() {
        library = TestLibrary()
        importer = Importer(targetContext, repository, {})
    }

    @After fun tearDown() = library.close()

    private fun source(name: String = "same.mp4", duringCopy: suspend () -> Unit = {}) =
        syntheticSource(name, content = "identical bytes", duringCopy = duringCopy)

    private suspend fun original(caption: String? = "first note"): Item =
        importer.saveFiles(listOf(source()), caption).single().item

    private suspend fun unfinished() = repository.items.all().single { it.captureStatus == CaptureStatus.COPYING }

    private suspend fun remindOn(id: Long) =
        repository.reminders.insert(Reminder(itemId = id, text = "keep", startLocal = "2099-01-01T09:00", nextAt = 1))

    private fun files() = library.attachmentDir.listFiles().orEmpty().map { it.name }.sorted()

    private suspend fun found(text: String) = repository.search(text).second.map { it.id }

    /** The merge fails at [event]; the saved item and the new copy's row must both be as they were. */
    private fun failingAt(event: String): Unit = runBlocking {
        val twin = original()
        library.failOn(event)
        val result = importer.saveFiles(listOf(source { remindOn(unfinished().id) }), "second note").single()

        assertEquals(CaptureStatus.FAILED, result.item.captureStatus)
        val items = repository.items.all()
        assertEquals(2, items.size)
        val (kept, row) = items
        assertEquals(twin, kept)
        assertEquals("second note", row.body)
        assertEquals(CaptureStatus.FAILED, row.captureStatus)
        assertEquals("the reminder stays with its note", row.id, repository.reminders.all().single().itemId)
        assertEquals(listOf(twin.attachment), files())
        assertEquals(listOf(kept.id), found("first"))
        assertEquals(listOf(row.id), found("second"))
        assertEquals(2, indexRows(library))
    }

    @Test fun failureWhileMovingReminders() = failingAt("UPDATE OF itemId ON reminders")

    @Test fun failureWhileRemovingTheSecondRow() = failingAt("DELETE ON items")

    @Test fun failureWhileWritingTheKeptItem() =
        failingAt("UPDATE OF body ON items WHEN NEW.body LIKE '%second note%' AND OLD.body LIKE '%first note%'")

    @Test
    fun aSuccessfulMergeKeepsNotesReminderTitleAndIndex(): Unit = runBlocking {
        val twin = original()
        val result = importer.saveFiles(
            listOf(
                source {
                    val row = unfinished()
                    remindOn(row.id)
                    repository.edit(row.id, 5) { it.copy(title = "My own title", titleEdited = true, body = it.body) }
                },
            ),
            "second note",
        ).single()

        assertTrue(result.duplicate)
        val kept = repository.items.all().single()
        assertEquals("first note\n\nsecond note", kept.body)
        assertEquals("My own title", kept.title)
        assertTrue(kept.titleEdited)
        assertEquals(twin.revision + 1, kept.revision)
        assertEquals(kept, result.item)
        assertEquals(kept.id, repository.reminders.all().single().itemId)
        assertEquals(listOf(kept.id), found("second"))
        assertEquals(1, indexRows(library))
        assertEquals(listOf(twin.attachment), files())
    }

    @Test
    fun aRepeatedNoteIsNotAddedTwiceButAContainedWordIs(): Unit = runBlocking {
        original("Payment done")
        importer.saveFiles(listOf(source()), "Payment done")
        assertEquals("Payment done", repository.items.all().single().body)
        importer.saveFiles(listOf(source()), "Pay")
        importer.saveFiles(listOf(source()), "Pay")
        assertEquals("Payment done\n\nPay", repository.items.all().single().body)
    }

    @Test
    fun editsToTheSavedItemDuringTheCopyAreKept(): Unit = runBlocking {
        val twin = original()
        importer.saveFiles(listOf(source { repository.edit(twin.id, 9) { it.copy(body = "rewritten") } }), "second note")
        assertEquals("rewritten\n\nsecond note", repository.items.all().single().body)
    }

    @Test
    fun aSavedItemDeletedDuringTheCopyIsReplacedByTheNewRow(): Unit = runBlocking {
        val twin = original()
        val result = importer.saveFiles(listOf(source { repository.delete(twin.id) }), "second note").single()
        assertTrue(!result.duplicate)
        val kept = repository.items.all().single()
        assertEquals(CaptureStatus.SAVED, kept.captureStatus)
        assertEquals("second note", kept.body)
        assertEquals(listOf(kept.attachment), files())
    }

    @Test
    fun aLostOriginalFileIsReplacedByTheIdenticalCopy(): Unit = runBlocking {
        val twin = original()
        File(library.attachmentDir, twin.attachment!!).delete()
        importer.saveFiles(listOf(source()))
        val kept = repository.items.all().single()
        assertEquals(twin.id, kept.id)
        assertEquals("identical bytes", repository.attachments.read(kept.attachment!!).use { it.readBytes() }.decodeToString())
    }

    /** [saved] is the owner's setting on the saved item, [chosen] one made on the new row while it copied. */
    private fun privacyAfterMerge(saved: Privacy?, chosen: Privacy?): Privacy = runBlocking {
        TestLibrary().use { fresh ->
            val importer = Importer(targetContext, fresh.repository, {})
            val twin = importer.saveFiles(listOf(source())).single().item
            saved?.let { privacy -> fresh.repository.modify(twin.id) { it.copy(privacy = privacy) } }
            importer.saveFiles(
                listOf(
                    source {
                        val row = fresh.repository.items.all().single { it.captureStatus == CaptureStatus.COPYING }
                        chosen?.let { privacy -> fresh.repository.modify(row.id) { it.copy(privacy = privacy) } }
                    },
                ),
            )
            fresh.repository.items.all().single().privacy
        }
    }

    @Test
    fun theStrictestChosenPrivacyWinsAndADefaultDoesNotOverrideAChoice() {
        assertEquals(Privacy.PUBLIC, privacyAfterMerge(saved = Privacy.PUBLIC, chosen = null))
        assertEquals(Privacy.PRIVATE, privacyAfterMerge(saved = Privacy.PUBLIC, chosen = Privacy.PRIVATE))
        assertEquals(Privacy.PRIVATE, privacyAfterMerge(saved = Privacy.PRIVATE, chosen = Privacy.PUBLIC))
        assertEquals(Privacy.PREVIEW, privacyAfterMerge(saved = null, chosen = Privacy.PUBLIC))
    }
}
