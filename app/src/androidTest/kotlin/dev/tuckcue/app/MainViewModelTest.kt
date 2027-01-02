package dev.tuckcue.app

import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Source
import kotlinx.coroutines.flow.first
import dev.tuckcue.app.storage.ItemCollection
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.MainViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@RunWith(AndroidJUnit4::class)
class MainViewModelTest {
    private val run = UUID.randomUUID().toString().take(8)

    /** Holds back the model's work until [release], so typing can happen while a save is pending. */
    private class Gate : CoroutineDispatcher() {
        @Volatile var holding = false
        private val held = ArrayList<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(held) {
                if (holding) {
                    held += block
                    return
                }
            }
            Dispatchers.Default.dispatch(context, block)
        }

        fun release() {
            val queued = synchronized(held) { holding = false; held.toList().also { held.clear() } }
            queued.forEach { Dispatchers.Default.dispatch(EmptyCoroutineContext, it) }
        }
    }

    private val job = Job()
    private val gate = Gate()
    private val actions = CoroutineScope(job + gate)

    private fun model(saved: SavedStateHandle = SavedStateHandle()) = MainViewModel(app, saved, actions)

    /** Waits for everything the model launched. */
    private suspend fun settle() {
        while (job.children.any()) job.children.forEach { it.join() }
    }

    private suspend fun mine() = app.repository.items.all().filter { run in it.body || run in it.title }

    @After
    fun cleanUp() = runBlocking {
        gate.release()
        settle()
        mine().forEach { app.repository.delete(it.id) }
    }

    @Test
    fun aSaveFinishingAfterMoreTypingKeepsTheNewText(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        model.setDraft("first $run")
        gate.holding = true
        model.saveDraft(Kind.NOTE)
        model.setDraft("typed while saving $run")
        gate.release()
        settle()
        assertEquals("typed while saving $run", model.draft.text)
        assertEquals(listOf("first $run"), mine().map { it.body })
    }

    @Test
    fun aVeryLongDraftStaysOutOfSavedStateAndStillComesBack(): Unit = runBlocking {
        app.ready.await()
        val saved = SavedStateHandle()
        val first = model(saved)
        val long = "$run " + "x".repeat(200_000)
        first.setDraft(long)
        assertNull(saved.get<String>("draftText"))
        settle()
        // What a new process does: saved state has no text, so the stored draft is read.
        val next = model(saved)
        eventually { next.draft.text == long }
        next.setDraft("")
        settle()
    }

    @Test
    fun aFinishedSaveClearsTheComposer(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        model.setDraft("task $run")
        model.saveDraft(Kind.TASK)
        settle()
        assertEquals("", model.draft.text)
        assertEquals(listOf(Kind.TASK), mine().map { it.kind })
    }

    @Test
    fun pressingSaveTwiceSavesOnce(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        model.setDraft("once $run")
        gate.holding = true
        model.saveDraft(Kind.NOTE)
        assertEquals(model.draft.revision, model.savingRevision.value)
        model.saveDraft(Kind.NOTE)
        model.saveDraft(Kind.TASK)
        gate.release()
        settle()
        assertEquals(1, mine().size)
        assertEquals(null, model.savingRevision.value)
    }

    @Test
    fun theSameTextTypedAgainIsSavedAgain(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        repeat(2) {
            model.setDraft("same $run")
            model.saveDraft(Kind.NOTE)
            settle()
            assertEquals("", model.draft.text)
        }
        assertEquals(2, mine().size)
    }

    @Test
    fun retypingTheSubmittedTextWhileSavingKeepsIt(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        model.setDraft("draft $run")
        gate.holding = true
        model.saveDraft(Kind.NOTE)
        // Deleted and typed back: the same words, but typed after the save started.
        model.setDraft("")
        model.setDraft("draft $run")
        gate.release()
        settle()
        assertEquals("draft $run", model.draft.text)
    }

    @Test
    fun theDraftSurvivesTheProcessBeingRecreated(): Unit = runBlocking {
        app.ready.await()
        val saved = SavedStateHandle()
        val first = model(saved)
        // Its restore of an earlier composer text finishes first; then type on the main thread, as the UI does.
        settle()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { first.setDraft("half written $run") }
        // What the system restores into a new process: the saved values, nothing else.
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
        val second = model(restored)
        assertEquals(first.draft, second.draft)
        second.saveDraft(Kind.NOTE)
        settle()
        assertEquals("", second.draft.text)
        assertEquals(listOf("half written $run"), mine().map { it.body })
    }

    @Test
    fun readAgainLeavesAFailedCaptureAndItsReason(): Unit = runBlocking {
        app.ready.await()
        val reason = "Access to the file was denied or has expired. Share it again."
        val row = app.repository.insert(
            Item(
                kind = Kind.VIDEO, title = "lost $run", captureStatus = CaptureStatus.FAILED,
                analysisStatus = AnalysisStatus.UNSUPPORTED, analysisNote = reason, createdAt = 1,
            ),
        )
        model().retryAnalysis(row.id)
        settle()
        val after = app.repository.items.get(row.id)!!
        assertEquals(reason, after.analysisNote)
        assertEquals(AnalysisStatus.UNSUPPORTED, after.analysisStatus)
    }

    @Test
    fun sixtyPickedFilesAreAllSaved(): Unit = runBlocking {
        app.ready.await()
        val model = model()
        model.import(List(60) { Uri.parse("content://dev.tuckcue.testshare/ok/$run-$it.png") })
        settle()
        val rows = mine()
        assertEquals(60, rows.size)
        assertTrue(rows.all { it.captureStatus == CaptureStatus.SAVED })
        assertEquals("Saved 60 of 60.", model.message.value)
    }

    private suspend fun myNote() = app.repository.insert(Item(kind = Kind.NOTE, title = "item $run", body = "item $run", createdAt = 1))

    @Test
    fun theItemIsStillThereWhileAScreenOpenedFromItIsInFront(): Unit = runBlocking {
        app.ready.await()
        val item = myNote()
        val model = model()
        val watching = launch(Dispatchers.Default) { model.detail.collect {} }
        try {
            model.open(Route.item(item.id))
            eventually { model.detail.value[item.id]?.item?.id == item.id }
            model.open(Route.edit(item.id))
            // Long enough for an emptied state to arrive.
            delay(500)
            assertEquals(item.id, model.detail.value[item.id]?.item?.id)
        } finally {
            watching.cancel()
        }
    }

    @Test
    fun anIgnoredSuggestionCanBeBroughtBack(): Unit = runBlocking {
        app.ready.await()
        val item = myNote()
        app.repository.items.addFacts(
            listOf(Fact(itemId = item.id, type = FactType.ACTION, value = NO_DAY, quote = "call", text = "call", low = true)),
        )
        val before = app.repository.items.facts(item.id).single { it.quote == "call" }
        suspend fun now() = app.repository.items.fact(before.id)
        val model = model()
        model.dismiss(before.id)
        settle()
        assertEquals(FactState.DISMISSED, now()?.state)
        model.undoable.value!!.second()
        settle()
        assertEquals(before, now())
    }

    @Test
    fun undoingABulkRemovalPutsTheCollectionBackInItsOrder(): Unit = runBlocking {
        app.ready.await()
        val library = app.repository.library
        val collection = library.insert(ItemCollection(name = "collection $run"))
        val ids = (1..3).map { app.repository.insert(Item(kind = Kind.NOTE, title = "item $it $run", body = "item $it $run", createdAt = it.toLong())).id }
        ids.forEach { library.join(collection, it) }
        app.repository.reorder(collection, ids)
        val model = model()
        try {
            model.removeFromCollection(listOf(ids[0], ids[1]), collection)
            settle()
            model.undoable.value!!.second()
            settle()
            assertEquals(ids, app.repository.items.observeInCollection(collection, 10).first().map { it.id })
        } finally {
            app.repository.deleteCollection(collection)
        }
    }

    @Test
    fun aSearchResultKeepsItsLinkPreview(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            val link = repository.insert(Item(kind = Kind.URL, title = "quokkaline page", sourceUrl = "https://example.com/a", createdAt = 1))
            val picture = repository.attachments.write("synthetic".byteInputStream())
            repository.online.put(Source(link.id, LinkState.ARTICLE, url = link.sourceUrl!!, imageFile = picture.name))
            val found = repository.search("quokkaline", literal = true).second
            assertEquals(listOf(picture.name), repository.listed(found).map { it.thumbnail })
        }
    }

    @Test
    fun aStoredFileCanBeSavedOut(): Unit = runBlocking {
        app.ready.await()
        val stored = app.repository.attachments.write("synthetic document $run".byteInputStream())
        val out = java.io.File(app.cacheDir, "copy-$run.docx")
        try {
            val model = model()
            model.saveCopy(stored.name, Uri.fromFile(out))
            settle()
            assertEquals("synthetic document $run", out.readText())
        } finally {
            out.delete()
            app.repository.attachments.delete(stored.name)
        }
    }
}
