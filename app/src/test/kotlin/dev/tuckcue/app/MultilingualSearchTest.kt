package dev.tuckcue.app

import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.search.Multilingual
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.search.Snippet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultilingualSearchTest {
    @Test
    fun spellingsOfOneSoundShareAKey() {
        fun same(vararg words: String) =
            assertEquals(words.joinToString(), 1, words.map { Multilingual.key(LocalAnalyzer.normalize(it)) }.toSet().size)
        same("aloo", "alu", "aalu", "आलू", "আলু")
        same("pariksha", "porikkha", "परीक्षा", "পরীক্ষা")
        same("kitab", "kitaab", "किताब")
        same("kharidna", "khareedna", "खरीदना")
        same("fees", "fis", "फीस", "फ़ीस")
        same("bazar", "bajar", "बाज़ार", "বাজার")
        same("samay", "shomoy", "समय", "সময়")
        same("boi", "বই")
        same("rasid", "roshid", "रसीद", "রসিদ")
    }

    @Test
    fun theUnwrittenVowelFollowsSpeech() {
        assertEquals("kitaab", Multilingual.romanise("किताब"))
        assertEquals("khariidnaa", Multilingual.romanise("खरीदना"))
        assertEquals("mitra", Multilingual.romanise("मित्र"))
    }

    @Test
    fun indexFormsAreAddedOnlyForIndicWords() {
        assertEquals("", Multilingual.indexForms("potato recipe 2027"))
        assertEquals(2, Multilingual.indexForms("आलू আলু आलू किताब").split(' ').size)
    }

    @Test
    fun wholeWordTermsAreNotPrefixes() {
        val sql = SearchQuery.matchExpression(listOf(Multilingual.expand("potatoes")))
        assertTrue("\"potatoes\"*" in sql && "\"potato\"*" in sql)
        assertTrue("\"aloo\" OR" in sql || "\"aloo\")" in sql)
        // Typed text cannot forge the markers.
        assertEquals(listOf("a", "b"), SearchQuery.parse("a${Multilingual.MARK}b").terms)
    }

    @Test
    fun aMatchBySoundIsHighlightedInItsOwnScript() {
        val snippet = Snippet.of(listOf("कल परीक्षा है"), Multilingual.expand("pariksha"))!!
        assertEquals("परीक्षा", snippet.highlights.single().let { snippet.text.substring(it.first, it.last + 1) })
    }

    // ---- Evaluation: what keyword and transliteration search finds without a semantic model.

    /** The index entry as Repository builds it, matched by the terms and prefix marks SearchQuery gives FTS5. */
    private fun finds(document: String, query: String): Boolean {
        val normal = LocalAnalyzer.normalize(document)
        val tokens = (normal + " " + Multilingual.indexForms(normal)).lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}\\p{Co}]+"))
        val expression = SearchQuery.matchExpression(SearchQuery.parse(query).terms.map(Multilingual::expand))
        return expression.split(" AND ").all { group ->
            Regex("\"([^\"]*)\"(\\*?)").findAll(group).any { term ->
                val (word, prefix) = term.destructured
                tokens.any { if (prefix.isEmpty()) it == word.lowercase() else it.startsWith(word.lowercase()) }
            }
        }
    }

    private val documents = listOf(
        "Aloo dum recipe: boil the potatoes, fry cumin", // 0
        "आलू पराठा बनाने की विधि", // 1
        "আলু পোস্ত রান্না", // 2
        "Physics exam timetable, Monday 9 am", // 3
        "भौतिकी की परीक्षा सोमवार को", // 4
        "রসায়ন পরীক্ষার সময়সূচী", // 5
        "Buy a new kitab for school", // 6
        "नई किताब खरीदना है", // 7
        "নতুন বই কিনতে হবে", // 8
        "Electricity bill payment due Friday", // 9
        "बिजली का बिल जमा करें", // 10
        "বাজার থেকে চাল ও ডিম", // 11
        "Doctor appointment and medicine list", // 12
        "दवा की पर्ची", // 13
        "A documentary about Van Gogh's brush technique", // 14
        "Trip to Goa: hotel booking and train ticket", // 15
        "Leaking kitchen tap, call the plumber", // 16
        "Marathon training plan, week one", // 17
        "किराया हर महीने की पाँच तारीख को", // 18
        "Grocery: tamatar, pyaz, doodh", // 19
        "नल से पानी टपक रहा है", // 20
        "स्टेशन के पास वाले डॉक्टर", // 21
    )

    private data class Case(val kind: String, val query: String, val expected: Set<Int>)

    private val cases = listOf(
        Case("keyword", "recipe", setOf(0)),
        Case("keyword", "exam timetable", setOf(3)),
        Case("keyword", "plumber", setOf(16)),
        Case("keyword", "train ticket", setOf(15)),
        Case("keyword", "आलू", setOf(0, 1, 2)),
        Case("keyword", "marathon", setOf(17)),
        Case("romanised", "pariksha", setOf(4, 5)),
        Case("romanised", "kharidna", setOf(7)),
        Case("romanised", "kiraya", setOf(18)),
        Case("romanised", "bijli", setOf(10)),
        Case("romanised", "bajar", setOf(11)),
        Case("romanised", "vidhi", setOf(1)),
        Case("romanised", "mahine", setOf(18)),
        Case("native to romanised", "टमाटर", setOf(19)),
        Case("native to romanised", "किताब", setOf(6, 7, 8)),
        Case("cross script", "আলু", setOf(0, 1, 2)),
        Case("cross script", "परीक्षा", setOf(3, 4, 5)),
        Case("translation", "potato", setOf(0, 1, 2)),
        Case("translation", "book", setOf(6, 7, 8)),
        Case("translation", "electricity bill", setOf(9, 10)),
        Case("translation", "medicine", setOf(12, 13)),
        Case("translation", "rent", setOf(18)),
        Case("translation not listed", "water", setOf(20)),
        Case("English loanword", "doctor", setOf(21)),
        Case("English loanword", "station", setOf(21)),
        Case("conceptual", "painting", setOf(14)),
        Case("conceptual", "running", setOf(17)),
        Case("conceptual", "vacation", setOf(15)),
        Case("conceptual", "plumbing repair", setOf(16)),
        Case("conceptual", "groceries to buy", setOf(11, 19)),
    )

    @Test
    fun measuredRecallWithoutASemanticPack() {
        val wanted = mutableMapOf<String, Int>()
        val found = mutableMapOf<String, Int>()
        var returned = 0
        var wrong = 0
        val missed = mutableListOf<String>()
        for (case in cases) {
            val results = documents.indices.filter { finds(documents[it], case.query) }.toSet()
            wanted.merge(case.kind, case.expected.size, Int::plus)
            found.merge(case.kind, (results intersect case.expected).size, Int::plus)
            returned += results.size
            wrong += (results - case.expected).size
            if (!results.containsAll(case.expected)) missed += "${case.query} missed ${case.expected - results}"
            if ((results - case.expected).isNotEmpty()) missed += "${case.query} also found ${results - case.expected}"
        }
        val report = wanted.keys.joinToString { "$it ${found[it]}/${wanted[it]}" } +
            "; total ${found.values.sum()}/${wanted.values.sum()}; unexpected $wrong of $returned results\n" + missed.joinToString("\n")
        println(report)
        // The recorded figures in docs/M9_NOTES.md; a change to the rules should update both.
        for (kind in listOf("keyword", "romanised", "native to romanised", "cross script", "translation")) {
            assertEquals(report, wanted[kind], found[kind])
        }
        for (kind in listOf("translation not listed", "English loanword", "conceptual")) assertEquals(report, 0, found[kind])
    }

    @Test
    fun englishPluralsOfHissingSoundsDropBothLetters() {
        for ((plural, singular) in listOf("dishes" to "dish", "boxes" to "box", "matches" to "match", "glasses" to "glass")) {
            val found = Multilingual.expand(plural)
            assertTrue("$found", singular in found && singular + "e" !in found)
        }
        assertTrue("size" in Multilingual.expand("sizes"))
    }

    @Test
    fun aShortSoundKeyMatchesOnlyTheWholeSound() {
        val key = "${Multilingual.MARK}buk"
        assertTrue(key in Multilingual.expand("book"))
        val match = SearchQuery.matchExpression(listOf(Multilingual.expand("book")))
        assertTrue(match, "\"$key\"" in match && "\"$key\"*" !in match)
        assertTrue(Snippet.matches("तेज़ बुखार है", Multilingual.expand("book")).isEmpty())
    }
}
