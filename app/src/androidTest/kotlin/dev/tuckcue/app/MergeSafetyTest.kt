package dev.tuckcue.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.CaptureStatus
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.ui.MainViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

/** Merging on request: what it refuses, what it keeps, and what it must not disturb. */
@RunWith(AndroidJUnit4::class)
class MergeSafetyTest {
    private val run = "merge" + UUID.randomUUID().toString().take(8)
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val notifications = targetContext.getSystemService(NotificationManager::class.java)
    private val job = Job()
    private val day = LocalDate.of(2027, 1, 4).toEpochDay()

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 31) shell("appops set ${targetContext.packageName} SCHEDULE_EXACT_ALARM allow")
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        app.ready.await()
        app.repository.items.all().filter { run in it.body || run in it.title }.forEach { item ->
            app.reminders.deleteItem(item.id) {
                app.repository.delete(item.id)
                true
            }
        }
        library.close()
    }

    private fun text(body: String = "$run words", change: Item.() -> Item = { this }) =
        Item(kind = Kind.TEXT, title = "Synthetic", body = body, createdAt = System.currentTimeMillis()).change()

    private fun task(change: Item.() -> Item = { this }) =
        Item(kind = Kind.TASK, title = "Synthetic", body = "$run task", dueDay = day, createdAt = System.currentTimeMillis()).change()

    private suspend fun detected(vararg rows: Item): List<Item> {
        val stored = rows.map { repository.insert(it) }
        assertEquals(listOf(stored.map { it.id }), repository.duplicates().map { group -> group.map { it.id } })
        return stored
    }

    private suspend fun refused(keep: Item, other: Item) {
        val before = repository.items.all()
        assertTrue("must be refused", !repository.merge(keep.id, other.id, 9))
        assertEquals("a refused merge changes nothing", before, repository.items.all())
    }

    @Test
    fun textEditedAfterDetectionIsNotMerged(): Unit = runBlocking {
        val (keep, other) = detected(text(), text())
        repository.edit(other.id, 5) { it.copy(body = "$run something else now") }
        refused(keep, other)
    }

    @Test
    fun aLinkThatGainedANoteIsNotMerged(): Unit = runBlocking {
        fun link(url: String) = Item(kind = Kind.URL, title = "l", body = url, sourceUrl = url, createdAt = 1)
        val (keep, other) = detected(link("https://example.com/$run?utm_source=a"), link("https://example.com/$run?utm_source=b"))
        repository.edit(other.id, 5) { it.copy(body = "a note about something different") }
        refused(keep, other)
    }

    @Test
    fun aTaskWhoseRepeatChangedAfterDetectionIsNotMerged(): Unit = runBlocking {
        val (keep, other) = detected(task(), task())
        repository.modify(other.id) { it.copy(recurrence = Recurrence.WEEKLY) }
        refused(keep, other)
    }

    @Test
    fun differentRepeatAnchorsAreNotMerged(): Unit = runBlocking {
        val monthly: Item.() -> Item = { copy(recurrence = Recurrence.MONTHLY, repeatFrom = LocalDate.of(2026, 12, 4).toEpochDay()) }
        val (keep, other) = detected(task(monthly), task(monthly))
        // The same next day, reached from a different first day.
        repository.modify(other.id) { it.copy(repeatFrom = LocalDate.of(2026, 11, 4).toEpochDay()) }
        refused(keep, other)
    }

    @Test
    fun aCompletedTaskIsNotMergedIntoAnOpenOne(): Unit = runBlocking {
        val (keep, other) = detected(task(), task())
        repository.setDone(other.id, true, 5)
        refused(keep, other)
    }

    @Test
    fun unsavedTypingOnTheKeptItemBlocksTheMerge(): Unit = runBlocking {
        val (keep, other) = detected(text(), text())
        repository.library.putDraft(keep.id, keep.title, "typing", keep.title, keep.body, 1)
        refused(keep, other)
    }

    @Test
    fun anEditCommittedWhileTheMergeWaitsIsSeenByIt(): Unit = runBlocking {
        val (keep, other) = detected(text(), text())
        val editing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val edit = async(Dispatchers.Default) {
            repository.db.withWriteTransaction {
                repository.edit(other.id, 5) { it.copy(body = "$run edited meanwhile") }
                editing.complete(Unit)
                finish.await()
            }
        }
        editing.await()
        val merge = async(Dispatchers.Default) { repository.merge(keep.id, other.id, 9) }
        delay(500)
        assertTrue("the merge waits for the edit", !merge.isCompleted)
        finish.complete(Unit)
        edit.await()
        assertTrue(!merge.await())
        assertEquals("$run edited meanwhile", repository.items.get(other.id)!!.body)
    }

    @Test
    fun aMergeKeepsFilesCollectionsStricterPrivacyAndCorrections(): Unit = runBlocking {
        val (keep, other) = detected(
            text("$run pay ₹500") { copy(privacy = Privacy.PUBLIC) },
            text("$run pay ₹500"),
        )
        repository.refreshFacts(other.id)
        repository.decide(repository.items.facts(other.id).single { it.type == FactType.AMOUNT }.id, FactState.CORRECTED) {
            it.copy(value = 60_000)
        }
        val secret = repository.library.insert(ItemCollection(name = "Secret", isPrivate = true))
        repository.library.join(secret, other.id)
        val file = repository.attachments.write("attached".byteInputStream())
        repository.attach(other.id, file, "a.txt", "text/plain")
        assertTrue(repository.merge(keep.id, other.id, 9))
        assertEquals(Privacy.PRIVATE, repository.items.get(keep.id)!!.privacy)
        assertEquals(listOf(secret), repository.library.collectionsOf(keep.id).map { it.id })
        assertEquals(listOf(file.name), repository.library.attachments(keep.id).map { it.file })
        assertTrue(repository.attachments.exists(file.name))
        assertEquals(listOf(60_000L), repository.items.facts(keep.id).filter { it.type == FactType.AMOUNT }.map { it.value })
    }

    private suspend fun sameFile(change: Item.() -> Item): Item {
        val stored = repository.attachments.write("$run file".byteInputStream())
        return repository.insert(
            Item(
                kind = Kind.IMAGE, title = "scan", attachment = stored.name, sha256 = stored.sha256, sizeBytes = stored.size,
                createdAt = 1,
            ).change(),
        )
    }

    @Test
    fun conflictingCorrectionsAreNotMerged(): Unit = runBlocking {
        val keep = sameFile { copy(extractedText = "Total ₹500") }
        val other = sameFile { copy(extractedText = "Total ₹500") }
        for ((item, value) in listOf(keep to 60_000L, other to 70_000L)) {
            repository.refreshFacts(item.id)
            repository.decide(repository.items.facts(item.id).single { it.type == FactType.AMOUNT }.id, FactState.CORRECTED) {
                it.copy(value = value)
            }
        }
        refused(keep, other)
    }

    @Test
    fun aCorrectionWhoseTextWouldBeDroppedBlocksTheMerge(): Unit = runBlocking {
        val keep = sameFile { copy(extractedText = "Total 500") }
        val other = sameFile { copy(extractedText = "Total ₹500") }
        repository.refreshFacts(other.id)
        repository.decide(repository.items.facts(other.id).single { it.type == FactType.AMOUNT }.id, FactState.CORRECTED) {
            it.copy(value = 70_000)
        }
        refused(keep, other)
    }

    @Test
    fun theSameFileFromTwoPagesKeepsBothLinks(): Unit = runBlocking {
        val keep = sameFile { copy(sourceUrl = "https://example.com/first") }
        val other = sameFile { copy(sourceUrl = "https://example.com/second") }
        assertTrue(repository.merge(keep.id, other.id, 9))
        val merged = repository.items.get(keep.id)!!
        assertEquals("https://example.com/first", merged.sourceUrl)
        assertTrue(merged.body, "https://example.com/second" in merged.body)
    }

    // ---- Through the screen's action, on the app's own library and alerts

    private fun merge(group: List<Item>) = runBlocking {
        MainViewModel(app, SavedStateHandle(), CoroutineScope(job + Dispatchers.Default)).merge(group)
        while (job.children.any()) job.children.forEach { it.join() }
    }

    private fun shown(id: Long) = notifications.activeNotifications.find { it.id == id.toInt() }?.notification

    private fun button(id: Long, label: String): PendingIntent =
        shown(id)!!.actions.single { it.title.toString().startsWith(label) }.actionIntent

    private suspend fun stored(id: Long) = app.repository.reminders.get(id)!!

    /** A repeating reminder whose first alert is showing now. */
    private suspend fun alerting(item: Item): Reminder {
        val reminder = app.reminders.create(item.id, "Synthetic alert", LocalDateTime.now().plusHours(1), Recurrence.DAILY)!!
        app.reminders.onAlarm(reminder.id, reminder.nextAt)
        eventually { shown(reminder.id) != null }
        return stored(reminder.id)
    }

    private suspend fun pair(): Pair<Item, Item> {
        app.ready.await()
        return app.repository.insert(text()) to app.repository.insert(text())
    }

    @Test
    fun aRefusedMergeLeavesActiveAlertsAndTheirButtonsAlone(): Unit = runBlocking {
        val (keep, other) = pair()
        val reminder = alerting(keep)
        // The other item's alerts are the ones a merge would have moved.
        val theirs = alerting(other)
        app.repository.library.putDraft(other.id, other.title, "typing", other.title, other.body, 1)
        merge(listOf(keep, other))
        assertEquals(listOf(reminder, theirs), listOf(stored(reminder.id), stored(theirs.id)))
        button(reminder.id, "Snooze").send()
        button(theirs.id, "Done").send()
        eventually { stored(reminder.id).snoozedUntil != null && stored(theirs.id).deliveredAt == null }
    }

    @Test
    fun aReplacedFailedCapturesAlertKeepsItsButtons(): Unit = runBlocking {
        app.ready.await()
        val failed = app.repository.insert(
            Item(kind = Kind.IMAGE, title = "$run failed", captureStatus = CaptureStatus.FAILED, createdAt = 1),
        )
        val reminder = alerting(failed)
        MainViewModel(app, SavedStateHandle(), CoroutineScope(job + Dispatchers.Default))
            .replaceFailed(failed.id, Uri.parse("content://dev.tuckcue.testshare/ok/$run.png"))
        eventually(60_000) { app.repository.items.get(failed.id) == null }
        while (job.children.any()) job.children.forEach { it.join() }
        assertEquals(reminder.deliveredAt, stored(reminder.id).deliveredAt)
        button(reminder.id, "Done").send()
        eventually { stored(reminder.id).deliveredAt == null }
    }

    @Test
    fun aMergeKeepsEveryLiveAlertWorking(): Unit = runBlocking {
        val (keep, other) = pair()
        val kept = alerting(keep)
        val moved = alerting(other)
        val snoozed = app.reminders.create(other.id, "Later", LocalDateTime.now().plusHours(2), Recurrence.WEEKLY)!!
        app.reminders.snoozeUntil(snoozed.id, System.currentTimeMillis() + 3_600_000)
        val cancelled = alerting(other)
        val staleDone = button(cancelled.id, "Done")
        app.reminders.cancel(cancelled.id)
        val before = listOf(kept, moved, stored(snoozed.id), stored(cancelled.id))

        merge(listOf(keep, other))

        assertNull(app.repository.items.get(other.id))
        assertEquals(before.map { it.copy(itemId = keep.id) }, before.map { stored(it.id) })
        assertNull("a cancelled alert stays gone", shown(cancelled.id))
        staleDone.send()
        button(kept.id, "Done").send()
        eventually { stored(kept.id).deliveredAt == null }
        assertEquals(ReminderState.SCHEDULED, stored(kept.id).state)
        button(moved.id, "Snooze").send()
        eventually { stored(moved.id).snoozedUntil != null }
        assertEquals(ReminderState.CANCELLED, stored(cancelled.id).state)
    }

    @Test
    fun anAlertAlreadyShowingOpensTheKeptItemAfterTheMerge(): Unit = runBlocking {
        val (keep, other) = pair()
        val moved = alerting(other)
        merge(listOf(keep, other))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            eventually { shown(moved.id) != null }
            shown(moved.id)!!.contentIntent.send()
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 60_000)!!
            assertEquals(keep.id, activity.intent.getLongExtra(MainActivity.EXTRA_ITEM, 0))
            activity.finish()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun aMergeKeepsEveryTag(): Unit = runBlocking {
        val (keep, other) = detected(
            text { copy(userTags = Tags.store((1..20).map { "a$it" })) },
            text { copy(userTags = Tags.store((1..20).map { "b$it" })) },
        )
        assertTrue(repository.merge(keep.id, other.id, 9))
        assertEquals(40, Tags.list(repository.items.get(keep.id)!!.userTags).size)
    }

    @Test
    fun aWholeGroupMergesThoughTheKeptTextGrows(): Unit = runBlocking {
        app.ready.await()
        val group = listOf("a", "b", "c").map {
            val url = "https://example.com/$run?utm_source=$it"
            app.repository.insert(Item(kind = Kind.URL, title = "l", body = url, sourceUrl = url, createdAt = 1))
        }
        merge(group)
        assertEquals(listOf(group.first().id), app.repository.items.all().filter { run in it.body }.map { it.id })
    }
}
