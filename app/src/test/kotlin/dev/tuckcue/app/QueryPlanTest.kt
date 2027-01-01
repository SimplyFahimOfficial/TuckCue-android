package dev.tuckcue.app

import dev.tuckcue.app.assistant.Chip
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.assistant.Progress
import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.Lexicon
import dev.tuckcue.app.search.Morphology
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.QueryPlan
import dev.tuckcue.app.search.Ranker
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.EntryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class QueryPlanTest {
    private fun groups(text: String) = QueryPlan.of(SearchQuery.parse(text).terms)

    private fun words(terms: List<String>) = terms.map { it.removeSuffix(Multilingual.EXACT.toString()) }

    @Test
    fun wordEndingsMeetInTheMiddle() {
        assertTrue("service" in Morphology.forms("servicing"))
        assertTrue("servicing" in Morphology.forms("service"))
        assertTrue("renew" in Morphology.forms("renewal"))
        assertTrue("month" in Morphology.forms("monthly"))
        assertTrue("shop" in Morphology.forms("shopping"))
        assertTrue(Morphology.forms("gas").isEmpty())
    }

    @Test
    fun phrasesAreOneThingAndEmptyWordsAreDropped() {
        val plan = groups("how do I top up my mobile")
        assertEquals(listOf("top up", "mobile"), plan.map { it.typed })
        assertTrue("recharge" in words(plan[0].direct))
        assertTrue("phone" in words(plan[1].direct))
        // A query of nothing but such words still searches for them.
        assertEquals(listOf("the", "one"), groups("the one").map { it.typed })
    }

    @Test
    fun narrowerWordsAreFoundFromBroaderOnesOnly() {
        val pet = groups("pet").single()
        assertTrue("dog" in words(pet.related))
        assertTrue("pet" !in words(groups("dog").single().all))
        // Not the Hindi word for stomach, which sounds the same.
        assertTrue(pet.direct.none { it.startsWith(Multilingual.MARK) })
    }

    @Test
    fun translationsAndAbbreviationsAreDirect() {
        assertTrue("अचार" in words(groups("pickle").single().direct))
        assertTrue("blood pressure" in words(groups("BP").single().direct))
        assertTrue("bp" in words(groups("blood pressure").single().direct))
        assertTrue("पासपोर्ट" in words(groups("passports").single().direct))
    }

    @Test
    fun aKnownWordInASentenceIsNotAPrefix() {
        assertTrue("car" + Multilingual.EXACT in groups("leave car").last().direct)
        // One word may still be half typed.
        assertTrue("car" in groups("car").single().direct)
    }

    @Test
    fun describingWordsAreNotRequired() {
        assertEquals(listOf("painting"), QueryPlan.required(groups("painting supplies")).map { it.typed })
        // Unless every word is one.
        assertEquals(listOf("ideas", "tips"), QueryPlan.required(groups("ideas tips")).map { it.typed })
    }

    @Test
    fun aWordFoundNowhereIsNotIgnored() {
        val recipes = (1L..20L).toSet()
        assertEquals(emptyList<Long>(), Ranker.closest(listOf(emptySet(), recipes), 100))
        // A rare word matched outweighs a common one missed.
        assertEquals(listOf(50L), Ranker.closest(listOf(setOf(50L), recipes), 100))
        assertTrue(Ranker.closest(listOf(setOf(1L), setOf(2L)), 100).isEmpty())
    }

    @Test
    fun titleHitsCountGroups() {
        val plan = groups("aloo recipe")
        assertEquals(2, Ranker.titleHits("आलू recipe", plan))
        assertEquals(0, Ranker.titleHits("Lamp", plan))
    }

    @Test
    fun lexiconRowsAreFoldedAndSymmetric() {
        assertTrue("washer" in Lexicon.sameAs("washing machine"))
        assertTrue("washing machine" in Lexicon.sameAs("washer"))
        assertTrue("top up" == Lexicon.fold("Top-Up"))
    }

    @Test
    fun dottedWordsAreAlsoIndexedWithoutTheDot() {
        val form = LocalAnalyzer.normalize("फ़ॉर्म")
        assertTrue(form.replace("\u093C", "") in Multilingual.indexForms(form).split(' '))
    }

    @Test
    fun runningTimesAndNewTypes() {
        val today = LocalDate.of(2027, 3, 10)
        fun ask(text: String) = Interpreter.interpret(text, today)
        ask("films under two hours").let {
            assertEquals(120, it.maxRuntime)
            assertEquals(EntryType.MOVIE, it.entryType)
            assertTrue(it.terms.toString(), it.terms.isEmpty())
            assertTrue(it.chips().any { chip -> chip.type == Chip.Type.MAX_RUNTIME })
        }
        assertEquals(90, ask("movies shorter than 90 minutes").maxRuntime)
        assertEquals(150, ask("films over 2 and a half hours").minRuntime)
        assertEquals(120, ask("दो घंटे से कम की फिल्म").maxRuntime)
        // Only films and series have a running time.
        assertEquals(null, ask("recipes under two hours").maxRuntime)
        assertEquals(EntryType.BILL, ask("बिल").entryType)
        assertEquals(EntryType.MUSIC, ask("গান").entryType)
        assertEquals(EntryType.GUIDE, ask("गाइड").entryType)
    }

    @Test
    fun ordinaryPhrasings() {
        val today = LocalDate.of(2027, 3, 10)
        fun ask(text: String) = Interpreter.interpret(text, today)
        assertEquals(today.toEpochDay(), ask("what do I have to do today").due?.from)
        assertEquals(Progress.WANT to EntryType.PLACE, ask("places I want to visit").let { it.progress to it.entryType })
        assertEquals(null, ask("personal finance reading").progress)
        assertEquals(Progress.ACTIVE, ask("books I am reading").progress)
        assertTrue("ac" in ask("A/C service").terms.map(String::lowercase))
    }
}
