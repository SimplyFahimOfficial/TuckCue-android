package dev.tuckcue.app

import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.tasks.Schedule
import org.junit.Assert.assertEquals
import dev.tuckcue.app.storage.ReminderState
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

    private fun millis(local: String, zone: ZoneId) = LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun aFutureFloatingReminderStaysScheduledWhenRestoredInAnotherZone() {
        // Made in Kolkata for 09:00, restored at 08:00 New York time: still four hours away there.
        val newYork = ZoneId.of("America/New_York")
        val once = reminder("2027-06-01T09:00", Recurrence.NONE).copy(nextAt = millis("2027-06-01T09:00", kolkata))
        val restored = Schedule.restored(once, millis("2027-06-01T08:00", newYork), newYork)
        assertEquals(ReminderState.SCHEDULED, restored.state)
        assertEquals(millis("2027-06-01T09:00", newYork), restored.nextAt)
        // Restored east of where it was made, the same wall time can already be past.
        val tokyo = ZoneId.of("Asia/Tokyo")
        val late = Schedule.restored(once, millis("2027-06-01T10:00", tokyo), tokyo)
        assertEquals(ReminderState.FIRED, late.state)
        assertEquals(null, late.deliveredAt)
    }

    @Test
    fun aFixedZoneReminderKeepsItsInstantWherever() {
        val fixed = reminder("2027-06-01T09:00", Recurrence.NONE, zone = "Asia/Kolkata")
        val due = millis("2027-06-01T09:00", kolkata)
        val newYork = ZoneId.of("America/New_York")
        assertEquals(due, Schedule.restored(fixed, due - 60_000, newYork).nextAt)
        assertEquals(ReminderState.SCHEDULED, Schedule.restored(fixed, due - 60_000, newYork).state)
        assertEquals(ReminderState.FIRED, Schedule.restored(fixed, due + 60_000, newYork).state)
    }

    @Test
    fun missedRepeatsMoveToTheNextOccurrenceWithoutAnAlert() {
        val london = ZoneId.of("Europe/London")
        val daily = reminder("2027-03-20T23:59", Recurrence.DAILY)
        // Restored a week later just after midnight: the next is tonight 23:59, across the DST change.
        val restored = Schedule.restored(daily, millis("2027-03-28T00:01", london), london)
        assertEquals(ReminderState.SCHEDULED, restored.state)
        assertEquals(millis("2027-03-28T23:59", london), restored.nextAt)
        assertEquals(8, restored.occurrence)
        // Restored exactly at an occurrence: that one counts as missed.
        val atDue = Schedule.restored(daily, millis("2027-03-21T23:59", london), london)
        assertEquals(millis("2027-03-22T23:59", london), atDue.nextAt)
    }

    @Test
    fun aSnoozeKeepsItsMomentAndAnExpiredOneIsDropped() {
        val newYork = ZoneId.of("America/New_York")
        val due = millis("2027-06-01T09:00", newYork)
        val snoozed = reminder("2027-06-01T09:00", Recurrence.NONE).copy(snoozedUntil = due + 600_000, deliveredAt = due)
        val pending = Schedule.restored(snoozed, due + 60_000, newYork)
        assertEquals(ReminderState.SCHEDULED, pending.state)
        assertEquals(due + 600_000, pending.snoozedUntil)
        assertEquals(null, pending.deliveredAt)
        val expired = Schedule.restored(snoozed, due + 700_000, newYork)
        assertEquals(ReminderState.FIRED, expired.state)
        assertEquals(null, expired.snoozedUntil)
    }

    @Test
    fun finishedRemindersStayFinished() {
        val done = reminder("2027-06-01T09:00", Recurrence.DAILY).copy(state = ReminderState.DONE, deliveredAt = 5)
        assertEquals(done.copy(deliveredAt = null), Schedule.restored(done, millis("2028-01-01T00:00", kolkata), kolkata))
    }
}
