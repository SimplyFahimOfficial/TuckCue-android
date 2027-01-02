package dev.tuckcue.app

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.EditDraft
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.EditorState
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick

/** Draft writes and editor loads in chosen orders, plus the editor screen itself. */
@RunWith(AndroidJUnit4::class)
class EditorSessionTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private val run = UUID.randomUUID().toString().take(8)
    private val job = Job()
    private val stepper = Stepper()
    private val made = mutableListOf<Long>()

    @Before fun setUp(): Unit = runBlocking { app.ready.await() }

    @After
    fun cleanUp(): Unit = runBlocking {
        stepper.release()
        settle()
        app.repository.items.all().filter { it.id in made || run in it.body }.forEach { app.repository.delete(it.id) }
    }

    private fun model() = MainViewModel(app, SavedStateHandle(), CoroutineScope(job + stepper))

    private fun settle() = runBlocking {
        while (job.children.any()) job.children.forEach { it.join() }
        compose.waitForIdle()
    }

    private fun note(body: String): Item = runBlocking {
        app.repository.insert(Item(kind = Kind.NOTE, title = body, body = body, createdAt = 1)).also { made += it.id }
    }

    private fun MainViewModel.edit(id: Long): EditorState {
        startEditing(id)
        compose.waitUntil(30_000) { editor?.itemId == id }
        settle()
        return editor!!
    }

    private fun draft(id: Long) = runBlocking { app.repository.library.draft(id)?.body }

    private fun body(id: Long) = runBlocking { app.repository.items.get(id)!!.body }

    @Test
    fun writesRunningOutOfOrderKeepTheNewestText() {
        val item = note("order $run")
        val model = model()
        val session = model.edit(item.id)
        stepper.holding = true
        model.keepDraft(session, item.title, item.body)
        model.keepDraft(session, item.title, "newer $run")
        stepper.release(reversed = true)
        settle()
        assertEquals("newer $run", draft(item.id))
    }

    @Test
    fun revertingTheTextDropsTheDraftWhateverOrderTheWritesRun() {
        val item = note("revert $run")
        val model = model()
        val session = model.edit(item.id)
        stepper.holding = true
        model.keepDraft(session, item.title, "changed $run")
        model.keepDraft(session, item.title, item.body)
        stepper.release(reversed = true)
        settle()
        assertNull(draft(item.id))
    }

    @Test
    fun switchingNotesKeepsThePendingText() {
        val a = note("a $run")
        val b = note("b $run")
        val model = model()
        val first = model.edit(a.id)
        stepper.holding = true
        model.keepDraft(first, a.title, "typed in a $run")
        model.startEditing(b.id)
        stepper.release(reversed = true)
        settle()
        assertEquals("typed in a $run", draft(a.id))
        assertNull(draft(b.id))
    }

    @Test
    fun aLateWriteFromOneEditorStaysWithItsOwnItem() {
        val a = note("a2 $run")
        val b = note("b2 $run")
        val model = model()
        val first = model.edit(a.id)
        model.edit(b.id)
        // The outgoing screen's last flush, arriving after the next editor opened.
        model.keepDraft(first, a.title, "late $run")
        settle()
        assertEquals("late $run", draft(a.id))
        assertNull(draft(b.id))
    }

    @Test
    fun aSlowLoadNeverReplacesANewerRequest() {
        val a = note("a3 $run")
        val b = note("b3 $run")
        val model = model()
        stepper.holding = true
        model.startEditing(a.id)
        model.startEditing(b.id)
        stepper.release(reversed = true)
        settle()
        assertEquals(b.id, model.editor?.itemId)
    }

    @Test
    fun returningToAnEditorShowsWhatWasTypedEvenBeforeItWasWritten() {
        val a = note("a4 $run")
        val b = note("b4 $run")
        val model = model()
        val first = model.edit(a.id)
        model.typed(first, a.title, "not yet written $run")
        model.edit(b.id)
        assertEquals("not yet written $run", model.edit(a.id).body)
        assertEquals("not yet written $run", draft(a.id))
    }

    @Test
    fun returningToAnUneditedEditorReadsTheItemAgain() {
        val a = note("a5 $run")
        val b = note("b5 $run")
        val model = model()
        model.edit(a.id)
        model.edit(b.id)
        runBlocking { app.repository.edit(a.id, 2) { it.copy(body = "changed elsewhere $run") } }
        assertEquals("changed elsewhere $run", model.edit(a.id).body)
    }

    @Test
    fun doneAppliesTheTextAndNoPendingWriteBringsTheDraftBack() {
        val item = note("done $run")
        val model = model()
        val session = model.edit(item.id)
        stepper.holding = true
        model.keepDraft(session, item.title, "first $run")
        model.finishEditing(session, item.title, "final $run")
        model.keepDraft(session, item.title, "final $run")
        stepper.release(reversed = true)
        settle()
        assertEquals("final $run", body(item.id))
        assertNull(draft(item.id))
    }

    @Test
    fun textTypedWhileDoneIsSavingIsKeptAsAnUnsavedEdit() {
        val item = note("during $run")
        val model = model()
        val session = model.edit(item.id)
        stepper.holding = true
        model.finishEditing(session, item.title, "saved $run")
        // Runs the save until it waits for the database, then types before it resumes.
        stepper.step()
        compose.waitUntil(30_000) { stepper.queued > 0 }
        model.typed(session, item.title, "saved $run and more")
        stepper.release()
        settle()
        assertEquals("saved $run", body(item.id))
        assertEquals("saved $run and more", draft(item.id))
    }

    @Test
    fun textTypedWhileAFilesOnlyNoteIsCreatedIsKeptAfterLeaving() {
        runBlocking { app.repository.library.dropDraft(EditDraft.NEW_NOTE) }
        val model = model()
        model.open(Route.edit(EditDraft.NEW_NOTE))
        val session = model.edit(EditDraft.NEW_NOTE)
        stepper.holding = true
        model.saveNewNoteForAttachments(session, "", "first $run") {}
        // Runs until the insert is waiting for the database.
        stepper.step()
        compose.waitUntil(30_000) { stepper.queued > 0 }
        model.typed(session, "", "first $run and more")
        model.tab(Route.HOME)
        stepper.release()
        settle()
        val item = runBlocking { app.repository.items.all().single { it.body == "first $run" } }
        assertEquals("first $run and more", draft(item.id))
    }

    @Test
    fun aChangeMadeElsewhereIsNeverOverwrittenSilentlyAndTheDraftSurvivesANewProcess() {
        val item = note("both $run")
        val first = model()
        val session = first.edit(item.id)
        first.keepDraft(session, item.title, "mine $run")
        settle()
        runBlocking { app.repository.edit(item.id, 2) { it.copy(body = "theirs $run") } }
        // A new view model has only what reached the database, as after process death.
        val second = model()
        val recovered = second.edit(item.id)
        assertEquals("mine $run", recovered.body)
        second.finishEditing(recovered, item.title, recovered.body)
        settle()
        assertEquals("theirs $run", body(item.id))
        assertEquals("theirs $run", recovered.conflict?.body)
        assertEquals("mine $run", draft(item.id))
    }

    @Test
    fun closingTheConflictQuestionReturnsToTheTextAndDoneAsksAgain() {
        val item = note("close $run")
        fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        compose.activityRule.scenario.onActivity { ViewModelProvider(it)[MainViewModel::class.java].open(Route.edit(item.id)) }
        compose.waitUntil(30_000) { showing("Changes are kept") }
        compose.onNode(hasSetTextAction() and hasText(item.body) and hasText("Text")).performTextInput("mine $run ")
        runBlocking { app.repository.edit(item.id, 2) { it.copy(body = "theirs $run") } }
        repeat(2) {
            compose.onNodeWithText("Done").performClick()
            compose.waitUntil(30_000) { showing("This item changed") }
            compose.onNodeWithText("Close").performClick()
            compose.waitUntil(30_000) { !showing("This item changed") }
            compose.onNode(hasSetTextAction() and hasText("mine $run", substring = true)).assertExists()
        }
        assertEquals("theirs $run", body(item.id))
        runBlocking { app.repository.library.dropDraft(item.id) }
    }

    @Test
    fun typedTextSurvivesRotationAndLeavingTheScreenAtOnce() {
        val item = note("screen $run")
        fun main(block: (MainViewModel) -> Unit) =
            compose.activityRule.scenario.onActivity { block(ViewModelProvider(it)[MainViewModel::class.java]) }
        fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        main { it.open(Route.edit(item.id)) }
        compose.waitUntil(30_000) { showing("Changes are kept") }
        compose.onNode(hasSetTextAction() and hasText(item.body) and hasText("Text")).performTextInput("typed $run ")
        compose.activityRule.scenario.recreate()
        compose.waitUntil(30_000) { showing("typed $run ") }
        // Away at once, as a tap on the rail or a notification would do.
        compose.onNode(hasSetTextAction() and hasText("typed $run", substring = true)).performTextInput("more ")
        main { it.tab(Route.HOME) }
        compose.waitUntil(30_000) { draft(item.id)?.contains("more") == true }
        runBlocking { app.repository.library.dropDraft(item.id) }
    }

    @Test
    fun aReturnedToEditorDoesNotShowFieldsSavedBeforeTheItemChanged() {
        val item = note("stale $run")
        fun main(block: (MainViewModel) -> Unit) =
            compose.activityRule.scenario.onActivity { block(ViewModelProvider(it)[MainViewModel::class.java]) }
        fun showing(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        main { it.open(Route.edit(item.id)) }
        compose.waitUntil(30_000) { showing("Changes are kept") }
        main { it.open(Route.SETTINGS) }
        compose.waitUntil(30_000) { !showing("Changes are kept") }
        runBlocking { app.repository.edit(item.id, 2) { it.copy(body = "changed elsewhere $run") } }
        main { it.back() }
        compose.waitUntil(30_000) { showing("changed elsewhere $run") }
    }
}
