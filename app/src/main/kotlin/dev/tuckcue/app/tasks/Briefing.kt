package dev.tuckcue.app.tasks

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.room3.useReaderConnection
import dev.tuckcue.app.MainActivity
import dev.tuckcue.app.R
import dev.tuckcue.app.storage.TuckCueDatabase
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** What needs attention today, as counts only, so the notification never carries private text. */
data class BriefingCounts(val overdue: Int, val today: Int, val reminders: Int, val suggestions: Int) {
    fun line(): String = listOfNotNull(
        "$overdue overdue".takeIf { overdue > 0 },
        "$today due today".takeIf { today > 0 },
        "$reminders reminder(s) today".takeIf { reminders > 0 },
        "$suggestions to review".takeIf { suggestions > 0 },
    ).joinToString(" · ")
}

/**
 * The optional daily briefing. An inexact alarm is enough, and one is pending at a time; boot, clock
 * and zone changes and app start schedule it again.
 */
object Briefing {
    const val ACTION = "dev.tuckcue.app.BRIEFING"
    private const val CHANNEL = "briefing"
    private const val NOTIFICATION = -1

    private fun prefs(context: Context) = context.getSharedPreferences("briefing", Context.MODE_PRIVATE)

    fun isOn(context: Context) = prefs(context).getBoolean("on", false)

    /** Minutes after midnight. */
    fun minute(context: Context) = prefs(context).getInt("minute", 8 * 60)

    fun set(context: Context, on: Boolean, minute: Int = minute(context)) {
        prefs(context).edit().putBoolean("on", on).putInt("minute", minute).remove("next").apply()
        schedule(context)
    }

    /** The next time the wall clock reads [minute], strictly after [now]. */
    fun next(now: LocalDateTime, minute: Int): LocalDateTime {
        val today = now.toLocalDate().atTime(LocalTime.of(minute / 60, minute % 60))
        return if (today > now) today else today.plusDays(1)
    }

    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (!isOn(context)) return alarms.cancel(pending)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val today = LocalDate.now(zone)
        // Today's is kept if its inexact alarm has not arrived yet, so opening the app does not skip it.
        val waiting = prefs(context).getLong("next", 0).takeIf {
            it in today.atStartOfDay(zone).toInstant().toEpochMilli()..now && prefs(context).getLong("last", Long.MIN_VALUE) != today.toEpochDay()
        }
        val at = waiting ?: next(LocalDateTime.now(), minute(context)).atZone(zone).toInstant().toEpochMilli()
        prefs(context).edit().putLong("next", at).apply()
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
    }

    suspend fun counts(db: TuckCueDatabase, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): BriefingCounts {
        val day = today.toEpochDay()
        val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val tasks = "SELECT count(*) FROM items WHERE kind = 'TASK' AND captureStatus = 'SAVED' AND deletedAt IS NULL " +
            "AND archivedAt IS NULL AND completedAt IS NULL AND dueDay"
        return db.useReaderConnection { connection ->
            suspend fun count(sql: String) = connection.usePrepared(sql) { it.step(); it.getLong(0).toInt() }
            BriefingCounts(
                count("$tasks < $day"),
                count("$tasks = $day"),
                count(
                    "SELECT count(*) FROM reminders JOIN items ON items.id = itemId WHERE state = 'SCHEDULED' " +
                        "AND deletedAt IS NULL AND completedAt IS NULL AND COALESCE(snoozedUntil, nextAt) >= $start " +
                        "AND COALESCE(snoozedUntil, nextAt) < $end",
                ),
                count(
                    "SELECT count(*) FROM facts JOIN items ON items.id = itemId WHERE type = 'ACTION' AND state = 'FOUND' " +
                        "AND deletedAt IS NULL AND archivedAt IS NULL AND items.kind != 'TASK'",
                ),
            )
        }
    }

    /** Posts at most one briefing a day, none when there is nothing to say, and schedules the next. */
    suspend fun deliver(context: Context, db: TuckCueDatabase) {
        val today = LocalDate.now()
        if (!isOn(context) || prefs(context).getLong("last", Long.MIN_VALUE) == today.toEpochDay()) return schedule(context)
        val line = counts(db, today).line()
        prefs(context).edit().putLong("last", today.toEpochDay()).apply()
        schedule(context)
        if (line.isEmpty()) return
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.channel_briefing), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notifications.notify(
            NOTIFICATION,
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.briefing_title)).setContentText(line)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build(),
        )
    }
}
