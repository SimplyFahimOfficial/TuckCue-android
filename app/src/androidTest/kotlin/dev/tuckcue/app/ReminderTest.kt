package dev.tuckcue.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.tasks.ReminderReceiver
import dev.tuckcue.app.tasks.ReminderScheduler
import dev.tuckcue.app.storage.ReminderDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ReminderTest {
    private val notifications = targetContext.getSystemService(NotificationManager::class.java)

    @get:Rule val testName = TestName()

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= 33 && testName.methodName != "deliveryWithoutNotificationPermission") {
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
    fun confirmedReminderFiresOnce(): Unit = runBlocking {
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

        app.repository.delete(item.id)
    }

    /** The buttons of the alert that is showing now, as the system would press them. */
    private fun button(id: Long, label: String) = notifications.activeNotifications.single { it.id == id.toInt() }
        .notification.actions.single { it.title.toString().startsWith(label) }.actionIntent

    /** Delivery of a button press is asynchronous; give an ignored one time to have done harm. */
    private fun PendingIntent.press() {
        send()
        Thread.sleep(3_000)
    }

    private suspend fun stored(id: Long) = app.repository.reminders.get(id)!!

    /** Creates a reminder an hour ahead and delivers its first alert without waiting an hour. */
    private suspend fun delivered(recurrence: Recurrence): Pair<Item, Reminder> {
        val item = newItem()
        val reminder = app.reminders.create(item.id, "Synthetic alert", soon(3_600), recurrence)!!
        app.reminders.onAlarm(reminder.id, reminder.nextAt)
        eventually { shown(reminder.id) }
        return item to reminder
    }

    private suspend fun finish(item: Item, reminder: Reminder) {
        app.reminders.cancel(reminder.id)
        app.repository.delete(item.id)
    }

    @Test
    fun theDoneButtonCompletesAOneOffReminderOnce(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.NONE)
        val done = button(reminder.id, "Done")
        val snooze = button(reminder.id, "Snooze")
        done.send()
        eventually { stored(reminder.id).state == ReminderState.DONE }
        assertTrue(!shown(reminder.id))
        snooze.press()
        assertEquals("a used alert has no working buttons", ReminderState.DONE, stored(reminder.id).state)
        assertNull(stored(reminder.id).snoozedUntil)
        done.press()
        assertEquals(ReminderState.DONE, stored(reminder.id).state)
        app.repository.delete(item.id)
    }

    @Test
    fun aSecondSnoozePressDoesNotPostponeAgain(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.DAILY)
        val series = stored(reminder.id).nextAt
        val snooze = button(reminder.id, "Snooze")
        val done = button(reminder.id, "Done")
        snooze.send()
        eventually { stored(reminder.id).snoozedUntil != null }
        val until = stored(reminder.id).snoozedUntil!!
        assertTrue(until > System.currentTimeMillis() + 500_000)
        assertTrue(!shown(reminder.id))
        snooze.press()
        done.press()
        assertEquals(until, stored(reminder.id).snoozedUntil)
        assertEquals("the series does not move", series, stored(reminder.id).nextAt)

        // The snoozed alert arrives with its own working buttons.
        app.reminders.onAlarm(reminder.id, until)
        eventually { shown(reminder.id) }
        button(reminder.id, "Snooze").send()
        eventually { (stored(reminder.id).snoozedUntil ?: 0) > until }
        finish(item, reminder)
    }

    @Test
    fun buttonsOfAnEarlierOccurrenceDoNothing(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.DAILY)
        val oldDone = button(reminder.id, "Done")
        val oldSnooze = button(reminder.id, "Snooze")
        // The next day's alert replaces it.
        app.reminders.onAlarm(reminder.id, stored(reminder.id).nextAt)
        eventually { button(reminder.id, "Done") != oldDone }
        val before = stored(reminder.id)
        oldDone.press()
        oldSnooze.press()
        assertTrue("today's alert is still showing", shown(reminder.id))
        assertEquals(before, stored(reminder.id))

        button(reminder.id, "Done").send()
        eventually { !shown(reminder.id) }
        assertEquals("Done keeps the series", ReminderState.SCHEDULED to before.nextAt, stored(reminder.id).let { it.state to it.nextAt })
        finish(item, reminder)
    }

    @Test
    fun buttonsOfACancelledReminderDoNothing(): Unit = runBlocking {
        for (recurrence in listOf(Recurrence.NONE, Recurrence.WEEKLY)) {
            val (item, reminder) = delivered(recurrence)
            val done = button(reminder.id, "Done")
            val snooze = button(reminder.id, "Snooze")
            app.reminders.cancel(reminder.id)
            done.press()
            snooze.press()
            assertEquals(ReminderState.CANCELLED, stored(reminder.id).state)
            assertNull(stored(reminder.id).snoozedUntil)
            app.repository.delete(item.id)
        }
    }

    @Test
    fun anAlertMissedWhileOffIsDeliveredWithWorkingButtons(): Unit = runBlocking {
        val item = newItem()
        val reminder = app.reminders.create(item.id, "missed", soon(3_600), Recurrence.NONE)!!
        // What a restart does: reconcile with a clock that is already past the due time.
        ReminderScheduler(targetContext, app.repository.reminders, { reminder.nextAt + 60_000 }).reconcile()
        eventually { shown(reminder.id) }
        button(reminder.id, "Done").send()
        eventually { stored(reminder.id).state == ReminderState.DONE }
        app.repository.delete(item.id)
    }

    /** scripts/permission-check.sh revokes the notification permission before running this. */
    @ScriptOnly
    @Test
    fun deliveryWithoutNotificationPermission(): Unit = runBlocking {
        assertTrue(targetContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
        val item = newItem()
        assertTrue(!app.reminders.notificationsEnabled())
        val reminder = app.reminders.create(item.id, "Synthetic silent", soon(5), Recurrence.NONE)!!
        eventually(60_000) { stored(reminder.id).state == ReminderState.FIRED }
        Thread.sleep(2_000)
        assertTrue(!shown(reminder.id))
        assertEquals("the reminder stays listed", 1, app.repository.reminders.forItem(item.id).size)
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
    @ScriptOnly
    @Test
    fun seedReminderForRebootCheck(): Unit = runBlocking {
        val seconds = InstrumentationRegistry.getArguments().getString("rebootSeedSeconds")!!.toLong()
        val item = newItem()
        app.reminders.create(item.id, "REBOOTCHECK", soon(seconds), Recurrence.NONE)!!
        Unit
    }

    /**
     * A scheduler whose next read of a reminder waits until [proceed], after signalling [read], so an
     * alarm, button press or reconcile can be caught holding a row that is about to be deleted.
     */
    private class Stalled(val real: ReminderDao) : ReminderDao by real {
        val read = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        @Volatile var armed = false

        private suspend fun hold() {
            if (armed && !read.isCompleted) {
                read.complete(Unit)
                proceed.await()
            }
        }

        override suspend fun get(id: Long): Reminder? = real.get(id).also { hold() }
        override suspend fun scheduled(): List<Reminder> = real.scheduled().also { hold() }
    }

    /** Runs [action] on [recurrence]'s reminder, deletes the item while the action holds its row, and checks nothing is left. */
    private fun deletionWinsOver(recurrence: Recurrence, deliveredFirst: Boolean, action: suspend ReminderScheduler.(Reminder) -> Unit) = runBlocking {
        val item = newItem()
        val dao = Stalled(app.repository.reminders)
        val scheduler = ReminderScheduler(targetContext, dao)
        var reminder = scheduler.create(item.id, "race", soon(3_600), recurrence)!!
        if (deliveredFirst) {
            scheduler.onAlarm(reminder.id, reminder.nextAt)
            eventually { shown(reminder.id) }
            reminder = stored(reminder.id)
        }
        dao.armed = true
        val racing = launch(Dispatchers.Default) { scheduler.action(reminder) }
        dao.read.await()
        val deletion = launch(Dispatchers.Default) { scheduler.deleteItem(item.id) { app.repository.delete(item.id); true } }
        delay(1_000)
        dao.proceed.complete(Unit)
        racing.join()
        deletion.join()
        Thread.sleep(2_000)
        val left = shown(reminder.id)
        notifications.cancel(reminder.id.toInt())
        assertTrue("alert left behind", !left)
        assertTrue("alarm left armed", !armed(reminder.id))
        assertNull(app.repository.items.get(item.id))
        assertEquals(emptyList<Reminder>(), app.repository.reminders.forItem(item.id))
    }

    @Test
    fun deletingWhileAOneOffAlarmFiresLeavesNothing() = deletionWinsOver(Recurrence.NONE, false) { onAlarm(it.id, it.nextAt) }

    @Test
    fun deletingWhileARepeatingAlarmReschedulesLeavesNothing() = deletionWinsOver(Recurrence.DAILY, false) { onAlarm(it.id, it.nextAt) }

    @Test
    fun deletingWhileSnoozeIsPressedLeavesNothing() = deletionWinsOver(Recurrence.DAILY, true) { snooze(it.id, it.deliveredAt!!) }

    @Test
    fun deletingWhileDoneIsPressedLeavesNothing() = deletionWinsOver(Recurrence.WEEKLY, true) { done(it.id, it.deliveredAt!!) }

    @Test
    fun deletingWhileRemindersAreReconciledLeavesNothing() = deletionWinsOver(Recurrence.DAILY, false) { reconcile() }

    @Test
    fun alarmsAndButtonsArrivingAfterADeletionDoNothing(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.DAILY)
        val done = button(reminder.id, "Done")
        val snooze = button(reminder.id, "Snooze")
        val next = stored(reminder.id)
        app.reminders.deleteItem(item.id) { app.repository.delete(item.id); true }
        // Cancelling is asynchronous in the notification service.
        eventually { !shown(reminder.id) }
        assertTrue(!armed(reminder.id))
        snooze.press()
        done.press()
        app.reminders.onAlarm(reminder.id, next.nextAt)
        app.reminders.reconcile()
        staysHidden(reminder.id)
        assertTrue(!armed(reminder.id))
        assertNull(app.repository.reminders.get(reminder.id))
        // Deleting again is harmless.
        app.reminders.deleteItem(item.id) { app.repository.delete(item.id); true }
    }

    @Test
    fun doneOnAOneOffReminderCompletesItsTask(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.NONE)
        button(reminder.id, "Done").send()
        eventually { app.repository.items.get(item.id)!!.completedAt != null }
        app.repository.delete(item.id)
    }

    @Test
    fun doneOnARepeatingReminderLeavesItsTaskOpen(): Unit = runBlocking {
        val (item, reminder) = delivered(Recurrence.DAILY)
        button(reminder.id, "Done").send()
        eventually { stored(reminder.id).deliveredAt == null }
        Thread.sleep(1_000)
        assertNull(app.repository.items.get(item.id)!!.completedAt)
        finish(item, reminder)
    }

    @Test
    fun aReminderAskedToKeepItsZoneStoresIt(): Unit = runBlocking {
        val item = newItem()
        val zone = ZoneId.of("Pacific/Auckland")
        val reminder = app.reminders.create(item.id, "Synthetic alert", soon(100_000), Recurrence.NONE, fixed = zone)!!
        assertEquals("Pacific/Auckland", stored(reminder.id).zone)
        finish(item, reminder)
    }
}
