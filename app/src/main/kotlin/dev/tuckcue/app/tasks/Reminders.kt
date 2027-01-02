package dev.tuckcue.app.tasks

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.tuckcue.app.App
import dev.tuckcue.app.MainActivity
import dev.tuckcue.app.R
import dev.tuckcue.app.security.AppLock
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderDao
import dev.tuckcue.app.storage.Repository
import dev.tuckcue.app.storage.ReminderState
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId

object Schedule {
    /** Counted from the first occurrence, so 31 January monthly gives 28 February then 31 March. */
    fun occurrence(start: LocalDateTime, recurrence: Recurrence, n: Int, interval: Int = 1): LocalDateTime {
        val steps = n.toLong() * interval
        return when (recurrence) {
            Recurrence.NONE -> start
            Recurrence.DAILY -> start.plusDays(steps)
            Recurrence.WEEKDAYS -> weekday(start, steps)
            Recurrence.WEEKLY -> start.plusWeeks(steps)
            Recurrence.MONTHLY -> start.plusMonths(steps)
            Recurrence.YEARLY -> start.plusYears(steps)
        }
    }

    /** The [n]th Monday-to-Friday after the first one on or after [start]. */
    private fun weekday(start: LocalDateTime, n: Long): LocalDateTime {
        var day = start
        while (day.dayOfWeek >= DayOfWeek.SATURDAY) day = day.plusDays(1)
        day = day.plusWeeks(n / 5)
        repeat((n % 5).toInt()) {
            do day = day.plusDays(1) while (day.dayOfWeek >= DayOfWeek.SATURDAY)
        }
        return day
    }

    /** A wall time skipped by daylight saving moves forward; a repeated one uses the earlier instant. */
    fun instant(reminder: Reminder, n: Int, currentZone: ZoneId): Long =
        occurrence(LocalDateTime.parse(reminder.startLocal), reminder.recurrence, n, reminder.interval)
            .atZone(reminder.zone?.let(ZoneId::of) ?: currentZone)
            .toInstant().toEpochMilli()

    /**
     * A reminder as it should stand after a restore at [now] in [zone]. Times follow the reminder's
     * own zone if it has one, else the restoring phone's. Missed occurrences are skipped without an
     * alert, a snooze keeps its exact moment, and finished reminders stay finished.
     */
    fun restored(reminder: Reminder, now: Long, zone: ZoneId): Reminder {
        if (reminder.state != ReminderState.SCHEDULED) return reminder.copy(deliveredAt = null)
        val snooze = reminder.snoozedUntil?.takeIf { it > now }
        var index = reminder.occurrence
        if (instant(reminder, index, zone) <= now && reminder.recurrence != Recurrence.NONE) {
            index = nextIndex(reminder, index, now, zone)
        }
        val next = instant(reminder, index, zone)
        return if (next <= now && snooze == null) {
            reminder.copy(state = ReminderState.FIRED, nextAt = next, occurrence = index, snoozedUntil = null, deliveredAt = null)
        } else {
            reminder.copy(nextAt = next, occurrence = index, snoozedUntil = snooze, deliveredAt = null)
        }
    }

    /** First occurrence index after [n] that is later than [after]. */
    fun nextIndex(reminder: Reminder, n: Int, after: Long, zone: ZoneId): Int {
        var index = n + 1
        while (instant(reminder, index, zone) <= after) index++
        return index
    }
}

