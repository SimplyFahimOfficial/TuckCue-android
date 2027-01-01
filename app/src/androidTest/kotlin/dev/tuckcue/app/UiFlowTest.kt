package dev.tuckcue.app

import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** The main path through the real screens: save, search, inspect, confirm a reminder, trash. */
@RunWith(AndroidJUnit4::class)
class UiFlowTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun waitFor(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    /** Waits for this item's own row: a status line alone can belong to any other note in the list. */
    private fun waitForRow(title: String) = compose.waitUntil(30_000) {
        compose.onAllNodes(hasText(title) and hasText("Note · ready")).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun undoAfterASwipeKeepsTheItem() {
        val marker = "swipe${UUID.randomUUID().toString().take(6)}"
        compose.onNodeWithText("Write a note or paste a link").performTextInput(marker)
        compose.onNodeWithText("Save note").performClick()
        waitForRow(marker)
        compose.onNode(hasText(marker) and hasText("Note · ready")).performTouchInput { swipeLeft() }
        waitFor("Moved to trash.")
        compose.onNodeWithText("Undo").performClick()
        fun trashed() = runBlocking { app.repository.items.all().single { it.body == marker }.deletedAt != null }
        compose.waitUntil(30_000) { !trashed() }
        waitFor("Note · ready")
        // A row that dismissed itself again would do so at once.
        Thread.sleep(2_000)
        compose.waitForIdle()
        assertTrue(!trashed())
        runBlocking { app.repository.items.all().filter { it.body == marker }.forEach { app.repository.delete(it.id) } }
    }

    @Test
    fun saveSearchInspectAndConfirmAReminder() {
        val marker = "ui${UUID.randomUUID().toString().take(6)}"
        compose.onNodeWithText("Write a note or paste a link").performTextInput("Pay $marker fee tomorrow")
        compose.onNodeWithText("Save note").performClick()
        // The message must stay up long enough to be seen.
        waitFor("Saved.")
        compose.onNodeWithText("Library").performClick()
        compose.onNodeWithText("Search").performTextInput(marker)
        // The search box also holds the marker, so wait for the card itself.
        waitForRow("Pay $marker fee tomorrow")

        compose.onNode(hasText("Pay $marker fee tomorrow") and hasText("Note · ready")).performClick()
        waitFor("Suggested: Pay $marker fee tomorrow")
        // The "Saved." message can cover the button on a slow device.
        compose.waitUntil(30_000) { compose.onAllNodesWithText("Saved.").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Choose time and confirm").performScrollTo().performClick()
        // Nothing exists until both the date and the time are confirmed.
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        assertTrue(runBlocking { app.repository.reminders.all().none { marker in it.text } })
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        waitFor("scheduled")
        assertTrue(runBlocking { app.repository.reminders.all().single { marker in it.text }.text.startsWith("Pay") })
        // The "Reminder set" message can cover the new reminder's buttons until it times out.
        compose.waitUntil(30_000) {
            compose.onAllNodesWithText("Reminder set", substring = true).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Cancel reminder").performScrollTo().performClick()
        waitFor("cancelled")

        // Recoverable: the item goes to the trash rather than away.
        compose.onNodeWithText("Move to trash").performScrollTo().performClick()
        compose.waitUntil(30_000) {
            runBlocking { app.repository.items.all().single { marker in it.body }.deletedAt != null }
        }
        runBlocking { app.repository.items.all().filter { marker in it.body }.forEach { app.repository.delete(it.id) } }
        compose.waitUntil(30_000) {
            runBlocking { app.repository.items.all().none { marker in it.body } }
        }
    }

    @Test
    fun theTodayCardIsOnScreenOnceTheCountsLoad(): Unit = runBlocking {
        app.ready.await()
        val task = app.repository.insert(
            dev.tuckcue.app.storage.Item(
                kind = dev.tuckcue.app.storage.Kind.TASK, title = "Synthetic overdue", createdAt = 1,
                dueDay = java.time.LocalDate.now().toEpochDay() - 1,
            ),
        )
        try {
            waitFor("overdue")
            compose.onNodeWithText("Today").assertIsDisplayed()
        } finally {
            app.repository.delete(task.id)
        }
    }
}
