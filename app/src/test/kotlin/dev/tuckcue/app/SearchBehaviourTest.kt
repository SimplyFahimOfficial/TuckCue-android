package dev.tuckcue.app

import dev.tuckcue.app.assistant.Chip
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.search.SearchQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Each test is a search that once answered wrongly. */
class SearchBehaviourTest {
    /** A Wednesday. */
    private val today = LocalDate.of(2027, 3, 10)
    private fun ask(text: String) = Interpreter.interpret(text, today)
    private fun day(month: Int, day: Int) = LocalDate.of(2027, month, day).toEpochDay()

    private fun notExact(index: FakeIndex, query: String, title: String) {
        val result = index.library(query)
        assertTrue("$query: ${result.items.map { it.title }}", result.items.none { it.title == title } || result.query.match != SearchQuery.Match.ALL)
    }

    @Test
    fun filtersAreNeverDroppedToFindSomething() {
        val eggs = FakeIndex.of("Egg curry recipe|recipes without egg are dull")
        val recipes = eggs.library("recipes without egg")
        assertEquals(emptyList<String>(), recipes.items.map { it.title })
        assertTrue(recipes.chips.any { it.type == Chip.Type.WITHOUT })
        // No bill under 500 is recorded, so the 900 one is not offered.
        val bills = FakeIndex.of("Water bill 900|bills under 500 are rare", blocked = listOf("FROM facts"))
        assertEquals(emptyList<String>(), bills.titles("bills under 500"))
    }

    @Test
    fun aTitleMayStillReadLikeADate() {
        val index = FakeIndex.of("The Day After Tomorrow", blocked = listOf("dueDay"))
        assertEquals(listOf("The Day After Tomorrow"), index.titles("the day after tomorrow"))
    }

    @Test
    fun typeWordsDoNotHideTitlesThatSayEveryWord() {
        // A file that matches the filtered reading must not hide the task whose title says both words.
        assertTrue("ITR: file by 31 July" in FakeIndex.of("PDF|Last itr", "TASK|ITR: file by 31 July").titles("file itr"))
        assertEquals(listOf("Link Aadhaar with PAN"), FakeIndex.of("TASK|Link Aadhaar with PAN").titles("link aadhaar pan"))
    }

    @Test
    fun exclusionsCoverTranslationsAndPlurals() {
        val index = FakeIndex.of(
            "Dal tadka recipe|लहसुन का तड़का", "Poha recipe|add moongphali", "Anda bhurji recipe|दो अंडे", "Plain rice recipe|boil",
            "Begun recipe|রসুন দিয়ে",
        )
        assertEquals(listOf("Poha recipe", "Anda bhurji recipe", "Plain rice recipe"), index.titles("recipes without garlic"))
        assertTrue("Poha recipe" !in index.titles("recipes without peanut"))
        assertTrue("Anda bhurji recipe" !in index.titles("recipes without egg"))
    }

    @Test
    fun otherWaysOfLeavingOut() {
        for (question in listOf("recipes no egg", "recipes not egg", "recipes except egg", "bina egg recipes")) {
            assertEquals(question, listOf("egg"), ask(question).without)
            assertEquals(question, emptyList<String>(), ask(question).terms)
        }
        assertEquals(listOf("horror"), ask("something not horror").without)
        assertEquals(listOf("horror"), ask("films that are not horror").without)
        for (question in listOf("washing machine not working", "room no 12", "no objection certificate", "flat rent not paid", "no objection pdf")) {
            assertEquals(question, emptyList<String>(), ask(question).without)
        }
        assertEquals(emptyList<String>(), FakeIndex.of("A horror story").titles("not horror"))
    }

    @Test
    fun describingWordsAreRequiredBeforeTheyAreDropped() {
        for ((query, other) in listOf("work visa" to "Japan tourist visa", "gift card" to "Gift ideas")) {
            notExact(FakeIndex.of(other), query, other)
        }
        assertEquals(listOf("Work visa checklist"), FakeIndex.of("Japan tourist visa", "Work visa checklist").titles("work visa"))
    }

    @Test
    fun quotedTextIsLiteral() {
        val index = FakeIndex.of("Visa for a tourist", "Tourist visa", "Tourist permit visa")
        assertEquals(listOf("Tourist visa"), index.titles("\"tourist visa\""))
        assertEquals(listOf("tourist visa"), ask("find \"tourist visa\"").terms)
        // One quoted word takes no synonym either.
        assertEquals(listOf("Holiday"), FakeIndex.of("Vacation", "Holiday").titles("\"holiday\""))
        assertEquals(setOf("holiday"), ask("find \"holiday\"").quoted)
    }