/** Confirmed reminders only. Uses AlarmManager and never depends on a network or AI provider. */
class ReminderScheduler(
    private val context: Context,
    private val dao: ReminderDao,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** True for an item that is trashed or completed, whose reminders must stay silent. */
    private val quiet: suspend (Long) -> Boolean = { false },
) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val mutex = Mutex()

    fun canUseExactAlarms() = canUseExactAlarms(context)

    fun notificationsEnabled() = notificationsEnabled(context)

    /** Returns the stored reminder, or null when the time is already past. */
    /** With [fixed], the reminder keeps to that time zone instead of following the phone's. */
    suspend fun create(
        itemId: Long, text: String, start: LocalDateTime, recurrence: Recurrence, interval: Int = 1, fixed: ZoneId? = null,
    ): Reminder? = mutex.withLock {
        val draft = Reminder(
            itemId = itemId, text = text.take(200), startLocal = start.toString(), recurrence = recurrence,
            // Once and weekdays have no "every N".
            interval = if (recurrence == Recurrence.NONE || recurrence == Recurrence.WEEKDAYS) 1 else interval.coerceIn(1, 999),
            nextAt = 0, zone = fixed?.id,
        )
        val at = Schedule.instant(draft, 0, zone())
        if (at <= now()) return null
        val reminder = draft.copy(nextAt = at)
        val stored = reminder.copy(id = dao.insert(reminder))
        arm(stored)
        stored
    }

    suspend fun cancel(id: Long) = finish(id, ReminderState.CANCELLED)

    /**
     * Done and Snooze carry the due time of the alert they belong to. A button that was already used,
     * or belongs to an earlier or cancelled alert, matches nothing and is ignored.
     */
    private suspend fun delivered(id: Long, delivery: Long): Reminder? =
        dao.get(id)?.takeIf { it.deliveredAt == delivery && it.state != ReminderState.CANCELLED && !quiet(it.itemId) }

    /**
     * Done on a recurring reminder dismisses this alert and keeps the series. Returns the item of a
     * one-off reminder that was finished, whose task, if it is one, is then complete.
     */
    suspend fun done(id: Long, delivery: Long): Long? = mutex.withLock {
        val reminder = delivered(id, delivery) ?: return@withLock null
        notifications.cancel(id.toInt())
        if (reminder.recurrence == Recurrence.NONE) {
            disarm(id)
            save(reminder.copy(state = ReminderState.DONE, snoozedUntil = null, deliveredAt = null))
            reminder.itemId
        } else {
            save(reminder.copy(deliveredAt = null))
            null
        }
    }

    /** Completes a task and quiets its alerts. A repeating task moves to its next day and keeps its reminders. */
    suspend fun complete(repository: Repository, itemId: Long, now: Long) {
        val item = repository.items.get(itemId)?.takeIf { it.kind == Kind.TASK } ?: return
        if (item.recurrence != Recurrence.NONE) {
            repository.setDone(itemId, true, now)
            dismiss(itemId)
        } else {
            deleteItem(itemId) { repository.setDone(itemId, true, now) != null }
        }
    }

    private suspend fun finish(id: Long, state: ReminderState) = mutex.withLock {
        val reminder = dao.get(id) ?: return@withLock
        disarm(id)
        notifications.cancel(id.toInt())
        save(reminder.copy(state = state, snoozedUntil = null, deliveredAt = null))
    }

    /**
     * Deletes, trashes or completes an item, silencing its reminders under the same lock alarms, Done and Snooze take. An alarm
     * that already read its row therefore finishes first, and its alert and alarm are removed here,
     * or it runs afterwards and finds nothing. [delete] returns false if it decided to leave the
     * item alone, and then its alarms and alerts are left alone too.
     */
    suspend fun deleteItem(itemId: Long, delete: suspend () -> Boolean): Boolean = mutex.withLock {
        val ids = dao.forItem(itemId).map { it.id }
        if (!delete()) return@withLock false
        ids.forEach {
            disarm(it)
            notifications.cancel(it.toInt())
        }
        true
    }

    /**
     * Permanently deletes what has been in the trash since before [before]. Each item is checked
     * again as it is deleted; [listed] lets a test change one in between. Returns what was deleted.
     */
    suspend fun purgeTrash(repository: Repository, before: Long, listed: suspend () -> Unit = {}): List<Long> {
        val ids = repository.items.trashedBefore(before)
        listed()
        return ids.filter { id -> deleteItem(id) { repository.deleteTrashed(id, before) } }
    }

    /**
     * Schedules an item's reminders again after it left the trash or was reopened. Occurrences that
     * passed meanwhile are skipped without an alert, as after a backup restore.
     */
    suspend fun rearm(itemId: Long) = mutex.withLock {
        if (quiet(itemId)) return@withLock
        for (stored in dao.forItem(itemId)) {
            if (stored.state != ReminderState.SCHEDULED) continue
            val reminder = Schedule.restored(stored, now(), zone())
            save(reminder)
            if (reminder.state == ReminderState.SCHEDULED) arm(reminder)
        }
    }

    suspend fun snooze(id: Long, delivery: Long, minutes: Long = 10) = mutex.withLock {
        val reminder = delivered(id, delivery) ?: return@withLock
        notifications.cancel(id.toInt())
        val snoozed = reminder.copy(state = ReminderState.SCHEDULED, snoozedUntil = now() + minutes * 60_000, deliveredAt = null)
        save(snoozed)
        arm(snoozed)
    }

    /**
     * Runs [merge], which may move the reminders of the items [from] to another item, under the lock
     * alarms and buttons take. Schedules and delivery identities stay as they are. Only alerts still
     * showing are posted again, silently, so that they open the item that now holds them.
     */
    suspend fun moving(from: List<Long>, merge: suspend () -> Boolean) = mutex.withLock {
        val moved = from.flatMap { dao.forItem(it) }.map { it.id }
        if (!merge()) return@withLock
        val showing = notifications.activeNotifications.filter { it.notification.channelId == CHANNEL }.map { it.id }.toSet()
        for (id in moved) {
            val reminder = dao.get(id) ?: continue
            val delivery = reminder.deliveredAt ?: continue
            if (id.toInt() in showing) notify(reminder, delivery, quietly = true)
        }
    }

    /** Snooze to a time chosen in the app. False if the reminder is finished or the time has passed. */
    suspend fun snoozeUntil(id: Long, until: Long): Boolean = mutex.withLock {
        val reminder = dao.get(id)?.takeIf { it.state == ReminderState.SCHEDULED || it.state == ReminderState.FIRED }
        if (reminder == null || until <= now() || quiet(reminder.itemId)) return@withLock false
        notifications.cancel(id.toInt())
        val snoozed = reminder.copy(state = ReminderState.SCHEDULED, snoozedUntil = until, deliveredAt = null)
        save(snoozed)
        arm(snoozed)
        true
    }

    /** Clears an item's alerts and their buttons but leaves the schedule, for a repeating task done. */
    suspend fun dismiss(itemId: Long) = mutex.withLock {
        for (reminder in dao.forItem(itemId)) {
            notifications.cancel(reminder.id.toInt())
            if (reminder.deliveredAt != null) save(reminder.copy(deliveredAt = null))
        }
    }

    /** Called when app lock turns on: alerts already showing are replaced by the generic text. */
    suspend fun redactPosted() = mutex.withLock {
        for (shown in notifications.activeNotifications.filter { it.notification.channelId == CHANNEL }) {
            val reminder = dao.get(shown.id.toLong())
            val delivery = reminder?.deliveredAt
            if (reminder == null || delivery == null) notifications.cancel(shown.id) else notify(reminder, delivery, quietly = true)
        }
    }

    private suspend fun save(r: Reminder) =
        dao.updateSchedule(r.id, r.nextAt, r.occurrence, r.snoozedUntil, r.state, r.deliveredAt)

    suspend fun onAlarm(id: Long, expectedAt: Long) = mutex.withLock {
        val reminder = dao.get(id) ?: return@withLock
        // Duplicate or superseded alarms carry a time that no longer matches.
        if (reminder.state != ReminderState.SCHEDULED || due(reminder) != expectedAt || quiet(reminder.itemId)) return@withLock
        deliver(reminder)
    }

    /** Run after boot, app update, clock or zone change, permission change, restore and app start. */
    suspend fun reconcile() = mutex.withLock {
        for (stored in dao.scheduled()) {
            // Recomputed while snoozed too: the series behind a snooze also follows the current zone.
            val reminder = stored.copy(nextAt = Schedule.instant(stored, stored.occurrence, zone()))
            if (reminder != stored) save(reminder)
            // Missed while the phone was off or the app was force-stopped: deliver late, once.
            if (due(reminder) <= now()) deliver(reminder) else arm(reminder)
        }
    }

    private fun due(reminder: Reminder) = reminder.snoozedUntil ?: reminder.nextAt

    private suspend fun deliver(reminder: Reminder) {
        val delivery = due(reminder)
        notify(reminder, delivery)
        val updated = when {
            // A snoozed alert of a recurring series: the series already points at the next time.
            reminder.snoozedUntil != null && reminder.recurrence != Recurrence.NONE && reminder.nextAt > now() ->
                reminder.copy(snoozedUntil = null)
            reminder.recurrence == Recurrence.NONE -> reminder.copy(state = ReminderState.FIRED, snoozedUntil = null)
            else -> {
                val index = Schedule.nextIndex(reminder, reminder.occurrence, now(), zone())
                reminder.copy(occurrence = index, nextAt = Schedule.instant(reminder, index, zone()), snoozedUntil = null)
            }
        }.copy(deliveredAt = delivery)
        save(updated)
        if (updated.state == ReminderState.SCHEDULED) arm(updated) else disarm(updated.id)
    }

    private fun arm(reminder: Reminder) {
        val at = due(reminder)
        val operation = broadcast(ACTION_FIRE, reminder.id, at)
        val fallback = broadcast(ACTION_FIRE, reminder.id, at, FALLBACK)
        if (canUseExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                // Revoking exact-alarm access silently cancels exact alarms. This inexact copy
                // survives it, and is ignored as stale when the exact one has already delivered.
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + FALLBACK_DELAY, fallback)
                return
            } catch (_: SecurityException) {
                // Permission revoked between the check and the call.
            }
        }
        alarms.cancel(fallback)
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    }

    private fun disarm(id: Long) {
        for (slot in listOf("", FALLBACK)) {
            val pending = broadcast(ACTION_FIRE, id, slot = slot)
            alarms.cancel(pending)
            pending.cancel()
        }
    }

    private fun broadcast(action: String, id: Long, at: Long = 0, slot: String = ""): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        // The data URI makes each reminder's PendingIntent distinct; extras alone would not.
        Intent(context, ReminderReceiver::class.java).setAction(action).setData(Uri.parse("tuckcue://reminder/$id$slot"))
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_AT, at),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun createChannel() = createChannel(context)

    private fun notify(reminder: Reminder, delivery: Long, quietly: Boolean = false) {
        createChannel()
        val open = PendingIntent.getActivity(
            context,
            // One per reminder, so each alert opens its own item.
            reminder.id.toInt(),
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_ITEM, reminder.itemId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun base() = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.reminder_title))
            .setContentIntent(open)

        fun action(label: Int, name: String) = Notification.Action.Builder(
            null, context.getString(label), broadcast(name, reminder.id, delivery, "/$delivery"),
        ).build()

        // With app lock on, the alert says nothing about the item.
        val text = if (AppLock.isEnabled(context)) context.getString(R.string.reminder_locked) else reminder.text
        val notification = base()
            .setOnlyAlertOnce(quietly)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            // The lock screen shows no reminder text.
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(base().build())
            .addAction(action(R.string.action_done, ACTION_DONE))
            .addAction(action(R.string.action_snooze, ACTION_SNOOZE))
            // A chosen time needs the pickers, so this one opens the item.
            .addAction(Notification.Action.Builder(null, context.getString(R.string.action_later), open).build())
            .build()
        // Without the permission this is a no-op; the in-app list still shows the reminder.
        notifications.notify(reminder.id.toInt(), notification)
    }

    companion object {
        // These need no storage, so screens can ask before the library has opened.
        fun canUseExactAlarms(context: Context) =
            Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

        fun notificationsEnabled(context: Context): Boolean {
            createChannel(context)
            val notifications = context.getSystemService(NotificationManager::class.java)
            return notifications.areNotificationsEnabled() &&
                notifications.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
        }

        private fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.channel_reminders), NotificationManager.IMPORTANCE_HIGH),
            )
        }

        const val CHANNEL = "reminders"
        const val ACTION_FIRE = "dev.tuckcue.app.FIRE"
        const val ACTION_DONE = "dev.tuckcue.app.DONE"
        const val ACTION_SNOOZE = "dev.tuckcue.app.SNOOZE"
        const val EXTRA_ID = "id"
        const val EXTRA_AT = "at"
        private const val FALLBACK = "/fallback"
        private const val FALLBACK_DELAY = 10 * 60_000L
    }
}

/** Not exported: only our PendingIntents and protected system broadcasts reach it. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        val pending = goAsync()
        app.scope.launch {
            try {
                app.ready.await()
                val id = intent.getLongExtra(ReminderScheduler.EXTRA_ID, -1)
                val at = intent.getLongExtra(ReminderScheduler.EXTRA_AT, 0)
                when (intent.action) {
                    ReminderScheduler.ACTION_FIRE -> app.reminders.onAlarm(id, at)
                    ReminderScheduler.ACTION_DONE -> app.reminders.done(id, at)
                        ?.let { app.reminders.complete(app.repository, it, System.currentTimeMillis()) }
                    ReminderScheduler.ACTION_SNOOZE -> app.reminders.snooze(id, at)
                    Briefing.ACTION -> Briefing.deliver(context, app.repository.db)
                    Briefing.ACTION_DISMISS -> Briefing.dismiss(context, app.repository.db, id)
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_MY_PACKAGE_REPLACED,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
                    -> {
                        app.reminders.reconcile()
                        Briefing.schedule(context)
                    }
                }
            } catch (e: Exception) {
                // A broadcast must not crash the process; the next launch reconciles.
                Log.e("TuckCue", "Reminder event failed: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
