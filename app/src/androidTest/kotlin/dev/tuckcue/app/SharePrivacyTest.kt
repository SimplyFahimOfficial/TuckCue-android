package dev.tuckcue.app

import android.content.Intent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.ShareActivity
import dev.tuckcue.app.capture.SharePayload
import dev.tuckcue.app.capture.ShareViewModel
import dev.tuckcue.app.storage.Privacy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@RunWith(AndroidJUnit4::class)
class SharePrivacyTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun link() = "https://example.org/${UUID.randomUUID()}"

    /** Holds coroutine tasks and releases them newest first, as a multithreaded dispatcher may. */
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

        fun releaseReversed() {
            val queued = synchronized(held) { holding = false; held.reversed().also { held.clear() } }
            queued.forEach {
                Dispatchers.Default.dispatch(EmptyCoroutineContext, it)
                Thread.sleep(1_500)
            }
        }
    }

    private suspend fun privacyOf(id: Long) = app.repository.items.get(id)!!.privacy

    @Test
    fun theLastChoiceWinsWhateverOrderTheWritesRunIn(): Unit = runBlocking {
        app.ready.await()
        val gate = Gate()
        val model = ShareViewModel(app, CoroutineScope(gate))
        model.start(SharePayload(text = link()))
        eventually(60_000) { model.state.value.done }
        val id = model.state.value.results.single().item.id
        gate.holding = true
        model.setPrivate(true)
        model.setPrivate(false)
        gate.releaseReversed()
        assertEquals(Privacy.PREVIEW, privacyOf(id))
        app.repository.delete(id)
    }

    @Test
    fun switchingOnAndOffRestoresAnEarlierChoiceOnADuplicate(): Unit = runBlocking {
        app.ready.await()
        val url = link()
        val id = app.importer.saveText(url).item.id
        app.repository.modify(id) { it.copy(privacy = Privacy.PUBLIC) }
        val model = ShareViewModel(app)
        model.start(SharePayload(text = url))
        eventually(60_000) { model.state.value.done }
        model.setPrivate(true)
        eventually { privacyOf(id) == Privacy.PRIVATE }
        model.setPrivate(false)
        eventually { privacyOf(id) == Privacy.PUBLIC }
        app.repository.delete(id)
    }

    @Test
    fun closingTheSheetStraightAwayKeepsTheChoice(): Unit = runBlocking {
        app.ready.await()
        val url = link()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").setClass(targetContext, ShareActivity::class.java)
            .putExtra(Intent.EXTRA_TEXT, url)
        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Private: never send to AI").performClick()
            compose.onNodeWithText("Done").performClick()
            eventually { app.repository.items.all().any { it.body == url && it.privacy == Privacy.PRIVATE } }
        }
        app.repository.items.all().filter { it.body == url }.forEach { app.repository.delete(it.id) }
    }
}
