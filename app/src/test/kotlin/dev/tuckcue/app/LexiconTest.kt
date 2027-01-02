package dev.tuckcue.app

import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.Lexicon
import dev.tuckcue.app.search.Morphology
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.QueryPlan
import dev.tuckcue.app.search.Ranker
import dev.tuckcue.app.search.SearchQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LexiconTest {
    private val notes = listOf(
        "Settle the broadband dues before Friday", // 0
        "Stationery list for the office", // 1
        "Spare notebook and two gel pens", // 2
        "गीज़र की मरम्मत करवानी है", // 3
        "ছাতা কিনতে হবে", // 4
        "Labrador vaccination at the vet", // 5
        "Seepage under the wash basin", // 6
        "Paracetamol and cough syrup", // 7
        "Royal Enfield oil change", // 8
        "ফুলকপি দিয়ে তরকারি", // 9
        "दस्तावेज़ अलमारी में रखे हैं", // 10
        "Gulab jamun from the sweet shop", // 11
        "Admit card and hall ticket printout", // 12
        "Blood test report from the lab", // 13
        "Passport renewal form", // 14
        "Billing cycle changes next month", // 15
        "বই কিনতে হবে", // 16
        "किताब खरीदनी है", // 17
    )

    private val index = notes.map { note ->
        val normal = LocalAnalyzer.normalize(note)
        (normal + " " + Multilingual.indexForms(normal)).lowercase()
            .split(Regex("[^\\p{L}\\p{M}\\p{N}\\p{Co}]+")).filter { it.isNotEmpty() }
    }

    /** What FTS5 does with one term of the match expression: a whole word, a prefix or a phrase. */
    private fun says(tokens: List<String>, term: String): Boolean {
        val words = term.removeSuffix(Multilingual.EXACT.toString()).lowercase().split(' ')
        val whole = term.endsWith(Multilingual.EXACT) || (words[0].startsWith(Multilingual.MARK) && words[0].length <= 4)
        return tokens.windowed(words.size).any { window ->
            window.dropLast(1) == words.dropLast(1) && if (whole) window.last() == words.last() else window.last().startsWith(words.last())
        }
    }

    private fun matching(groups: List<List<String>>) =
        index.indices.filter { i -> groups.all { group -> group.any { says(index[i], it) } } }

    /** The tiers of Search.run without spelling correction: every word, then narrower words, then closest. */
    private fun search(query: String): List<Int> {
        val groups = QueryPlan.of(SearchQuery.parse(query).terms).flatMap { group ->
            if (' ' in group.typed && matching(listOf(group.all)).isEmpty()) group.typed.split(' ').map(QueryPlan::word) else listOf(group)
        }
        val required = QueryPlan.required(groups)
        val found = (matching(required.map { it.direct }) + matching(required.map { it.all })).distinct()
        if (found.isNotEmpty() || required.size < 2) return found
        return Ranker.closest(required.map { matching(listOf(it.all)).map(Int::toLong).toSet() }, notes.size).map { it.toInt() }
    }

    @Test
    fun otherWaysOfSayingItAreFound() {
        for ((query, note) in listOf(
            "pay internet charges" to 0, // paraphrase verb and a narrower bill
            "fix water heater" to 3,
            "geyser repair" to 3,
            "buy umbrella" to 4,
            "chhata kharidna" to 4, // romanised
            "छाता" to 4,
            "veterinarian" to 5,
            "leaking" to 6,
            "khansi" to 7,
            "bike servicing" to 8,
            "cauliflower" to 9,
            "phoolkopi" to 9,
            "documents" to 10,
            "purchase" to 16,
            "buy" to 17,
        )) {
            assertTrue("$query: ${search(query)}", note in search(query))
        }
    }

    @Test
    fun broaderWordsFindNarrowerOnesBelowTheWordItself() {
        assertEquals(listOf(1, 2), search("stationery"))
        assertTrue(search("pet").contains(5))
        assertTrue(search("medicine").contains(7))
        // Never the other way round.
        assertEquals(listOf(2), search("notebook"))
        assertTrue(search("labrador").none { it == 1 })
    }

    @Test
    fun looseLinksFindNothing() {
        for (query in listOf(
            "guitar lessons", "sushi recipe", "wedding invitation", "laptop charger", "visa appointment",
            "flower", // not the cauliflower
            "diarrhoea", // not दस्तावेज़, "documents", which starts like दस्त
            "rose", // not gulab jamun
            "exam blood", // an exam is not a blood test
            "bicycle", // not a billing cycle
            "cow", "singer", "discount",
        )) {
            assertEquals(query, emptyList<Int>(), search(query))
        }
    }

    @Test
    fun aBengaliInfinitiveTypedByItselfStaysLiteral() {
        assertEquals(listOf(4, 16), search("কিনতে")) // not the Hindi "to buy" in note 17
    }

    @Test
    fun noWordExpandsPastTheCaps() {
        for (word in Lexicon.words) {
            val same = Lexicon.sameAs(word)
            assertTrue("$word: ${same.size}", same.size <= QueryPlan.MAX_SAME)
            val narrower = (listOf(word) + same).flatMap(Lexicon::narrowerThan).distinct()
            assertTrue("$word: ${narrower.size}", narrower.size <= QueryPlan.MAX_NARROWER)
            assertTrue("'$word'", word.isNotBlank() && '|' !in word && ',' !in word && '>' !in word)
        }
    }

    @Test
    fun aPluralEntryDoesNotHideTheSingularOne() {
        val hidden = Lexicon.words.filter { w -> w.all { it in 'a'..'z' } && w.endsWith("s") }.mapNotNull { word ->
            // The first known base wins in a query, so it must carry everything the singular does.
            val singular = Morphology.bases(word).drop(1).firstOrNull(Lexicon::knows) ?: return@mapNotNull null
            if (singular + "s" != word && singular + "es" != word) return@mapNotNull null
            val missing = (Lexicon.sameAs(singular) + singular) - (Lexicon.sameAs(word) + word).toSet() +
                (Lexicon.narrowerThan(singular) - Lexicon.narrowerThan(word).toSet())
            if (missing.isEmpty()) null else "$word hides $singular: $missing"
        }
        assertEquals(emptyList<String>(), hidden)
    }

    @Test
    fun aTwoLetterAbbreviationFindsTheLongNameButNotTheReverse() {
        fun searched(query: String) = QueryPlan.of(SearchQuery.parse(query).terms).flatMap { it.all }
            .map { it.removeSuffix(Multilingual.EXACT.toString()).lowercase() }
        // "dl" is also a unit, as in "g/dL" on a blood report.
        assertTrue("dl" !in searched("my driving licence"))
        assertTrue("driving licence" in searched("dl"))
    }

    @Test
    fun planningStaysQuick() {
        val queries = listOf(
            "pay electricity bill", "how do I fix a leaking tap", "बिजली का बिल कब भरना है", "sweet dishes to cook",
            "documents for passport renewal", "ডাক্তারের ওষুধ কিনতে হবে", "festival shopping list", "exercise for back pain",
        ).map { SearchQuery.parse(it).terms }
        val start = System.nanoTime()
        Lexicon.knows("warm up")
        val load = (System.nanoTime() - start) / 1e6
        repeat(500) { queries.forEach(QueryPlan::of) }
        val times = List(2000) { i ->
            val from = System.nanoTime()
            QueryPlan.of(queries[i % queries.size])
            (System.nanoTime() - from) / 1e6
        }.sorted()
        val terms = Lexicon.words.filter { ' ' !in it }.maxOf { QueryPlan.word(it).all.size }
        println(
            "lexicon: ${Lexicon.words.size} entries, load ${"%.1f".format(load)} ms; planning p50 ${"%.3f".format(times[1000])} ms, " +
                "p95 ${"%.3f".format(times[1900])} ms; most terms for one word $terms",
        )
        // Loose enough for a busy machine.
        assertTrue("p50 ${times[1000]}", times[1000] < 5.0)
    }
}
