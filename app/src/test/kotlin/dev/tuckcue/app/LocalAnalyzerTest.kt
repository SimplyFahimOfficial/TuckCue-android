package dev.tuckcue.app

import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.extract.LocalFacts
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
        val dates = LocalAnalyzer.analyze("Pay by 31/02/2027 or 45 Jan", tuesday).dates
        assertTrue(dates.isNotEmpty() && dates.all { it.date == null })
    }

    @Test
    fun hindiAndBengaliDigitsAndWords() {
        val hindi = LocalAnalyzer.analyze("फीस ₹१,५०० आज जमा करें।", tuesday)
        assertEquals(150_000L, hindi.amounts.single().minor)
        assertEquals(tuesday, hindi.actions.single().due?.date)
        val bengali = LocalAnalyzer.analyze("আগামীকাল ৫০০ টাকা জমা দিন।", tuesday)
        assertEquals(tuesday.plusDays(1), bengali.dates.single().date)
        assertEquals(50_000L to "INR", bengali.amounts.single().let { it.minor to it.currency })
        // "कल" is both yesterday and tomorrow.
        assertNull(LocalAnalyzer.analyze("कल फीस जमा करें", tuesday).actions.single().due!!.date)
    }

    private fun dates(text: String) = LocalAnalyzer.analyze(text, tuesday).dates.map { it.date?.toString() }

    private fun amounts(text: String) = LocalAnalyzer.analyze(text, tuesday).amounts.map { it.minor to it.currency }

    @Test
    fun abbreviationPeriodsDoNotSplitDatesOrAmounts() {
        assertEquals(listOf("2027-01-05"), dates("Submit the form by Jan. 5, 2027."))
        assertEquals(listOf("2027-09-30"), dates("Fee due Sept. 30, 2027"))
        assertEquals(listOf(50_000L to "INR"), amounts("Pay rs. 500 by Friday"))
    }

    @Test
    fun commonDateSpellingsAndLastWeekday() {
        listOf("05-Jan-2027", "5th of January 2027", "January 5,2027", "5 January, 2027").forEach {
            assertEquals(it, listOf("2027-01-05"), dates(it))
        }
        assertEquals(listOf<String?>(null), dates("Met him last Friday"))
    }

    @Test
    fun scaleWordsMultiplyAndLookalikesDoNot() {
        assertEquals(listOf(15_000_000L to "INR"), amounts("Loan ₹1.5 lakh"))
        assertEquals(listOf(2_000_000_000L to "INR"), amounts("Budget Rs 2 crore"))
        assertEquals(listOf(500_000L to "INR"), amounts("Salary ₹5k"))
        assertEquals(listOf(15_000_000L to "INR"), amounts("1.5 लाख रुपये"))
        assertEquals(listOf(500L to "INR"), amounts("Auto ₹5 km"))
        assertEquals(listOf(50_000L to "INR"), amounts("Total 500 INR"))
        listOf("Coffee €12,50", "Coffee 12,50 INR", "12,50 rupees").forEach {
            assertEquals("a decimal comma is not guessed: $it", emptyList<Pair<Long, String>>(), amounts(it))
        }
        assertEquals(listOf(2_000_000_000L to "INR"), amounts("Rs 2 cr"))
        assertEquals(listOf(15_000_000L to "INR"), amounts("Flat ₹1.5L"))
        assertEquals("a spaced l is litres, not lakh", listOf(500L to "INR"), amounts("₹5 l of milk"))
    }

    @Test
    fun onlyGroupingCommasAreRemoved() {
        assertEquals("5,2027 1001,2500,75 12,50", LocalAnalyzer.normalize("5,2027 1001,2500,75 12,50"))
        assertEquals("5000 100000 123456.50", LocalAnalyzer.normalize("5,000 1,00,000 1,23,456.50"))
    }

    @Test
    fun normalizationMakesVariantsComparable() {
        assertEquals("2500 1500 100000", LocalAnalyzer.normalize("२,५०० ১৫০০ 1,00,000"))
        assertEquals("क्ष", LocalAnalyzer.normalize("क्\u200Dष"))
    }

    private fun stored(text: String) = LocalFacts.of(Item(kind = Kind.NOTE, title = "", body = text, createdAt = 0))
        .filter { it.type == FactType.AMOUNT }.map { it.value to it.low }

    @Test
    fun aBankCreditSuffixIsNotCrore() {
        assertEquals(listOf(500_000L to "INR"), amounts("INR 5,000.00 Cr credited to your account"))
        assertEquals(listOf(500_000L to true), stored("INR 5,000.00 Cr credited"))
        assertEquals(listOf(2_500_000_000L to false), stored("Budget Rs 2.5 Cr"))
        assertEquals(listOf(1_000_000_000_000L to "INR"), amounts("Rs 1000 crore"))
        assertEquals(listOf(1_500_000_000_000L to "INR"), amounts("Revenue ₹ 1500 cr this year"))
        assertEquals(listOf(500_000L to "INR"), amounts("Rs 5,000 Cr, balance updated"))
    }

    @Test
    fun takaWrittenInBengaliIsReadAsRupees() {
        assertEquals(listOf(50_000L to "INR"), amounts("৫০০ টাকা"))
        assertEquals(listOf(50_000L to "BDT"), amounts("৳500"))
        assertEquals(listOf(50_000L to "BDT"), amounts("BDT 500"))
    }

    @Test
    fun twoDigitYearsAreThisCentury() {
        assertEquals(listOf("2025-01-05"), dates("Debited on 05-Jan-25"))
        assertEquals(listOf("2025-01-05"), dates("Party on 5 Jan '25"))
        assertEquals(listOf("2027-01-05"), dates("Meet 5 Jan 10 am"))
        assertEquals(listOf("2027-01-05"), dates("Sale Jan 5-10"))
    }

    @Test
    fun theVerbMayIsNotTheMonth() {
        assertEquals(emptyList<String>(), dates("Only 5 may attend"))
        assertEquals(emptyList<String>(), dates("You may 2 times retry"))
        assertEquals(listOf("2027-05-05"), dates("Due 5 May"))
        assertEquals(listOf("2027-05-05"), dates("due 5 may 2027"))
        assertEquals(listOf("2027-05-05"), dates("May 5"))
    }
}
