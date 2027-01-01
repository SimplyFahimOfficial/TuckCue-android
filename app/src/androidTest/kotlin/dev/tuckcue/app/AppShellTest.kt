package dev.tuckcue.app

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.ReadingPlace
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The first-launch screen, the create menu and the ways to search and Settings. */
@RunWith(AndroidJUnit4::class)
class AppShellTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(compose.activity)[MainViewModel::class.java]

    private fun waitFor(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun theFirstLaunchScreenLeavesForHomeAndStaysAway() {
        // Whether this run counts as a fresh install depends on how it was installed, so it is set here.
        compose.runOnUiThread { model.welcome.value = true }
        waitFor("Welcome to TuckCue")
        compose.onNodeWithText("Skip").performScrollTo().performClick()
        waitFor("Write a note or paste a link")
        assertTrue(targetContext.getSharedPreferences("app", 0).getBoolean("welcomed", false))
        compose.activityRule.scenario.recreate()
        waitFor("Write a note or paste a link")
    }

    @Test
    fun theCreateMenuAndSearchAreReachableFromEveryDestination() {
        compose.onNodeWithContentDescription("Create").performClick()
        for (choice in listOf("Note", "Task", "Reminder", "Link", "Take photo", "Screenshot or photo", "File", "Record audio", "Collection", "Folder", "Plan entry")) {
            compose.onNode(hasText(choice) and androidx.compose.ui.test.hasClickAction()).assertExists()
        }
        compose.onNodeWithText("Reminder").performClick()
        waitFor("New reminder")
        compose.onNodeWithText("Cancel").performClick()
        for (tab in listOf("Plan", "Ask", "Tasks", "Home")) {
            compose.onNodeWithText(tab).performClick()
            compose.onNodeWithContentDescription("Settings").assertExists()
            compose.onNodeWithContentDescription("Search").assertExists()
        }
        compose.onNodeWithContentDescription("Search").performClick()
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasSetTextAction() and hasText("Search") and androidx.compose.ui.test.isFocused())
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Runs actions of a fresh view model and waits for them. */
    private fun act(block: MainViewModel.() -> Unit) = runBlocking {
        app.ready.await()
        val job = Job()
        MainViewModel(app, SavedStateHandle(), CoroutineScope(job + Dispatchers.Default)).block()
        job.children.toList().joinAll()
    }

    @Test
    fun aStandaloneReminderMakesATaskAndItsReminder(): Unit = runBlocking {
        app.ready.await()
        val text = "Synthetic ${UUID.randomUUID()}"
        val at = LocalDateTime.now().plusDays(2)
        act { remindNew(text, at) }
        val task = app.repository.items.all().single { it.body == text }
        try {
            assertEquals(Kind.TASK, task.kind)
            assertEquals(Privacy.PRIVATE, task.privacy)
            assertEquals(LocalDate.from(at).toEpochDay(), task.dueDay)
            assertEquals(1, app.repository.reminders.forItem(task.id).size)
            act { remindNew("$text past", LocalDateTime.now().minusMinutes(1)) }
            assertTrue("nothing is made for a past time", app.repository.items.all().none { it.body == "$text past" })
        } finally {
            app.reminders.deleteItem(task.id) {
                app.repository.delete(task.id)
                true
            }
        }
    }

    @Test
    fun theCreateMenusLinkMustBeAWebLink(): Unit = runBlocking {
        app.ready.await()
        val path = UUID.randomUUID().toString()
        act { saveLink("not a link $path") }
        assertTrue(app.repository.items.all().none { path in it.body })
        act { saveLink("https://example.com/$path") }
        val saved = app.repository.items.all().single { path in it.body }
        assertEquals(Kind.URL, saved.kind)
        app.repository.delete(saved.id)
    }

    @Test
    fun homeOffersTheGridAndWhatWasLeftHalfReadUntilItIsTrashed(): Unit = runBlocking {
        app.ready.await()
        val title = "Synthetic reading ${UUID.randomUUID()}"
        val item = app.repository.insert(Item(kind = Kind.URL, title = title, titleEdited = true, createdAt = 1))
        try {
            compose.runOnUiThread { model.keepPlace(ReadingPlace(item.id, false, 0, 5, 0, 20, System.currentTimeMillis()), true) }
            waitFor("Continue reading")
            waitFor("about 25% read")
            waitFor("Waiting for analysis")
            compose.onNodeWithContentDescription("Show as grid").performClick()
            compose.onNodeWithContentDescription("Show as list").performClick()
            app.repository.trash(item.id, System.currentTimeMillis())
            compose.waitUntil(30_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isEmpty() }
        } finally {
            app.repository.delete(item.id)
        }
    }

    @Test
    fun onlyItemsStillWaitingAreListedForAnalysis(): Unit = runBlocking {
        TestLibrary().use { library ->
            val repository = library.repository
            fun item(title: String, status: AnalysisStatus, deletedAt: Long? = null) =
                Item(kind = Kind.NOTE, title = title, createdAt = 1, analysisStatus = status, deletedAt = deletedAt)
            AnalysisStatus.entries.forEach { repository.insert(item(it.name, it)) }
            repository.insert(item("trashed", AnalysisStatus.PENDING, deletedAt = 2))
            assertEquals(
                setOf("PENDING", "RUNNING", "QUEUED", "AWAITING_CONSENT"),
                repository.items.observeAwaitingAnalysis(50).first().map { it.title }.toSet(),
            )
        }
    }
}
