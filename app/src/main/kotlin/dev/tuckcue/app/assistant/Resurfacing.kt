package dev.tuckcue.app.assistant

import android.content.Context
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.ItemDay
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.ResurfaceRow
import dev.tuckcue.app.storage.Resurfaced
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.storage.TuckCueDatabase
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

enum class Reason(val label: String) {
    DEADLINE("Coming up"), UNFINISHED("Unfinished"), RELATED("Older, related to something recent"), FORGOTTEN("Not opened for a while")
}

data class Pick(val id: Long, val title: String, val reason: Reason, val day: Long? = null)

/** Choosing what to bring back. Pure, so it is the same on Home and in a notification. */
object Resurfacing {
    const val FORGOTTEN_DAYS = 30
    const val AHEAD_DAYS = 7
    /** An item named in a notification is not named again for this long. */
    const val REPEAT_DAYS = 30
    private const val DAY = 86_400_000L

    /**
     * At most [limit] picks, taking each reason in turn so one kind does not crowd out the rest.
     * Dismissed items never return. With [unseenSince] set, items shown after it are skipped too.
     */
    fun select(
        rows: List<ResurfaceRow>,
        dated: List<ItemDay>,
        seen: List<Resurfaced>,
        now: Long,
        today: Long,
        limit: Int,
        unseenSince: Long? = null,
    ): List<Pick> {
        val memory = seen.associateBy { it.itemId }
        val open = rows.distinctBy { it.id }.filter { row ->
            val past = memory[row.id]
            past?.dismissed != true && (unseenSince == null || past == null || past.shownAt < unseenSince) &&
                row.completedAt == null && row.status != EntryStatus.DONE
        }
        val dates = dated.associate { it.itemId to it.day }
        fun soon(row: ResurfaceRow) = listOfNotNull(row.dueDay, dates[row.id]).filter { it in today..today + AHEAD_DAYS }.minOrNull()
        fun touched(row: ResurfaceRow) = row.lastOpenedAt ?: row.createdAt
        fun old(row: ResurfaceRow) = touched(row) < now - FORGOTTEN_DAYS * DAY

        val deadlines = open.mapNotNull { row -> soon(row)?.let { Pick(row.id, row.title, Reason.DEADLINE, it) } }.sortedBy { it.day }
        val unfinished = open.filter {
            it.status == EntryStatus.ACTIVE ||
                // A saved page never opened, once it has had a couple of days.
                (it.lastOpenedAt == null && it.linkState in READABLE && it.createdAt < now - 2 * DAY)
        }.sortedBy(::touched).map { Pick(it.id, it.title, Reason.UNFINISHED) }
        val recentTags = rows.filter { it.createdAt >= now - AHEAD_DAYS * DAY || soon(it) != null }.flatMap { Tags.list(it.userTags) }.toSet()
        val related = open.filter { row ->
            (row.kind == Kind.NOTE || row.kind == Kind.TEXT) && old(row) && Tags.list(row.userTags).any { it in recentTags }
        }.map { Pick(it.id, it.title, Reason.RELATED) }
        // Never shown first, then a different mix each day that stays the same within the day.
        val forgotten = open.filter { it.kind != Kind.TASK && old(it) }
            .sortedWith(compareBy<ResurfaceRow> { memory[it.id]?.shownAt ?: 0L }.thenBy { scramble(it.id * 31 + today) })
            .map { Pick(it.id, it.title, Reason.FORGOTTEN) }

        val queues = listOf(deadlines, unfinished, related, forgotten).map { ArrayDeque(it) }
        val picked = LinkedHashMap<Long, Pick>()
        while (picked.size < limit && queues.any { it.isNotEmpty() }) {
            for (queue in queues) {
                if (picked.size >= limit) break
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    if (picked.putIfAbsent(next.id, next) == null) break
                }
            }
        }
        return picked.values.toList()
    }

    private val READABLE = setOf(LinkState.ARTICLE, LinkState.PARTIAL)

    private fun scramble(value: Long): Long = (value * -7046029254386353131L).ushr(17)

    suspend fun load(
        db: TuckCueDatabase,
        limit: Int,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        unseenSince: Long? = null,
    ): List<Pick> {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
        val knowledge = db.knowledge()
        val rows = knowledge.current(today, today + AHEAD_DAYS, now - AHEAD_DAYS * DAY) + knowledge.forgotten(now - FORGOTTEN_DAYS * DAY)
        return select(rows, knowledge.datedBetween(today, today + AHEAD_DAYS), knowledge.resurfaced(), now, today, limit, unseenSince)
    }

    /** Minutes after midnight, [from] included and [to] not; the window may cross midnight. */
    fun quiet(minute: Int, from: Int, to: Int): Boolean =
        if (from <= to) minute in from until to else minute >= from || minute < to

    /** [time] itself, or the end of the quiet window it falls in. */
    fun afterQuiet(time: LocalDateTime, from: Int, to: Int): LocalDateTime {
        if (!quiet(time.hour * 60 + time.minute, from, to)) return time
        val end = time.toLocalDate().atTime(LocalTime.of(to / 60, to % 60))
        return if (end > time) end else end.plusDays(1)
    }

    /** The weekly summary is due if seven days or more have passed since the last one. */
    fun weeklyDue(today: LocalDate, lastDay: Long) = lastDay == Long.MIN_VALUE || today.toEpochDay() - lastDay >= 7
}

/** Off until the owner turns it on. Not part of a backup. */
class ResurfacingPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("resurfacing", Context.MODE_PRIVATE)

    var on: Boolean
        get() = prefs.getBoolean("on", false)
        set(value) = prefs.edit().putBoolean("on", value).apply()

    var weekly: Boolean
        get() = prefs.getBoolean("weekly", false)
        set(value) = prefs.edit().putBoolean("weekly", value).apply()

    var quietFrom: Int
        get() = prefs.getInt("quietFrom", 22 * 60)
        set(value) = prefs.edit().putInt("quietFrom", value).apply()

    var quietTo: Int
        get() = prefs.getInt("quietTo", 7 * 60)
        set(value) = prefs.edit().putInt("quietTo", value).apply()
}
