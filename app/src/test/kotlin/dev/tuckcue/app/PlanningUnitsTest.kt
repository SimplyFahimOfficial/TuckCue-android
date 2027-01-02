package dev.tuckcue.app

import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.EntryTypes
import dev.tuckcue.app.planning.Ingredient
import dev.tuckcue.app.planning.Ingredients
import dev.tuckcue.app.planning.Leitner
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.planning.RecipeLines
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.PlanEntry
import dev.tuckcue.app.storage.StudyCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanningUnitsTest {
    private fun combined(vararg lines: String) = Ingredients.combine(listOf(RecipeLines(lines.toList())))

    @Test
    fun convertsOnlyMeasuresThatNameTheirSize() {
        assertEquals(listOf("1 1/2 lb beef"), combined("1 lb beef", "8 oz beef"))
        assertEquals(listOf("1.45 kg beef"), combined("1 kg beef", "1 lb beef"))
        assertEquals(listOf("1 1/2 lb beef"), combined("1 lb beef", "1/2 lb beef"))
        assertEquals(listOf("337 ml milk"), combined("1 US cup milk", "100 ml milk"))
        assertEquals(listOf("534 ml milk"), combined("1 imperial cup milk", "1 metric cup milk"))
        assertEquals(listOf("20 ml oil"), combined("1 UK tbsp oil", "1 metric tsp oil"))
        assertEquals(listOf("2 US cups rice"), combined("1 US cup rice", "1 US cup rice"))
        // A bare cup differs between countries, and so does a "UK cup".
        assertEquals(listOf("1 cup milk", "100 ml milk"), combined("1 cup milk", "100 ml milk"))
        assertEquals(
            listOf("1 UK cup milk (UK cup size varies, not converted)", "100 ml milk"),
            combined("1 UK cup milk", "100 ml milk"),
        )
        assertEquals(listOf("8 fl oz milk (fl oz size varies, not converted)"), combined("8 fl oz milk"))
    }

    @Test
    fun indianAndVagueMeasuresAreAddedOnlyToThemselvesAndLabelled() {
        assertEquals(
            listOf("3 katori rice (katori size varies, not converted)", "100 g rice"),
            combined("1 katori rice", "2 katoris rice", "100 g rice"),
        )
        assertEquals(listOf("2 glasses water (glass size varies, not converted)"), combined("2 glass water"))
        assertEquals(listOf("1 chammach ghee (chammach size varies, not converted)"), combined("1 chammach ghee"))
        assertEquals(listOf("2 seer flour (seer size varies, not converted)"), combined("2 seer flour"))
        assertEquals(listOf("1 pav paneer (pav size varies, not converted)"), combined("एक pao paneer"))
        assertEquals(listOf("a pinch of salt (not converted)"), combined("a pinch of salt"))
        assertEquals(listOf("चुटकी भर नमक (not converted)"), combined("चुटकी भर नमक"))
        // Bread, not a weight.
        assertEquals(Ingredient(2.0, "", "पाव"), Ingredients.parse("2 पाव"))
        // "pav kilo" is a quarter kilo.
        assertEquals(Ingredient(0.25, "kg", "paneer"), Ingredients.parse("pav kilo paneer"))
        assertEquals(Ingredient(0.25, "kg", "पनीर"), Ingredients.parse("पाव किलो पनीर"))
    }

    @Test
    fun readsHindiAndBengaliWordsAndNumerals() {
        assertEquals(Ingredient(2.0, "cup", "आटा"), Ingredients.parse("२ कप आटा"))
        assertEquals(Ingredient(200.0, "g", "पनीर"), Ingredients.parse("२००ग्राम पनीर"))
        assertEquals(Ingredient(1.5, "cup", "चीनी"), Ingredients.parse("डेढ़ कप चीनी"))
        assertEquals(Ingredient(2.5, "tbsp", "घी"), Ingredients.parse("ढाई बड़ा चम्मच घी"))
        assertEquals(Ingredient(250.0, "g", "पनीर"), Ingredients.parse("ढाई सौ ग्राम पनीर"))
        assertEquals(Ingredient(3.5, "cup", "दूध"), Ingredients.parse("साढ़े तीन कप दूध"))
        assertEquals(Ingredient(1.75, "kg", "आलू"), Ingredients.parse("पौने दो किलो आलू"))
        assertEquals(Ingredient(1.0, "pinch", "नमक"), Ingredients.parse("एक चुटकी नमक"))
        assertEquals(Ingredient(1.0, "katori", "दाल"), Ingredients.parse("१ कटोरी दाल"))
        assertEquals(Ingredient(2.0, "cup", "চাল"), Ingredients.parse("২ কাপ চাল"))
        assertEquals(Ingredient(2.5, "cup", "দুধ"), Ingredients.parse("আড়াই কাপ দুধ"))
        assertEquals(Ingredient(250.0, "g", "ছানা"), Ingredients.parse("আড়াইশো গ্রাম ছানা"))
        assertEquals(Ingredient(1.5, "tsp", "চিনি"), Ingredients.parse("দেড় চা চামচ চিনি"))
        assertEquals(Ingredient(0.5, "kg", "আলু"), Ingredients.parse("আধা কেজি আলু"))
        assertEquals(Ingredient(1.0, "chammach", "তেল"), Ingredients.parse("এক চামচ তেল"))
        // A precomposed letter reads the same as its two-character spelling.
        assertEquals(Ingredient(1.5, "cup", "চিনি"), Ingredients.parse("দে\u09DC কাপ চিনি"))
        // The amount cannot be read: kept exactly, numerals included.
        assertEquals(Ingredient(null, "", "२ x ४०० ग्राम"), Ingredients.parse("२ x ४०० ग्राम"))
    }

    @Test
    fun aSpokenRangeThatCannotBeScaledIsMarked() {
        for (line in listOf("दो से तीन कप दूध", "সাত থেকে আট কাপ দুধ")) {
            assertEquals(listOf("$line (not scaled)"), Ingredients.combine(listOf(RecipeLines(listOf(line), 2.0))))
        }
        // A word that only begins like a number is not an amount.
        assertEquals(listOf("सौंफ", "আটা"), Ingredients.combine(listOf(RecipeLines(listOf("सौंफ", "আটা"), 2.0))))
    }

    @Test
    fun anOwnersCategoryGoesByItsName() {
        assertEquals("Plants", EntryTypes.label(EntryType.CUSTOM, mapOf("category" to "Plants")))
        assertEquals("Your category", EntryTypes.label(EntryType.CUSTOM, mapOf("category" to " ")))
        // A stray detail of that name renames nothing else.
        assertEquals("Book", EntryTypes.label(EntryType.BOOK, mapOf("category" to "Plants")))
        assertEquals("category", EntryTypes.fields(EntryType.CUSTOM).first().key)
    }

    @Test
    fun addsRangesWithoutCollapsingThem() {
        assertEquals(listOf("2-3 onions"), combined("1-2 onions", "1 onion"))
        assertEquals(listOf("3-5 cups पानी"), combined("2 से ३ कप पानी", "1-2 कप पानी"))
        assertEquals(listOf("1 1/2-2 tsp salt"), combined("½ - 1 tsp salt", "1 tsp salt"))
        assertNull(Ingredients.range("3-2 eggs"))
        assertNull(Ingredients.range("1/2-inch piece of ginger"))
        assertEquals(listOf("2-3 onions (not scaled)"), Ingredients.combine(listOf(RecipeLines(listOf("2-3 onions"), 2.0))))
    }

    @Test
    fun thePantryIsSubtractedOnlyWhereNamesAndMeasuresMatch() {
        val need = listOf(RecipeLines(listOf("2 kg rice", "3 eggs", "salt", "1 cup milk", "200 g sugar", "2-4 tomatoes", "1 l oil")))
        val shopping = Ingredients.shop(need, listOf("500 g rice", "6 eggs", "salt", "200 ml milk", "sugar", "3 tomatoes"))
        assertEquals(
            listOf(
                "1.5 kg rice (0.5 kg already in the pantry)",
                "1 cup milk (also in the pantry, check how much)",
                "200 g sugar (also in the pantry, check how much)",
                "up to 1 tomatoes (3 already in the pantry)",
                "1 l oil",
            ),
            shopping.lines,
        )
        assertEquals(listOf("eggs", "salt"), shopping.covered)
    }

    @Test
    fun wikidataKeepsOnlyFilmsForAFilmAndSeriesForASeries() = runBlocking {
        val asked = mutableListOf<String>()
        fun reply(json: String) = Fetch.Ok("u", json.toByteArray(), null, false)
        val fetcher = Fetcher { url, _, _, _ ->
            asked += url
            when {
                "wbsearchentities" in url -> reply(
                    """{"search":[{"id":"Q1","label":"Dune","description":"1965 novel by F. Herbert"},
                        {"id":"Q2","label":"Dune","description":"2021 film directed by Denis Villeneuve"},
                        {"id":"Q3","label":"Dune","description":"American television series"},
                        {"id":"bad","label":"Dune"}]}""",
                )
                else -> {
                    val kind = mapOf("Q1" to "Q7725634", "Q2" to "Q11424", "Q3" to "Q5398426").getValue(url.substringAfterLast('='))
                    reply("""{"claims":{"P31":[{"mainsnak":{"datavalue":{"value":{"id":"$kind"}}}}]}}""")
                }
            }
        }
        val film = (Catalogs.search(fetcher, Catalog.WIKIDATA, "Dune", EntryType.MOVIE) { true } as Lookup.Found).candidates.single()
        assertEquals("Denis Villeneuve", film.creator)
        assertEquals("2021", film.year)
        // The search, what each of three matches is, and the running time of the film kept.
        assertEquals(5, asked.size)
        assertTrue(asked.last(), asked.last().endsWith("property=P2047&entity=Q2"))
        // The same host, and nothing the client would refuse without the owner asking for that link.
        asked.forEach {
            assertTrue(it.startsWith("https://www.wikidata.org/w/api.php?"))
            val url = UrlRules.parse(it)!!
            assertNull(UrlRules.unsafe(url))
            assertTrue(it, !UrlRules.sensitive(url))
        }
        val series = (Catalogs.search(fetcher, Catalog.WIKIDATA, "Dune", EntryType.SERIES) { true } as Lookup.Found).candidates
        assertEquals(listOf("https://www.wikidata.org/wiki/Q3"), series.map { it.url })

        // A match that cannot be checked is not shown as if it had been.
        val broken = Fetcher { url, _, _, _ ->
            if ("wbsearchentities" in url) reply("""{"search":[{"id":"Q2","label":"Dune"}]}""") else Fetch.Status(500, url)
        }
        assertTrue(Catalogs.search(broken, Catalog.WIKIDATA, "Dune") { true } is Lookup.Failed)
    }

    @Test
    fun saysWhenACardReturns() {
        val card = StudyCard(itemId = 1, front = "f", back = "b", dueDay = 10, createdAt = 0)
        assertEquals("today", Leitner.interval(card, false, 10))
        assertEquals("tomorrow", Leitner.interval(card, true, 10))
        assertEquals("in 3 days", Leitner.interval(card.copy(box = 1), true, 10))
    }

    @Test
    fun newDetailsAreChecked() {
        assertNull(EntryTypes.problem("runtime", "110", emptyMap()))
        listOf("0", "1.5", "2h", "-3").forEach { assertTrue(it, EntryTypes.problem("runtime", it, emptyMap()) != null) }
        assertTrue(EntryTypes.problem("paidOn", "today", emptyMap()) != null)
        assertTrue(EntryTypes.fields(EntryType.MOVIE).any { it.key == "runtime" })
        EntryType.entries.forEach { type -> assertEquals(type.name, EntryTypes.fields(type).size, EntryTypes.fields(type).distinctBy { it.key }.size) }
    }

    @Test
    fun plansGoByNameUntilTheOwnerOrdersThem() {
        fun entry(plan: String, position: Int) = PlanEntry(plan = plan, position = position)
        assertEquals(listOf("meals", "Trip"), Organizer.planOrder(listOf(entry("Trip", 0), entry("meals", 3))))
        assertEquals(listOf("Trip", "Meals"), Organizer.planOrder(listOf(entry("Meals", 100_000), entry("Trip", 2))))
    }

    @Test
    fun categoriesDifferingOnlyInCaseShareAShelfAndLoseNothing() {
        val shelves = EntryTypes.shelves(listOf("Plants" to 1, "Bikes" to 2, "plants" to 3)) { it.first }
        assertEquals(listOf("Bikes", "Plants"), shelves.map { it.first })
        assertEquals(listOf(1, 3), shelves.last().second.map { it.second })
    }
}
