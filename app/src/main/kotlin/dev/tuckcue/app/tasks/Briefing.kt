package dev.tuckcue.app.tasks

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room3.useReaderConnection
import dev.tuckcue.app.MainActivity
import dev.tuckcue.app.R
import dev.tuckcue.app.assistant.Pick
import dev.tuckcue.app.assistant.Resurfacing
import dev.tuckcue.app.assistant.ResurfacingPrefs
import dev.tuckcue.app.security.AppLock
import dev.tuckcue.app.storage.Resurfaced
import dev.tuckcue.app.storage.TuckCueDatabase
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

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
 * The optional daily briefing and study review reminder and, with resurfacing on, a weekly summary. An
 * inexact alarm is enough, and one is pending at a time for all; boot, clock and zone changes and app start
 * schedule it again.
 * Quiet hours apply while resurfacing is on. Reminders have their own alarms and are never held back.
 */
object Briefing {
    const val ACTION = "dev.tuckcue.app.BRIEFING"
    const val ACTION_DISMISS = "dev.tuckcue.app.DISMISS_SUGGESTION"
    private const val CHANNEL = "briefing"
    /** The weekly summary and suggestions on their own, so they can be silenced without the daily counts. */
    private const val RESURFACING = "resurfacing"
    private const val NOTIFICATION = -1
    private const val STUDY = "study"
    private const val STUDY_NOTIFICATION = -2

    private fun prefs(context: Context) = context.getSharedPreferences("briefing", Context.MODE_PRIVATE)

    fun isOn(context: Context) = prefs(context).getBoolean("on", false)

    fun studyOn(context: Context) = prefs(context).getBoolean("study", false)

    fun setStudy(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("study", on).remove("next").apply()
        if (!on) context.getSystemService(NotificationManager::class.java).cancel(STUDY_NOTIFICATION)
        schedule(context)
    }

    private fun weeklyOn(context: Context) = ResurfacingPrefs(context).let { it.on && it.weekly }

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
        val daily = isOn(context) || studyOn(context)
        if (!daily && !weeklyOn(context)) return alarms.cancel(pending)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val today = LocalDate.now(zone)
        var upcoming = next(LocalDateTime.now(), minute(context))
        // Alone, the weekly summary wakes the phone once a week, on Sunday.
        if (!daily) upcoming = upcoming.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
        val computed = upcoming.atZone(zone).toInstant().toEpochMilli()
        // Today's is kept if its inexact alarm has not arrived yet or quiet hours put it off.
        var at = prefs(context).getLong("next", 0).takeIf {
            it in today.atStartOfDay(zone).toInstant().toEpochMilli()..computed &&
                prefs(context).getLong("last", Long.MIN_VALUE) != today.toEpochDay()
        } ?: computed
        val quiet = ResurfacingPrefs(context)
        if (quiet.on) {
            val wanted = Instant.ofEpochMilli(maxOf(at, now)).atZone(zone).toLocalDateTime()
            at = Resurfacing.afterQuiet(wanted, quiet.quietFrom, quiet.quietTo).atZone(zone).toInstant().toEpochMilli()
        }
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

    /** "This week" for the weekly summary: counts only. */
    private suspend fun weekLine(db: TuckCueDatabase, today: LocalDate, zone: ZoneId): String {
        val since = today.minusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
        val day = today.toEpochDay()
        return db.useReaderConnection { connection ->
            suspend fun count(sql: String) = connection.usePrepared(sql) { it.step(); it.getLong(0).toInt() }
            val saved = count("SELECT count(*) FROM items WHERE captureStatus = 'SAVED' AND deletedAt IS NULL AND createdAt >= $since")
            val due = count(
                "SELECT count(*) FROM items WHERE deletedAt IS NULL AND archivedAt IS NULL AND completedAt IS NULL " +
                    "AND dueDay BETWEEN $day AND ${day + 7}",
            )
            listOfNotNull("$saved saved in the last 7 days".takeIf { saved > 0 }, "$due due in the next 7".takeIf { due > 0 })
                .joinToString(" · ")
        }
    }