    @Test
    fun differentThingsThatShareAWordAreNotExact() {
        for ((query, other) in listOf(
            "curd" to "DOI of the paper", "dahi" to "DOI of the paper", "fish" to "Mach 3 razor", "AC service" to "A/c service charge",
            "lentil" to "Dal Lake boat", "mango" to "Aam Aadmi Party", "billi" to "CAT exam", "uncle" to "Call mama", "computer" to "6 pc dinner set",
            "power bank" to "Electricity bank payment", "pet" to "CAT card",
        )) {
            notExact(FakeIndex.of(other), query, other)
        }
    }

    @Test
    fun aTypedSlashStillMeansTheAppliance() {
        assertEquals(listOf("AC servicing"), FakeIndex.of("AC servicing").titles("A/C service"))
    }

    @Test
    fun cookingVerbsNarrowNothing() {
        val titles = FakeIndex.of("Sweet cake to cook", "Sweet banana bread").titles("something sweet to cook")
        assertEquals(2, titles.size)
    }

    @Test
    fun endingsDoNotMakeOtherWords() {
        assertEquals(emptyList<String>(), FakeIndex.of("Wed class at six").titles("wedding"))
        assertEquals(emptyList<String>(), FakeIndex.of("Even numbers").titles("evening"))
    }

    @Test
    fun willAndMayAreSearchedFor() {
        notExact(FakeIndex.of("Tax document"), "will document", "Tax document")
        assertTrue("will" in FakeIndex.of("x").library("fathers will notes").query.terms)
    }

    @Test
    fun typedWordsInATitleOutrankSynonyms() {
        assertEquals(listOf("Holiday list", "Vacation list"), FakeIndex.of("Vacation list|holiday", "Holiday list").titles("holiday"))
    }

    @Test
    fun aKnownPhraseDoesNotReplaceItsWords() {
        val titles = FakeIndex.of("Mobile data offer", "Jio: data, 239 plan").titles("data plan")
        assertEquals(setOf("Mobile data offer", "Jio: data, 239 plan"), titles.toSet())
    }

    @Test
    fun moreDatesAndAmounts() {
        ask("notes saved since monday").let { assertEquals(day(3, 8) to day(3, 10), it.saved?.from to it.saved?.to) }
        ask("since monday").let { assertEquals(day(3, 8) to day(3, 10), it.saved?.from to it.saved?.to) }
        ask("notes saved before friday").let { assertNull(it.saved?.from) }
        ask("bills due before friday").let { assertEquals(day(3, 10) to day(3, 12), it.due?.from to it.due?.to) }
        ask("bills between 500 and 1000").let { assertEquals(50_000L to 100_000L, it.minAmount to it.maxAmount) }
        ask("bills not due this week").let { assertTrue(it.due.toString(), it.due?.outside == true && it.terms.isEmpty()) }
        ask("notes not from last week").let {
            assertEquals(emptyList<String>(), it.terms)
            assertTrue(it.saved.toString(), it.chips().any { chip -> chip.type == Chip.Type.SAVED && "not" in chip.label })
        }
    }

    @Test
    fun aNewTopicIsNotAFollowUp() {
        val films = ask("show films about space")
        for (question in listOf("where are these passport photos", "recipes with only two eggs")) {
            assertTrue(question, !Interpreter.interpret(question, today, films).followUp)
        }
        for (question in listOf("only the tax one", "show me only the ones with paneer", "which of them have I not watched", "only unwatched")) {
            assertTrue(question, Interpreter.interpret(question, today, films).followUp)
        }
    }

    @Test
    fun longAndUnknownQueriesStayBounded() {
        val index = FakeIndex.of("Password list")
        val long = index.library((1..60).joinToString(" ") { "word$it" })
        assertTrue(long.query.matched.size.toString(), long.query.matched.none { it.startsWith("word30") })
        index.library("qqqa wwwb eeec rrrd tttf")
        assertEquals(0, index.vocabularyReads)
    }

    @Test
    fun aCorrectedSpellingIsNotExact() {
        val result = FakeIndex.of("Password list").library("passport")
        assertEquals(listOf("Password list"), result.items.map { it.title })
        assertNotEquals(SearchQuery.Match.ALL, result.query.match)
    }

    @Test
    fun theNotesFilterIncludesSharedText() {
        val index = FakeIndex.of("TEXT|Shared words", "NOTE|Typed words", "PDF|Scanned words")
        assertEquals(listOf("Shared words", "Typed words"), index.titles("type:note words"))
    }

    @Test
    fun resultsAreLoadedOnce() {
        val index = FakeIndex.of("pet food", "dog licence")
        index.library("pet")
        assertEquals(1, index.loads)
    }
}
