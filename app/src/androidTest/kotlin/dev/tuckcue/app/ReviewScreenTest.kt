package dev.tuckcue.app

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The screen that shows what would be sent. Nothing here sends: there is no key. */
@RunWith(AndroidJUnit4::class)
class ReviewScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun review(item: Item, check: () -> Unit) {
        val saved = runBlocking {
            app.ready.await()
            app.repository.insert(item)
        }
        try {
            compose.runOnUiThread { ViewModelProvider(compose.activity)[MainViewModel::class.java].open(Route.analyse(saved.id)) }
            check()
        } finally {
            runBlocking { app.repository.delete(saved.id) }
        }
    }

    @Test
    fun aPrivateLinksNotesCanBecomeAReviewedExcerpt() {
        val url = "https://example.com/private-link"
        review(
            Item(
                kind = Kind.URL, title = "Private link", body = "$url\nQuokkanote about the lease", sourceUrl = url,
                privacy = Privacy.PRIVATE, createdAt = 1,
            ),
        ) {
            waitFor("Nothing to send")
            compose.onNodeWithText("Include my notes on this link").performClick()
            waitFor("Quokkanote about the lease")
            waitFor("This item is private.")
            // The excerpt carries no link, and needs the owner's tick.
            compose.onNode(hasSetTextAction()).assertExists()
            compose.onAllNodesWithText("private-link", substring = true).fetchSemanticsNodes().let { check(it.isEmpty()) }
            compose.onNodeWithText("I have read every line and want to send this excerpt").performScrollTo().assertExists()
            compose.onNodeWithText("Send to", substring = true).performScrollTo().assertIsNotEnabled()
        }
    }

    @Test
    fun textTooLongToSendWholeSaysSoAndCannotBeSent() {
        review(Item(kind = Kind.TEXT, title = "Long", body = "short words", privacy = Privacy.PREVIEW, createdAt = 1)) {
            waitFor("Text that will be sent")
            compose.onNode(hasSetTextAction()).performTextReplacement("word ".repeat(5_000))
            // The grown field pushes the warning and the button out of the lazy list.
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            waitFor("Too long to send.")
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
            compose.onNodeWithText("Send to", substring = true).assertIsNotEnabled()
        }
    }
}
