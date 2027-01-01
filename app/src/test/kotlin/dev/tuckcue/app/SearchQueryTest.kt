package dev.tuckcue.app

import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Kind
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class SearchQueryTest {
    @Test
    fun filtersAreSeparatedFromWords() {
        val query = SearchQuery.parse("fees type:note amount<1,000 after:2027-01-01 before:2027-01-31")
        assertEquals(listOf("fees"), query.terms)
        assertEquals(Kind.NOTE, query.kind)
        assertEquals(100_000L, query.maxAmount)
        assertEquals(LocalDate.of(2027, 1, 1).toEpochDay(), query.fromDay)
        assertEquals(LocalDate.of(2027, 1, 31).toEpochDay(), query.toDay)
        assertEquals("type note · amount ≤ 1000 INR · date from 2027-01-01 · date to 2027-01-31", query.describe())
    }

    @Test
    fun amountCurrencyDefaultsToRupeesAndCanBeNamed() {
        assertEquals("INR", SearchQuery.parse("amount<₹500").currency)
        SearchQuery.parse("amount>20usd").let { assertEquals("USD" to 2_000L, it.currency to it.minAmount) }
    }

    @Test
    fun malformedFiltersBecomeWords() {
        val query = SearchQuery.parse("type:nothing amount<abc date:soon")
        assertEquals(listOf("nothing", "abc", "soon"), query.terms)
        assertEquals(null, query.kind)
    }

    @Test
    fun syntaxCharactersCannotEscapeIntoTheMatchExpression() {
        val terms = SearchQuery.parse("\"NEAR( e-mail OR* youtu.be").terms
        assertEquals(listOf("NEAR", "e", "mail", "OR", "youtu", "be"), terms)
        assertEquals("(\"a\"\"b\"*)", SearchQuery.matchExpression(listOf(listOf("a\"b"))))
    }

    @Test
    fun indicWordsAreNotSplit() {
        assertEquals(listOf("किताब", "বই"), SearchQuery.parse("किताब বই").terms)
    }

    @Test
    fun editDistanceCountsSwapsAsOne() {
        assertEquals(1, SearchQuery.editDistance("recipe", "recpie", 2))
        assertEquals(1, SearchQuery.editDistance("potato", "potatoe", 2))
        assertEquals(3, SearchQuery.editDistance("potato", "banana", 2))
        assertEquals(1, SearchQuery.editDistance("किताब", "कितब", 1))
    }

    @Test
    fun describedAmountsAreTheExactValuesTyped() {
        assertEquals("amount ≤ 19.99 USD", SearchQuery.parse("amount<19.99usd").describe())
        assertEquals("amount ≥ 0.5 INR", SearchQuery.parse("amount>0.5").describe())
        assertEquals("amount ≥ 0.05 INR", SearchQuery.parse("amount>0.05").describe())
        assertEquals("amount ≤ 0 INR", SearchQuery.parse("amount<0").describe())
        assertEquals("amount ≤ 1000 INR", SearchQuery.parse("amount<1000.00").describe())
        assertEquals("amount ≥ 12345678.9 INR", SearchQuery.parse("amount>12,345,678.90").describe())
        val base = SearchQuery.parse("x")
        assertEquals("amount ≤ 92233720368547758.07 INR", base.copy(maxAmount = Long.MAX_VALUE).describe())
        assertEquals("amount ≥ -92233720368547758.08 INR", base.copy(minAmount = Long.MIN_VALUE).describe())
    }

    @Test
    fun entryTypeAndStatusAreFilters() {
        val query = SearchQuery.parse("entry:movie status:want dune")
        assertEquals(EntryType.MOVIE to EntryStatus.WANT, query.entryType to query.status)
        assertEquals(listOf("dune"), query.terms)
        assertEquals(null, SearchQuery.parse("entry:nonsense").entryType)
    }
}
