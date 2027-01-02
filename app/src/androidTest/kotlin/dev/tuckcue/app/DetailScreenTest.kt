package dev.tuckcue.app

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.Attachment
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The saved item screen. */
@RunWith(AndroidJUnit4::class)
class DetailScreenTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun open(id: Long) {
        runBlocking { app.ready.await() }
        compose.runOnUiThread { ViewModelProvider(compose.activity)[MainViewModel::class.java].open(Route.item(id)) }
    }

    @Test
    fun removingAnAttachedFileAsksFirst() {
        val item = runBlocking {
            app.ready.await()
            app.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic holder", createdAt = 1))
        }
        try {
            runBlocking {
                val stored = app.repository.attachments.write("synthetic".byteInputStream())
                app.repository.library.insert(
                    Attachment(itemId = item.id, file = stored.name, name = "lease.txt", sizeBytes = stored.size, sha256 = stored.sha256),
                )
            }
            fun files() = runBlocking { app.repository.library.attachments(item.id).size }
            open(item.id)
            waitFor("Attachments (1)")
            fun ask() = compose.onNodeWithContentDescription("Remove lease.txt").performScrollTo().performClick()

            ask()
            waitFor("Remove lease.txt?")
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            assertEquals(1, files())

            ask()
            waitFor("Remove lease.txt?")
            compose.onNode(hasText("Remove") and hasAnyAncestor(isDialog())).performClick()
            compose.waitUntil(30_000) { files() == 0 }
        } finally {
            runBlocking { app.repository.delete(item.id) }
        }
    }

    @Test
    fun aSectionWithNothingToDoStartsClosedAndOpensOnATap() {
        val item = runBlocking {
            app.ready.await()
            app.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic plain note", createdAt = 1))
        }
        fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        try {
            open(item.id)
            waitFor("Privacy")
            assertFalse(shows("Sent to AI only after you review"))
            compose.onNodeWithText("Privacy").performScrollTo().performClick()
            waitFor("Sent to AI only after you review")
        } finally {
            runBlocking { app.repository.delete(item.id) }
        }
    }

    @Test
    fun aPictureOpensLargeAndClosesAgain() {
        val item = runBlocking {
            app.ready.await()
            val png = java.io.ByteArrayOutputStream().also {
                android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }.toByteArray()
            val stored = app.repository.attachments.write(png.inputStream())
            app.repository.insert(
                Item(
                    kind = Kind.IMAGE, title = "Synthetic picture", createdAt = 1, attachment = stored.name,
                    sizeBytes = stored.size, mime = "image/png", sha256 = stored.sha256,
                ),
            )
        }
        fun count(description: String) = compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().size
        try {
            open(item.id)
            compose.waitUntil(30_000) { count("Preview of Synthetic picture") == 1 }
            compose.onNodeWithContentDescription("Preview of Synthetic picture").performClick()
            compose.waitUntil(30_000) { count("Close picture") == 1 }
            compose.onNodeWithContentDescription("Close picture").performClick()
            compose.waitUntil(30_000) { count("Close picture") == 0 }
        } finally {
            runBlocking { app.repository.delete(item.id) }
        }
    }

    @Test
    fun aMissingItemSaysSoInsteadOfLoadingForEver() {
        open(Long.MAX_VALUE)
        waitFor("This item is gone")
    }
}
