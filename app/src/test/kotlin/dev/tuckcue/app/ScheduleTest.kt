package dev.tuckcue.app

import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.tasks.Schedule
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class ScheduleTest {
    private val kolkata = ZoneId.of("Asia/Kolkata")

    private fun reminder(start: String, recurrence: Recurrence, zone: String? = null) =
        Reminder(itemId = 1, text = "x", startLocal = start, recurrence = recurrence, zone = zone, nextAt = 0)

    private fun at(reminder: Reminder, n: Int, zone: ZoneId) =
        Instant.ofEpochMilli(Schedule.instant(reminder, n, zone)).atZone(zone).toLocalDateTime()

    @Test
    fun monthEndIsAnchoredOnTheFirstDate() {
        val monthly = reminder("2027-01-31T09:00", Recurrence.MONTHLY)
        assertEquals(LocalDateTime.parse("2027-02-28T09:00"), at(monthly, 1, kolkata))
        assertEquals(LocalDateTime.parse("2027-03-31T09:00"), at(monthly, 2, kolkata))
    }

    @Test
    fun floatingTimeFollowsTheZoneButAFixedZoneDoesNot() {
        val floating = reminder("2027-01-01T09:00", Recurrence.NONE)
        val fixed = floating.copy(zone = "Asia/Kolkata")
        val london = ZoneId.of("Europe/London")
        assertEquals(19_800_000L, Schedule.instant(floating, 0, london) - Schedule.instant(floating, 0, kolkata))
        assertEquals(Schedule.instant(fixed, 0, kolkata), Schedule.instant(fixed, 0, london))
    }

    @Test
    fun daylightSavingGapMovesForwardAndDailyWallTimeIsKept() {
        val london = ZoneId.of("Europe/London")
        val daily = reminder("2027-03-27T01:30", Recurrence.DAILY)
        assertEquals(LocalDateTime.parse("2027-03-28T02:30"), at(daily, 1, london))
        assertEquals(LocalDateTime.parse("2027-03-29T01:30"), at(daily, 2, london))
    }

    @Test
    fun missedOccurrencesAreSkippedToTheNextFutureOne() {
        val weekly = reminder("2027-01-01T09:00", Recurrence.WEEKLY)
        val after = Schedule.instant(weekly, 3, kolkata) + 1
        assertEquals(4, Schedule.nextIndex(weekly, 0, after, kolkata))
    }
}
