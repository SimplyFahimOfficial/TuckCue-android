package dev.tuckcue.app

import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Snippet
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.tasks.Briefing
import dev.tuckcue.app.tasks.BriefingCounts
import dev.tuckcue.app.tasks.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class IntelligenceLogicTest {
    private fun at(text: String) = LocalDateTime.parse(text)

    @Test
    fun contactsTimesAndAddressesComeWithTheirLine() {
        val result = LocalAnalyzer.analyze(
            "Mail admin@example.org or call +91 98765 43210 at 5:30 pm\n12, Park Street, Kolkata 700016\nOrder 1234567890123",
            null,
        )
        assertEquals(
            listOf(
                FactType.EMAIL to "admin@example.org",
                FactType.PHONE to "+91 98765 43210",
                FactType.ADDRESS to "12, Park Street, Kolkata 700016",
            ),
            result.contacts.map { it.type to it.text },
        )
        assertEquals(listOf(LocalTime.of(17, 30)), result.times.map { it.time })
    }

    @Test
    fun numbersThatAreNotPhonesStayOut() {
        val found = LocalAnalyzer.analyze("Total 1,00,000.00 on 2027-01-05, ref 1234567890, PIN 700016", null).contacts
        assertTrue(found.toString(), found.isEmpty())
    }

    @Test
    fun lastDateWordingIsSuggested() {
        assertEquals(1, LocalAnalyzer.analyze("Last date for the form is 5 January 2027", null).actions.size)
        assertEquals(1, LocalAnalyzer.analyze("Passport expires on 2027-03-01", null).actions.size)
    }

    @Test
    fun weekdayYearlyAndIntervalSchedules() {
        // 1 January 2027 is a Friday.
        val friday = at("2027-01-01T09:00")
        fun weekdays(start: LocalDateTime) = (0..2).map { Schedule.occurrence(start, Recurrence.WEEKDAYS, it).toLocalDate().toString() }
        assertEquals(listOf("2027-01-01", "2027-01-04", "2027-01-05"), weekdays(friday))
        assertEquals(listOf("2027-01-04", "2027-01-05", "2027-01-06"), weekdays(at("2027-01-02T09:00")))
        assertEquals(at("2027-01-15T09:00"), Schedule.occurrence(friday, Recurrence.WEEKLY, 1, 2))
        assertEquals(at("2029-02-28T09:00"), Schedule.occurrence(at("2028-02-29T09:00"), Recurrence.YEARLY, 1))
    }

    @Test
    fun newSearchFilters() {
        val query = SearchQuery.parse("tag:#Home is:favorite is:archived sort:title savedafter:2027-01-01")
        assertEquals(listOf("home"), query.tags)
        assertTrue(query.favorite && query.archived && query.sort == SearchQuery.Sort.TITLE && query.terms.isEmpty())
        assertTrue(!query.isEmpty)
        assertTrue(SearchQuery.parse("  ").isEmpty)
        assertTrue(SearchQuery.parse("sort:newest").isEmpty.not() || SearchQuery.parse("sort:newest").sort == SearchQuery.Sort.NEWEST)
    }

    @Test
    fun snippetsHighlightWordStartsOnly() {
        val text = "x".repeat(100) + " the carpet and a pet shop in বাজার"
        val snippet = Snippet.of(listOf("", text), listOf("pet", "বাজ"))!!
        assertEquals(listOf("pet", "বাজ"), snippet.highlights.map { snippet.text.substring(it.first, it.last + 1) })
        assertTrue(snippet.text.startsWith("…"))
        assertEquals(null, Snippet.of(listOf("carpet"), listOf("pet")))
    }

    @Test
    fun tagsAreNormalisedOnce() {
        assertEquals(" home tax-2027 ", Tags.store(listOf("#Home", "home", " tax 2027 ", "")))
        assertEquals(listOf("home", "tax-2027"), Tags.list(Tags.store(listOf("Home", "tax 2027"))))
        assertEquals("", Tags.store(emptyList()))
    }

    @Test
    fun theBriefingIsAlwaysInTheFuture() {
        assertEquals(at("2027-01-01T08:00"), Briefing.next(at("2027-01-01T07:59"), 480))
        assertEquals(at("2027-01-02T08:00"), Briefing.next(at("2027-01-01T08:00"), 480))
        assertEquals("", BriefingCounts(0, 0, 0, 0).line())
        assertEquals("2 overdue · 1 to review", BriefingCounts(2, 0, 0, 1).line())
    }

    @Test
    fun officeXmlBecomesLines() {
        val xml = "<w:body><w:p><w:r><w:t>Fee &amp; form</w:t></w:r></w:p><w:p><w:r><w:t>Due</w:t></w:r></w:p></w:body>"
        assertEquals("Fee & form\nDue", ContentExtractor.plainText(xml))
    }
}
