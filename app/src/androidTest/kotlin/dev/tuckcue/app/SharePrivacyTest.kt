package dev.tuckcue.app

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.capture.ShareActivity
import dev.tuckcue.app.capture.SharePayload
import dev.tuckcue.app.capture.ShareViewModel
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import androidx.lifecycle.SavedStateHandle
import dev.tuckcue.app.ui.MainViewModel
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
    fun theDetailScreenKeepsTheLastChoiceWhateverOrderTheWritesRunIn(): Unit = runBlocking {
        app.ready.await()
        val gate = Gate()
        val model = MainViewModel(app, SavedStateHandle(), CoroutineScope(gate))
        for (choices in listOf(
            listOf(Privacy.PRIVATE, Privacy.PREVIEW),
            listOf(Privacy.PUBLIC, Privacy.PREVIEW, Privacy.PRIVATE),
        )) {
            val id = app.repository.insert(Item(kind = Kind.URL, title = "privacy", createdAt = 1)).id
            gate.holding = true
            choices.forEach { model.setPrivacy(id, it) }
            gate.releaseReversed()
            assertEquals(choices.toString(), choices.last(), privacyOf(id))
            app.repository.delete(id)
        }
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
    fun theStopButtonEndsAShareWhoseProviderNeverAnswers(): Unit = runBlocking {
        app.ready.await()
        val name = "stop-${UUID.randomUUID().toString().take(8)}.mp4"
        val stalled = Uri.parse("content://dev.tuckcue.testshare/stall/$name")
        val intent = Intent(Intent.ACTION_SEND).setType("video/mp4").setClass(targetContext, ShareActivity::class.java)
            .putExtra(Intent.EXTRA_STREAM, stalled)
        val started = System.currentTimeMillis()
        try {
            ActivityScenario.launch<ShareActivity>(intent).use {
                compose.waitUntil(30_000) { compose.onAllNodesWithText("Stop").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Stop").performClick()
                compose.waitUntil(30_000) { compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty() }
            }
        } finally {
            targetContext.contentResolver.getType(Uri.parse("content://dev.tuckcue.testshare/release/x"))
        }
        val rows = app.repository.items.all().filter { it.createdAt >= started }
        assertEquals(listOf(CaptureStatus.FAILED), rows.map { it.captureStatus })
        rows.forEach { app.repository.delete(it.id) }
    }

    @Test
    fun closingTheSheetStraightAwayKeepsTheChoice(): Unit = runBlocking {
        app.ready.await()
        val url = link()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").setClass(targetContext, ShareActivity::class.java)
            .putExtra(Intent.EXTRA_TEXT, url)
        ActivityScenario.launch<ShareActivity>(intent).use {
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Private: sent to AI only if you review and tick it").performClick()
            compose.onNodeWithText("Done").performClick()
            eventually { app.repository.items.all().any { it.body == url && it.privacy == Privacy.PRIVATE } }
        }
        app.repository.items.all().filter { it.body == url }.forEach { app.repository.delete(it.id) }
    }
}
