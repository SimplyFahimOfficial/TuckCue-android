package dev.tuckcue.app

import dev.tuckcue.app.extract.LocalAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class LocalAnalyzerTest {
    private val tuesday = LocalDate.of(2026, 12, 29)

    @Test
    fun masterPlanNoteCrossesTheYearAndSkipsThePaidFee() {
        val result = LocalAnalyzer.analyze(
            "Buy a notebook tomorrow. Registration ₹2,500 due Friday. Already paid the exam fee.",
            tuesday,
        )
        assertEquals(2, result.actions.size)
        assertEquals(LocalDate.of(2026, 12, 30), result.actions[0].due?.date)
        assertEquals(LocalDate.of(2027, 1, 1), result.actions[1].due?.date)
        assertEquals(250_000L to "INR", result.amounts.single().let { it.minor to it.currency })
    }

    @Test
    fun beforeFridayIsSuggestedWithItsWording() {
        val result = LocalAnalyzer.analyze("Buy a notebook tomorrow. Pay registration fees before Friday.", tuesday)
        assertEquals(listOf(LocalDate.of(2026, 12, 30), LocalDate.of(2027, 1, 1)), result.actions.map { it.due?.date })
        assertEquals("Friday", result.actions[1].due?.dateText)
    }

    @Test
    fun relativeWordsStayUnresolvedWithoutASourceDate() {
        val hit = LocalAnalyzer.analyze("Submit the form tomorrow", null).actions.single().due!!
        assertNull(hit.date)
        assertEquals("no source date", hit.note)
    }

    @Test
    fun explicitDatesNumericAmbiguityAndTimes() {
        val result = LocalAnalyzer.analyze(
            "Exam on 12 January 2027 at 9:30 am. Fee due 03/04/2027. Call at 17:00 on 2027-02-05. Trip Jan 3",
            tuesday,
        )
        assertEquals(
            listOf("2027-01-12", "2027-04-03", "2027-02-05", "2027-01-03"),
            result.dates.map { it.date.toString() },
        )
        assertTrue(result.dates[1].note!!.contains("day/month"))
        assertEquals(LocalTime.of(17, 0), result.actions.single { it.text.startsWith("Call") }.time)
    }

    @Test
    fun impossibleDatesDoNotCrash() {
        assertTrue(LocalAnalyzer.analyze("Pay by 31/02/2027 or 45 Jan", tuesday).dates.all { it.date == null })
    }

    @Test
    fun hindiAndBengaliDigitsAndWords() {
        val hindi = LocalAnalyzer.analyze("फीस ₹१,५०० आज जमा करें।", tuesday)
        assertEquals(150_000L, hindi.amounts.single().minor)
        assertEquals(tuesday, hindi.actions.single().due?.date)
        val bengali = LocalAnalyzer.analyze("আগামীকাল ৫০০ টাকা জমা দিন।", tuesday)
        assertEquals(tuesday.plusDays(1), bengali.dates.single().date)
        assertEquals(50_000L to "BDT", bengali.amounts.single().let { it.minor to it.currency })
        // "कल" is both yesterday and tomorrow.
        assertNull(LocalAnalyzer.analyze("कल फीस जमा करें", tuesday).actions.single().due!!.date)
    }

    @Test
    fun normalizationMakesVariantsComparable() {
        assertEquals("2500 1500 100000", LocalAnalyzer.normalize("२,५०० ১৫০০ 1,00,000"))
        assertEquals("क्ष", LocalAnalyzer.normalize("क्\u200Dष"))
    }
}