    /**
     * Posts at most one notification a day, none when there is nothing to say or during quiet hours,
     * and schedules the next. Item titles are named only while app lock is off.
     */
    suspend fun deliver(context: Context, db: TuckCueDatabase, now: LocalDateTime = LocalDateTime.now()) {
        val today = now.toLocalDate()
        val resurfacing = ResurfacingPrefs(context)
        val daily = isOn(context)
        val quiet = resurfacing.on && Resurfacing.quiet(now.hour * 60 + now.minute, resurfacing.quietFrom, resurfacing.quietTo)
        val study = studyOn(context)
        if ((!daily && !study && !weeklyOn(context)) || quiet || prefs(context).getLong("last", Long.MIN_VALUE) == today.toEpochDay()) {
            return schedule(context)
        }
        val zone = ZoneId.systemDefault()
        val millis = System.currentTimeMillis()
        val weekly = weeklyOn(context) && Resurfacing.weeklyDue(today, prefs(context).getLong("lastWeekly", Long.MIN_VALUE))
        if (study) remindStudy(context, db, today)
        if (!daily && !weekly) {
            // Marked as handled, or the alarm that just fired would be set again for now.
            prefs(context).edit().putLong("last", today.toEpochDay()).apply()
            return schedule(context)
        }
        val picks = if (!resurfacing.on) emptyList() else {
            Resurfacing.load(db, if (weekly) 3 else 1, millis, zone, unseenSince = millis - Resurfacing.REPEAT_DAYS * 86_400_000L)
        }
        val due = if (daily) counts(db, today, zone).line() else ""
        val lines = listOf(due, if (weekly) weekLine(db, today, zone) else "").filter { it.isNotEmpty() }.toMutableList()
        prefs(context).edit().putLong("last", today.toEpochDay())
            .apply { if (weekly) putLong("lastWeekly", today.toEpochDay()) }.apply()
        schedule(context)
        if (lines.isEmpty() && picks.isEmpty()) return
        picks.forEach { db.knowledge().put(Resurfaced(it.id, millis)) }
        // The lock is read after the writes, and held against redact() until posted, so a summary naming
        // items cannot appear after app lock turned on.
        synchronized(this) {
            val named = !AppLock.isEnabled(context)
            if (picks.isNotEmpty()) {
                lines += if (named) picks.joinToString("\n") { "${it.reason.label}: ${it.title}" } else "${picks.size} to look at again"
            }
            // Anything with today's counts stays on the briefing's channel.
            val channel = if (due.isNotEmpty()) CHANNEL else RESURFACING
            val title = if (weekly) R.string.weekly_title else R.string.briefing_title
            post(context, channel, title, lines.joinToString("\n"), if (named) picks else emptyList())
        }
    }

    /** How many cards are due, never what they ask, so the app lock has nothing to hide. */
    private suspend fun remindStudy(context: Context, db: TuckCueDatabase, today: LocalDate) {
        val due = db.useReaderConnection { connection ->
            connection.usePrepared(
                "SELECT count(*) FROM study_cards JOIN items ON items.id = itemId WHERE deletedAt IS NULL AND study_cards.dueDay <= ?",
            ) {
                it.bindLong(1, today.toEpochDay())
                it.step()
                it.getLong(0).toInt()
            }
        }
        if (due == 0) return
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(STUDY, context.getString(R.string.channel_study), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                // Extras do not tell two PendingIntents apart, and reminder 1 uses this request code too.
                .setData(Uri.parse("tuckcue://study")).putExtra(MainActivity.EXTRA_ROUTE, "study"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notifications.notify(
            STUDY_NOTIFICATION,
            Notification.Builder(context, STUDY).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.study_title))
                .setContentText(context.resources.getQuantityString(R.plurals.cards_due, due, due))
                .setContentIntent(open).setAutoCancel(true).build(),
        )
    }

    private fun post(context: Context, channel: String, title: Int, text: String, named: List<Pick>) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.channel_briefing), NotificationManager.IMPORTANCE_DEFAULT),
        )
        // Whoever had silenced the one channel before it was split keeps both silent.
        val importance = notifications.getNotificationChannel(CHANNEL).importance
        notifications.createNotificationChannel(
            NotificationChannel(RESURFACING, context.getString(R.string.channel_resurfacing), importance),
        )
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun base() = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(title)).setContentIntent(open)
        val notification = base().setContentText(text.replace("\n", " · ")).setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(base().build()).setAutoCancel(true)
        named.take(3).forEach { pick ->
            val dismiss = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, ReminderReceiver::class.java).setAction(ACTION_DISMISS)
                    .setData(Uri.parse("tuckcue://suggestion/${pick.id}")).putExtra(ReminderScheduler.EXTRA_ID, pick.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val label = context.getString(R.string.action_not_again, pick.title.take(20))
            notification.addAction(Notification.Action.Builder(null, label, dismiss).build())
        }
        notifications.notify(NOTIFICATION, notification.build())
    }

    /** The owner asked not to see this item suggested again. */
    suspend fun dismiss(context: Context, db: TuckCueDatabase, itemId: Long) {
        db.knowledge().put(Resurfaced(itemId, System.currentTimeMillis(), dismissed = true))
        redact(context)
    }

    /** Takes a posted summary down, for when app lock turns on and it may name items. */
    fun redact(context: Context) = synchronized(this) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }
}
