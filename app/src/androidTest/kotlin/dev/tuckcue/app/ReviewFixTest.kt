package dev.tuckcue.app

import android.animation.ValueAnimator
import androidx.activity.BackEventCompat
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.ui.MainViewModel
import dev.tuckcue.app.ui.ReadingPlace
import dev.tuckcue.app.ui.Route
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Regressions reported on the screens: stale reading cards, stale search and an empty back preview. */
@RunWith(AndroidJUnit4::class)
class ReviewFixTest {
    @get:Rule(order = 0) val welcomed = Welcomed()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(compose.activity)[MainViewModel::class.java]

    private suspend fun note(title: String) =
        app.repository.insert(Item(kind = Kind.NOTE, title = title, titleEdited = true, body = title, createdAt = 1))

    @Test
    fun aReadingCardDoesNotOutliveItsFile(): Unit = runBlocking {
        app.ready.await()
        val item = note("Synthetic two files ${UUID.randomUUID()}")
        val repository = app.repository
        suspend fun add(name: String) =
            repository.attach(item.id, repository.attachments.write(name.byteInputStream()), name, "application/pdf")!!
        val read = add("first.pdf")
        val kept = add("second.pdf")
        val place = ReadingPlace(item.id, true, read.id, 2, 0, 9, System.currentTimeMillis())
        val watching = launch(Dispatchers.Default) { model.continueReading.collect {} }
        try {
            compose.runOnUiThread { model.keepPlace(place, true) }
            eventually { model.continueReading.value.any { it.first.attachmentId == read.id } }
            repository.detach(read.id)
            eventually { model.continueReading.value.none { it.first.itemId == item.id } }
        } finally {
            watching.cancel()
            compose.runOnUiThread { model.keepPlace(place, false) }
            repository.delete(item.id)
            kept.file.let(repository.attachments::delete)
        }
    }

    @Test
    fun aTasksNewWordingClearsADroppedDateAndKeepsTheStartDayRule(): Unit = runBlocking {
        app.ready.await()
        val repository = app.repository
        val source = note("Synthetic source ${UUID.randomUUID()}")
        val task = repository.taskFrom(source, "Pay rent by 5 June", 100, 1)
        repository.setStart(task.id, 90)
        suspend fun update(text: String, day: Long) {
            repository.items.addFacts(
                listOf(Fact(itemId = source.id, type = FactType.ACTION, value = day, quote = text, text = text, low = false)),
            )
            val fact = repository.items.facts(source.id).single { it.text == text }
            compose.runOnUiThread { model.updateTask(task.id, fact) }
        }
        try {
            update("Pay rent by 1 January", 50)
            eventually { model.message.value?.contains("before the start date") == true }
            assertEquals(100L to "Pay rent by 5 June", repository.items.get(task.id)!!.let { it.dueDay to it.title })

            update("Pay rent when the invoice arrives", NO_DAY)
            eventually { repository.items.get(task.id)!!.title == "Pay rent when the invoice arrives" }
            assertEquals(null, repository.items.get(task.id)!!.dueDay)
            // The cleared date is one tap from coming back.
            eventually { model.undoable.value != null }
            compose.runOnUiThread { model.undoable.value!!.second() }
            eventually { repository.items.get(task.id)!!.dueDay == 100L }
        } finally {
            repository.delete(task.id)
            repository.delete(source.id)
        }
    }

    @Test
    fun anOpenSearchSeesCardAndPlanEdits(): Unit = runBlocking {
        app.ready.await()
        val item = note("Synthetic card holder ${UUID.randomUUID()}")
        val organizer = Organizer(app.repository)
        val word = "zyqgorp"
        var shown = emptyList<Long>()
        var planned = emptyList<String>()
        val watching = launch(Dispatchers.Default) {
            model.scoped(word, 20).collect {
                shown = it.items.map { row -> row.id }
                planned = it.planned
            }
        }
        try {
            // The first answer has to be in before the change, or it would pass without a second one.
            withTimeout(30_000) { model.scoped(word, 20).first { !it.loading } }
            kotlinx.coroutines.delay(1_000)
            assertEquals(emptyList<Long>(), shown)
            organizer.addCard(item.id, "What is $word?", "A made-up word", 0, 1)
            eventually { item.id in shown }
            val card = app.repository.knowledge.cards(item.id).single()
            organizer.editCard(card, "What is it?", "A made-up word")
            eventually { item.id !in shown }
            organizer.addToPlan("Synthetic plan", null, null, "Buy $word")
            eventually { planned.isNotEmpty() }
        } finally {
            watching.cancel()
            organizer.deletePlan("Synthetic plan")
            app.repository.delete(item.id)
        }
    }

    @Test
    fun theBackGestureShowsTheItemItLeadsTo(): Unit = runBlocking {
        app.ready.await()
        val below = note("Synthetic below ${UUID.randomUUID()}")
        val above = note("Synthetic above ${UUID.randomUUID()}")
        val scale = shell("settings get global animator_duration_scale").trim()
        // The preview is only drawn while animations are on.
        shell("settings put global animator_duration_scale 1")
        fun shown(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        try {
            eventually { ValueAnimator.areAnimatorsEnabled() }
            compose.runOnUiThread { model.open(Route.item(below.id)) }
            compose.waitUntil(30_000) { shown(below.title) }
            compose.runOnUiThread { model.open(Route.item(above.id)) }
            compose.waitUntil(30_000) { shown(above.title) && !shown(below.title) }
            compose.runOnUiThread {
                val back = compose.activity.onBackPressedDispatcher
                back.dispatchOnBackStarted(BackEventCompat(0f, 500f, 0f, BackEventCompat.EDGE_LEFT))
                back.dispatchOnBackProgressed(BackEventCompat(200f, 500f, 0.5f, BackEventCompat.EDGE_LEFT))
            }
            compose.waitUntil(30_000) { shown(below.title) }
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
            compose.waitUntil(30_000) { shown(above.title) && !shown(below.title) }
        } finally {
            shell("settings put global animator_duration_scale ${scale.toFloatOrNull() ?: 1f}")
            app.repository.delete(below.id)
            app.repository.delete(above.id)
        }
    }
}
