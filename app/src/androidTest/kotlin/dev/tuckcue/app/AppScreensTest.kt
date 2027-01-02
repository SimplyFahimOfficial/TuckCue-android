package dev.tuckcue.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.network.NetworkMode
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.MediaViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Navigation and item actions through the real screens. */
@RunWith(AndroidJUnit4::class)
class AppScreensTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private val run = UUID.randomUUID().toString().take(6)
    private val made = mutableListOf<Long>()
    private val model get() = ViewModelProvider(compose.activity)[MainViewModel::class.java]

    @Before
    fun ready() = runBlocking { app.ready.await() }

    @org.junit.After
    fun cleanUp() = runBlocking {
        app.repository.items.all().filter { it.id in made || run in it.title }.forEach { app.repository.delete(it.id) }
    }

    private fun insert(item: Item) = runBlocking { app.repository.insert(item) }.also { made += it.id }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(text: String) = compose.waitUntil(30_000) { shows(text) }

    private fun ui(action: MainViewModel.() -> Unit) = compose.runOnUiThread { model.action() }

    @Test
    fun aScreenOpenedAgainStartsFresh() {
        val item = insert(Item(kind = Kind.NOTE, title = "Synthetic $run", createdAt = 1))
        ui { open(Route.item(item.id)) }
        waitFor("Privacy")
        compose.onNodeWithText("Privacy").performScrollTo().performClick()
        waitFor("Sent to AI only after")
        ui { back() }
        compose.waitForIdle()
        ui { open(Route.item(item.id)) }
        waitFor("Privacy")
        compose.waitForIdle()
        assertEquals(false, shows("Sent to AI only after"))
    }

    @Test
    fun aLinkInAPrivateFolderOffersNoRetrieval() {
        val folder = runBlocking { app.repository.library.insert(Folder(name = "private $run", isPrivate = true)) }
        val item = insert(
            Item(kind = Kind.URL, title = "Synthetic link $run", sourceUrl = "https://example.com/$run", folderId = folder, createdAt = 1),
        )
        val before = app.online.settings.mode
        app.online.settings.mode = NetworkMode.LOCAL
        try {
            ui { open(Route.item(item.id)) }
            waitFor("Private: this link is not fetched.")
            assertEquals(false, shows("Retrieve page"))
        } finally {
            app.online.settings.mode = before
            runBlocking { app.repository.deleteFolder(folder) }
        }
    }

    @Test
    fun aTagChipListsThatTag() {
        insert(Item(kind = Kind.NOTE, title = "Other holder $run", userTags = " quokka$run ", createdAt = 1))
        val item = insert(Item(kind = Kind.NOTE, title = "Synthetic $run", userTags = " quokka$run ", createdAt = 2))
        ui { open(Route.item(item.id)) }
        waitFor("#quokka$run")
        compose.onNodeWithText("#quokka$run").performScrollTo().performClick()
        waitFor("Other holder $run")
        assertEquals("tag:quokka$run", compose.runOnUiThread { model.query.value })
    }

    @Test
    fun createIsOnEveryTab() {
        for (tab in listOf(Route.HOME, Route.LIBRARY, Route.TASKS, Route.PLAN, Route.ASSISTANT)) {
            ui { tab(tab) }
            compose.waitUntil(30_000) { compose.onAllNodes(hasContentDescription("Create")).fetchSemanticsNodes().size == 1 }
        }
    }

    @Test
    fun aLongScrollPutsTheTabsAway() {
        repeat(30) { insert(Item(kind = Kind.NOTE, title = "row $it $run", createdAt = System.currentTimeMillis())) }
        ui { tab(Route.LIBRARY) }
        waitFor("row 29 $run")
        fun tabs() = compose.onAllNodes(hasContentDescription("Create")).fetchSemanticsNodes().size == 1 &&
            shows("Ask")
        compose.onNodeWithText("Ask").assertIsDisplayed()
        repeat(3) { compose.onRoot().performTouchInput { swipeUp(startY = height * 0.7f, endY = height * 0.2f) } }
        compose.waitUntil(30_000) { !tabs() }
        compose.onRoot().performTouchInput { swipeDown(startY = height * 0.3f, endY = height * 0.7f) }
        compose.waitUntil(30_000) { tabs() }
    }

    @Test
    fun anEditedNoteOffersToUpdateItsTask() {
        val note = insert(Item(kind = Kind.NOTE, title = "Synthetic $run", body = "Pay the synthetic rent by 5 June 2031", createdAt = 1))
        val task = runBlocking {
            app.repository.refreshFacts(note.id)
            val action = app.repository.items.facts(note.id).single { it.type == dev.tuckcue.app.storage.FactType.ACTION }
            val task = app.repository.accept(action.id, action.text, action.value, 1)!!
            app.repository.edit(note.id, 2) { it.copy(body = "Pay the synthetic rent by 9 June 2031") }
            task
        }
        made += task.id
        ui { open(Route.item(note.id)) }
        waitFor("This note changed")
        compose.onNodeWithText("Update task").performScrollTo().performClick()
        compose.waitUntil(30_000) { runBlocking { "9 June" in app.repository.items.get(task.id)!!.body } }
        compose.waitUntil(30_000) { !shows("This note changed") }
        assertEquals(java.time.LocalDate.of(2031, 6, 9).toEpochDay(), runBlocking { app.repository.items.get(task.id)!!.dueDay })
    }

    @Test
    fun anAiReadingCanSetTheTypeAndTitleAfterConfirming() {
        val item = runBlocking { app.repository.media(words("synthetic").png(), Kind.IMAGE, "image/png", title = "Photo $run") }
        made += item.id
        runBlocking {
            app.repository.knowledge.insert(
                ContentSegment(
                    itemId = item.id, attachmentId = 0, kind = SegmentKind.VISION,
                    text = "Possible film: Quokka $run (confidence 80%)", source = "synthetic", createdAt = 1,
                ),
            )
        }
        ui { open(Route.media(item.id)) }
        waitFor("Use this")
        compose.onNodeWithText("Use this").performScrollTo().performClick()
        waitFor("Use this reading?")
        assertEquals("Photo $run", runBlocking { app.repository.items.get(item.id)!!.title })
        compose.onNode(androidx.compose.ui.test.hasText("Use this") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()))
            .performClick()
        compose.waitUntil(30_000) { runBlocking { app.repository.items.get(item.id)!!.title == "Quokka $run" } }
        assertEquals(EntryType.MOVIE, runBlocking { app.repository.knowledge.entry(item.id)!!.type })
    }

    @Test
    fun aRecordingSavedAfterItsScreenWasLeftOpensNothing() {
        val media = compose.runOnUiThread { ViewModelProvider(compose.activity)[MediaViewModel::class.java] }
        compose.waitUntil(30_000) { media.ready.value }
        val finished = java.io.File(targetContext.cacheDir, "finished-${System.nanoTime()}.m4a").apply { writeBytes(wav(1)) }
        compose.runOnUiThread {
            // The owner leaves before the save, which runs elsewhere, has finished.
            media.saveRecording(finished, open = true)
            media.leftRecording()
        }
        fun saved() = runBlocking { app.repository.items.all().filter { it.kind == Kind.AUDIO && it.title.startsWith("Recording ") } }
        try {
            compose.waitUntil(30_000) { saved().any { it.captureStatus == dev.tuckcue.app.storage.CaptureStatus.SAVED } }
            Thread.sleep(1_000)
            assertNull(media.recorded.value)
        } finally {
            made += saved().map { it.id }
        }
    }
}
