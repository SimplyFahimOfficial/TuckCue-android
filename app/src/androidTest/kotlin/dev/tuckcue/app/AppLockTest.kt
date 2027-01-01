package dev.tuckcue.app

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The gate itself. Real biometric and credential prompts need a phone. */
@RunWith(AndroidJUnit4::class)
class AppLockTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @After
    fun unlock() {
        compose.runOnUiThread { app.lock.set(false) }
    }

    @Test
    fun whatWasTypedIsStillThereAfterUnlocking() {
        compose.onNodeWithText("Tasks").performClick()
        compose.onNode(hasSetTextAction() and hasText("Add a task")).performTextInput("half typed task")
        compose.runOnUiThread {
            app.lock.set(true, 0)
            app.lock.background()
            app.lock.foreground()
        }
        compose.onNodeWithText("TuckCue is locked").assertExists()
        compose.runOnUiThread { app.lock.unlock() }
        compose.waitForIdle()
        compose.onNodeWithText("half typed task").assertExists()
    }

    @Test
    fun aLockedAppShowsNothingFromTheLibrary() {
        compose.runOnUiThread {
            app.lock.set(true, 0)
            app.lock.background()
            app.lock.foreground()
        }
        compose.onNodeWithText("TuckCue is locked").assertExists()
        assert(compose.onAllNodesWithText("Write a note or paste a link").fetchSemanticsNodes().isEmpty())
    }
}
