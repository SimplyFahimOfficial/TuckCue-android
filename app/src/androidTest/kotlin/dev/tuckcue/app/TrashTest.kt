package dev.tuckcue.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.tasks.ReminderReceiver
import dev.tuckcue.app.tasks.ReminderScheduler
import dev.tuckcue.app.ui.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.util.UUID

/** Permanent deletion must judge each item as it deletes it, not as it was when the list was made. */
@RunWith(AndroidJUnit4::class)
class TrashTest {
    private val run = "trash" + UUID.randomUUID().toString().take(8)
    private val notifications = targetContext.getSystemService(NotificationManager::class.java)
    private val made = mutableListOf<Long>()

    @Before
    fun setUp(): Unit = runBlocking {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        app.ready.await()
        app.reminders.notificationsEnabled()
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        made.forEach { id ->
            app.reminders.deleteItem(id) {
                app.repository.delete(id)
                true
            }
        }
    }

    private class Trashed(val item: Item, val reminder: Reminder, val file: String)

    /** An item with everything permanent deletion removes, in the trash since [at]. */
    private suspend fun trashed(at: Long): Trashed {
        val repository = app.repository
        val item = repository.insert(Item(kind = Kind.NOTE, title = run, body = run, createdAt = 1))
        made += item.id
        val file = repository.attachments.write("kept $run".byteInputStream())
        repository.attach(item.id, file, "kept.txt", "text/plain")
        repository.library.putDraft(item.id, run, "unsaved", run, run, 1)
        val reminder = app.reminders.create(item.id, run, LocalDateTime.now().plusDays(2), Recurrence.NONE)!!
        repository.trash(item.id, at)
        // An alert already on screen for it.
        notifications.notify(
            reminder.id.toInt(),
            Notification.Builder(targetContext, ReminderScheduler.CHANNEL).setSmallIcon(R.drawable.ic_notification).build(),
        )
        eventually { shown(reminder.id) }
        return Trashed(item, reminder, file.name)
    }

    private fun shown(id: Long) = notifications.activeNotifications.any { it.id == id.toInt() }

    private fun armed(id: Long) = PendingIntent.getBroadcast(
        targetContext,
        0,
        Intent(targetContext, ReminderReceiver::class.java).setAction(ReminderScheduler.ACTION_FIRE)
            .setData(Uri.parse("tuckcue://reminder/$id")),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    ) != null

    private suspend fun assertUntouched(kept: Trashed) {
        assertNotNull(app.repository.items.get(kept.item.id))
        assertTrue("attachment", app.repository.attachments.exists(kept.file))
        assertNotNull("draft", app.repository.library.draft(kept.item.id))
        assertEquals("reminder", 1, app.repository.reminders.forItem(kept.item.id).size)
        assertTrue("alarm", armed(kept.reminder.id))
        assertTrue("notification", shown(kept.reminder.id))
    }

    private suspend fun searchable() = app.repository.search(run).second.size

    @Test
    fun anItemRestoredAfterTheListIsLeftWithEverythingItOwns(): Unit = runBlocking {
        val kept = trashed(at = 5)
        val deleted = app.reminders.purgeTrash(app.repository, before = 10) {
            app.repository.restoreFromTrash(kept.item.id)
            app.reminders.rearm(kept.item.id)
        }
        assertTrue(kept.item.id !in deleted)
        assertUntouched(kept)
        assertEquals("search", 1, searchable())
    }

    @Test
    fun automaticCleanupChecksTheAgeAgainAsItDeletes(): Unit = runBlocking {
        val kept = trashed(at = 5)
        // Restored and trashed again after the list was made: its 30 days start over.
        app.reminders.purgeTrash(app.repository, before = 10) {
            app.repository.restoreFromTrash(kept.item.id)
            app.reminders.rearm(kept.item.id)
            app.repository.trash(kept.item.id, 20)
        }
        assertNotNull(app.repository.items.get(kept.item.id))
        assertTrue(app.repository.attachments.exists(kept.file))
        assertNotNull(app.repository.library.draft(kept.item.id))
        assertTrue(armed(kept.reminder.id))
    }

    @Test
    fun anExpiredItemGoesCompletely(): Unit = runBlocking {
        val gone = trashed(at = 5)
        assertTrue(gone.item.id in app.reminders.purgeTrash(app.repository, before = 10))
        assertNull(app.repository.items.get(gone.item.id))
        assertTrue(!app.repository.attachments.exists(gone.file))
        assertNull(app.repository.library.draft(gone.item.id))
        assertTrue(!armed(gone.reminder.id))
        eventually { !shown(gone.reminder.id) }
    }

    @Test
    fun emptyTrashLeavesAnItemRestoredWhileItRuns(): Unit = runBlocking {
        val kept = trashed(at = 5)
        val job = Job()
        val stepper = Stepper()
        val model = MainViewModel(app, SavedStateHandle(), CoroutineScope(job + stepper))
        stepper.holding = true
        model.emptyTrash()
        // Runs up to the list query; the next queued task is what would delete.
        stepper.step()
        eventually { stepper.queued > 0 }
        app.repository.restoreFromTrash(kept.item.id)
        app.reminders.rearm(kept.item.id)
        stepper.release()
        while (job.children.any()) job.children.forEach { it.join() }
        assertUntouched(kept)
    }

    @Test
    fun deletingForGoodIgnoresAnItemThatIsNoLongerInTheTrash(): Unit = runBlocking {
        val kept = trashed(at = 5)
        app.repository.restoreFromTrash(kept.item.id)
        app.reminders.rearm(kept.item.id)
        val job = Job()
        MainViewModel(app, SavedStateHandle(), CoroutineScope(job)).delete(kept.item.id)
        while (job.children.any()) job.children.forEach { it.join() }
        assertUntouched(kept)
    }
}
