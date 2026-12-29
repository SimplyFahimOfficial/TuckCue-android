package dev.tuckcue.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.tasks.ReminderReceiver
import dev.tuckcue.app.tasks.ReminderScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ReminderTest {
    private val notifications = targetContext.getSystemService(NotificationManager::class.java)

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 31) shell("appops set ${targetContext.packageName} SCHEDULE_EXACT_ALARM allow")
    }

    private fun shown(id: Long) = notifications.activeNotifications.any { it.id == id.toInt() }

    private suspend fun newItem(): Item {
        app.ready.await()
        return app.repository.insert(Item(kind = Kind.TASK, title = "Synthetic task", createdAt = System.currentTimeMillis()))
    }

    private fun soon(seconds: Long) = LocalDateTime.now().plusSeconds(seconds)

    /** Posting is asynchronous, so "nothing shown" is only meaningful after giving it time to appear. */
    private fun staysHidden(id: Long) {
        Thread.sleep(2_000)
        assertTrue(!shown(id))
    }

    /** Whether either alarm slot of a reminder still has a PendingIntent. */
    private fun armed(id: Long) = listOf("", "/fallback").any { slot ->
        PendingIntent.getBroadcast(
            targetContext,
            0,
            Intent(targetContext, ReminderReceiver::class.java).setAction(ReminderScheduler.ACTION_FIRE)
                .setData(Uri.parse("tuckcue://reminder/$id$slot")),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) != null
    }

    @Test
    fun confirmedReminderFiresOnceAndCanBeSnoozedAndCompleted(): Unit = runBlocking {
        val item = newItem()
        assertNull(app.reminders.create(item.id, "past", soon(-60), Recurrence.NONE))
        val reminder = app.reminders.create(item.id, "Pay synthetic fee", soon(5), Recurrence.NONE)!!
        assertTrue(app.reminders.canUseExactAlarms())
        eventually(60_000) { shown(reminder.id) }
        // The alert is posted just before the row is updated.
        eventually { app.repository.reminders.get(reminder.id)!!.state == ReminderState.FIRED }
        val notification = notifications.activeNotifications.single { it.id == reminder.id.toInt() }.notification
        assertNull(notification.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))

        // The same alarm delivered twice must not alert twice.
        notifications.cancel(reminder.id.toInt())
        eventually { !shown(reminder.id) }
        app.reminders.onAlarm(reminder.id, reminder.nextAt)
        staysHidden(reminder.id)

        app.reminders.snooze(reminder.id, minutes = 10)
        app.repository.reminders.get(reminder.id)!!.let {
            assertEquals(ReminderState.SCHEDULED, it.state)
            assertTrue(it.snoozedUntil!! > System.currentTimeMillis() + 500_000)
        }
        // A snooze that is already due alerts again.
        app.reminders.snooze(reminder.id, minutes = 0)
        eventually(60_000) { shown(reminder.id) }
        app.reminders.done(reminder.id)
        assertEquals(ReminderState.DONE, app.repository.reminders.get(reminder.id)!!.state)
        app.reminders.snooze(reminder.id)
        assertEquals("a stale Snooze cannot revive it", ReminderState.DONE, app.repository.reminders.get(reminder.id)!!.state)
        app.repository.delete(item.id)
    }

    @Test
    fun cancellingRemovesTheAlarm(): Unit = runBlocking {
        val item = newItem()
        val reminder = app.reminders.create(item.id, "cancelled", soon(3), Recurrence.DAILY)!!
        assertTrue(armed(reminder.id))
        app.reminders.cancel(reminder.id)
        assertTrue("the alarms are removed, not merely ignored", !armed(reminder.id))
        Thread.sleep(8_000)
        assertTrue(!shown(reminder.id))
        app.reminders.onAlarm(reminder.id, reminder.nextAt)
        staysHidden(reminder.id)
        app.repository.delete(item.id)
    }

    @Test
    fun missedAndZoneChangedRemindersAreReconciled(): Unit = runBlocking {
        val item = newItem()
        var zone = ZoneId.of("Asia/Kolkata")
        var now = System.currentTimeMillis()
        val scheduler = ReminderScheduler(targetContext, app.repository.reminders, { now }, { zone })
        val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone).plusDays(2).withNano(0)
        val daily = scheduler.create(item.id, "daily", start, Recurrence.DAILY)!!

        zone = ZoneId.of("Europe/London")
        scheduler.reconcile()
        val moved = app.repository.reminders.get(daily.id)!!
        assertEquals("same wall time in the new zone", start.atZone(zone).toInstant().toEpochMilli(), moved.nextAt)

        now = moved.nextAt + 3 * 86_400_000L + 1
        scheduler.reconcile()
        val caughtUp = app.repository.reminders.get(daily.id)!!
        // Posting a notification is asynchronous.
        eventually { shown(daily.id) }
        assertTrue("missed days are not replayed", caughtUp.nextAt > now && caughtUp.nextAt <= now + 86_400_000L)
        scheduler.cancel(daily.id)
        app.repository.delete(item.id)
    }

    /** Driven by scripts/reboot-check.sh, which reboots the emulator and watches for the alert. */
    @Test
    fun seedReminderForRebootCheck(): Unit = runBlocking {
        // Does nothing unless the script passes a delay.
        val seconds = InstrumentationRegistry.getArguments().getString("rebootSeedSeconds")?.toLong() ?: return@runBlocking
        val item = newItem()
        app.reminders.create(item.id, "REBOOTCHECK", soon(seconds), Recurrence.NONE)!!
        Unit
    }
}
