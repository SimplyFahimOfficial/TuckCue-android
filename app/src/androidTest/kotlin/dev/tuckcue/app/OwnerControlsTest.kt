package dev.tuckcue.app

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.PastResult
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.Route
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The screens where the owner keeps search words, names a category and deletes an earlier result. */
@RunWith(AndroidJUnit4::class)
class OwnerControlsTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(text: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun open(route: String) {
        runBlocking { app.ready.await() }
        compose.runOnUiThread { ViewModelProvider(compose.activity)[MainViewModel::class.java].open(route) }
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
    }

    /** Sets a field without focusing it: the keyboard takes down the software emulator these run on. */
    private fun SemanticsNodeInteraction.type(text: String) = performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(text)) }

    private fun inDialog(matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(isDialog()))

    @Test
    fun aSearchWordIsAddedAndRemoved(): Unit = runBlocking {
        app.ready.await()
        try {
            open(Route.SEARCH_WORDS)
            waitFor("Also find")
            compose.onNode(hasSetTextAction() and hasText("Word")).type("chariot")
            compose.onNode(hasSetTextAction() and hasText("Also find", substring = true)).type("wombatron")
            compose.onNodeWithText("Add").performClick()
            waitFor("chariot = wombatron")
            compose.onNodeWithContentDescription("Remove chariot").performClick()
            eventually { app.repository.knowledge.aliases().none { it.word == "chariot" } }
        } finally {
            app.repository.knowledge.dropAlias("chariot")
        }
    }

    @Test
    fun aNamedCategoryAndAnEarlierResultCanBeUsedFromTheItem(): Unit = runBlocking {
        app.ready.await()
        val item = app.repository.insert(Item(kind = Kind.NOTE, title = "Synthetic owner item", createdAt = 1))
        try {
            app.repository.online.insert(PastResult(0, item.id, "GROQ", "synthetic/model", false, 1, "{}"))
            open(Route.item(item.id))
            waitFor("What this is")
            tap("What this is")
            tap("Set type")
            inDialog(hasText("New category…")).performScrollTo().performClick()
            inDialog(hasSetTextAction()).type("Wombatrons")
            inDialog(hasText("Save") or hasText("OK")).performClick()
            waitFor("Wombatrons · change")
            val entry = app.repository.knowledge.entry(item.id)!!
            check(entry.type == EntryType.CUSTOM)

            waitFor("Synthetic owner item")
            tap("Earlier results (1)")
            waitFor("No summary in this result")
            tap("Delete")
            inDialog(hasText("Delete") and androidx.compose.ui.test.hasClickAction()).performClick()
            eventually { app.repository.online.history(item.id).isEmpty() }
        } finally {
            app.repository.delete(item.id)
        }
    }
}
