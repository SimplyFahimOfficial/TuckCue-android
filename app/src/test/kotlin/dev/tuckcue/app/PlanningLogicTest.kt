package dev.tuckcue.app

import dev.tuckcue.app.network.Accept
import dev.tuckcue.app.network.Fetch
import dev.tuckcue.app.network.Fetcher
import dev.tuckcue.app.network.Gate
import dev.tuckcue.app.network.UrlRules
import dev.tuckcue.app.planning.Candidate
import dev.tuckcue.app.planning.Catalog
import dev.tuckcue.app.planning.Catalogs
import dev.tuckcue.app.planning.EntryTypes
import dev.tuckcue.app.planning.Ingredient
import dev.tuckcue.app.planning.Ingredients
import dev.tuckcue.app.planning.Leitner
import dev.tuckcue.app.planning.Lookup
import dev.tuckcue.app.planning.Places
import dev.tuckcue.app.planning.RecipeLines
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.StudyCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanningLogicTest {
    private fun combined(vararg lines: String) = Ingredients.combine(listOf(RecipeLines(lines.toList())))

    @Test
    fun readsQuantitiesUnitsAndNames() {
        assertEquals(Ingredient(200.0, "g", "flour"), Ingredients.parse("200g flour"))
        assertEquals(Ingredient(1.5, "cup", "milk"), Ingredients.parse("- [ ] 1 1/2 cups of milk"))
        assertEquals(Ingredient(1.5, "tbsp", "sugar"), Ingredients.parse("1½ Tablespoons sugar"))
        assertEquals(Ingredient(0.5, "tsp", "salt"), Ingredients.parse("• ½ tsp. salt,"))
        assertEquals(Ingredient(0.75, "cup", "oil"), Ingredients.parse("3/4 cup oil"))
        assertEquals(Ingredient(1.5, "l", "water"), Ingredients.parse("1,5 litres water"))
        assertEquals(Ingredient(1000.0, "g", "potatoes"), Ingredients.parse("1,000 g potatoes"))
        assertEquals(Ingredient(2.0, "", "eggs"), Ingredients.parse("2. 2 eggs"))
        assertEquals(Ingredient(6.0, "", "cloves"), Ingredients.parse("6 cloves"))
        assertEquals(Ingredient(2.0, "clove", "garlic"), Ingredients.parse("2 cloves garlic"))
        assertEquals(Ingredient(1.0, "cup", "milk"), Ingredients.parse("1 cup (240 ml) milk"))
        assertEquals(Ingredient(1.0, "", "(400 g) tin tomatoes"), Ingredients.parse("1 (400 g) tin tomatoes"))
        assertNull(Ingredients.parse("For the sauce:"))
        assertNull(Ingredients.parse("  "))
    }

    @Test
    fun neverInventsAnAmount() {
        listOf(
            "salt to taste", "a pinch of salt", "2-3 tomatoes", "2 to 3 onions", "2 x 400 g tins", "1 cup plus 2 tbsp flour",
            "1 and 1/2 cups rice", "2% milk", "1/0 cup water", "0 eggs", "200 g", "1/2-inch piece of ginger",
        ).forEach { line ->
            assertEquals(line, Ingredient(null, "", line), Ingredients.parse(line))
        }
    }

    @Test
    fun addsOnlyCompatibleUnits() {
        assertEquals(listOf("1.2 kg flour"), combined("1 kg flour", "200 g flour"))
        assertEquals(listOf("750 ml milk"), combined("500 ml milk", "0.25 l milk"))
        assertEquals(listOf("2 tbsp oil"), combined("1 tbsp oil", "3 tsp oil"))
        assertEquals(listOf("4 tsp oil"), combined("1 tbsp oil", "1 tsp oil"))
        assertEquals(listOf("3 eggs"), combined("2 eggs", "1 egg"))
        assertEquals(listOf("3 tomatoes"), combined("1 tomato", "2 tomatoes"))
        assertEquals(listOf("1 cup sugar", "100 g sugar", "100 ml sugar", "sugar"), combined("1 cup sugar", "100 g sugar", "100 ml sugar", "sugar"))
        assertEquals(listOf("1 can beans", "2 beans"), combined("1 can beans", "2 beans"))
        assertEquals(listOf("salt to taste"), combined("salt to taste", "Salt to taste"))
    }

    @Test
    fun scalesReadableAmountsAndMarksTheRest() {
        val lines = listOf("200 g flour", "1 cup milk", "2-3 tomatoes", "salt")
        assertEquals(
            listOf("300 g flour", "1 1/2 cups milk", "2-3 tomatoes (not scaled)", "salt"),
            Ingredients.combine(listOf(RecipeLines(lines, 1.5))),
        )
        // Two recipes, each with its own factor.
        assertEquals(
            listOf("250 g rice"),
            Ingredients.combine(listOf(RecipeLines(listOf("100 g rice"), 2.0), RecipeLines(listOf("100 g rice"), 0.5))),
        )
        // A second measure is dropped once scaled; a tin's size is not an amount.
        assertEquals(
            listOf("2 cups flour", "2 tins (400 g) tomatoes"),
            Ingredients.combine(listOf(RecipeLines(listOf("1 cup flour (120 g)", "1 tin (400 g) tomatoes"), 2.0))),
        )
        assertEquals("1/3", Ingredients.number(1.0 / 3))
        assertEquals("2 2/3", Ingredients.number(8.0 / 3))
        assertEquals("1.5", Ingredients.number(1.5, decimal = true))
    }

    @Test
    fun findsOnlyALabelledIngredientSection() {
        val text = "My cake\n\n## Ingredients\n- 2 eggs\n- 100 g butter\n\n## Method\n- Beat 3 minutes"
        assertEquals(listOf("- 2 eggs", "- 100 g butter"), Ingredients.section(text))
        assertEquals(listOf("2 eggs"), Ingredients.section("Ingredients:\n2 eggs\nInstructions: mix"))
        assertTrue(Ingredients.section("- 2 eggs\n- call 100 people").isEmpty())
        assertEquals(4, Ingredients.servings("Serves 4-6"))
        assertNull(Ingredients.servings("a few"))
    }

    @Test
    fun leitnerWaitsLongerAfterEachGoodAndStartsOverAfterAgain() {
        var card = StudyCard(itemId = 1, front = "f", back = "b", dueDay = 100, createdAt = 0)
        var day = 100L
        val waits = (1..6).map {
            card = Leitner.review(card, good = true, today = day, now = 1)
            (card.dueDay - day).also { day = card.dueDay }
        }
        assertEquals(listOf(1L, 3L, 7L, 14L, 30L, 30L), waits)
        assertEquals(4, card.box)
        val again = Leitner.review(card, good = false, today = day, now = 7)
        assertEquals(0, again.box)
        assertEquals(day, again.dueDay)
        assertEquals(7L, again.reviewedAt)
        // A box from a damaged or newer backup does not crash.
        assertEquals(day + 30, Leitner.review(card.copy(box = 99), true, day, 1).dueDay)
    }

    @Test
    fun mapLinksNeedSavedCoordinatesOrAnAddress() {
        assertEquals("geo:15.5,73.8?q=15.5,73.8", Places.geoUri(mapOf("latitude" to " 15.5 ", "longitude" to "73.8", "address" to "x")))
        assertEquals("geo:-90,180?q=-90,180", Places.geoUri(mapOf("latitude" to "-90", "longitude" to "180")))
        assertEquals("geo:0,0?q=12%20MG%20Road%2C%20Pune%20%26%20more%3F", Places.geoUri(mapOf("address" to "12 MG Road,\nPune & more?")))
        assertNull(Places.geoUri(emptyMap()))
        assertNull(Places.geoUri(mapOf("latitude" to "15.5")))
        listOf("91", "NaN", "Infinity", "1e1", "12,5", "", "0x10").forEach { assertNull(it, Places.degrees(it, 90)) }
        assertNull(Places.coordinates("10", "181"))
        assertTrue(EntryTypes.problem("latitude", "", mapOf("longitude" to "3")) != null)
        assertNull(EntryTypes.problem("latitude", "", emptyMap()))
        assertTrue(EntryTypes.problem("date", "2027-02-30", emptyMap()) != null)
        assertNull(EntryTypes.problem("price", "19.99", emptyMap()))
    }

    @Test
    fun suggestsATypeOnlyFromWhatIsKnown() {
        assertEquals(EntryType.RECIPE, EntryTypes.suggest(Kind.URL, "https://example.org/a", true, true, ""))
        assertEquals(EntryType.DOCUMENT, EntryTypes.suggest(Kind.PDF, null, false, false, ""))
        assertEquals(EntryType.MOVIE, EntryTypes.suggest(Kind.URL, "https://www.imdb.com/title/tt0000001/", false, true, ""))
        assertNull(EntryTypes.suggest(Kind.NOTE, "not a link %%", false, false, "hello"))
    }

    @Test
    fun catalogRequestsCarryOnlyTheShownWordsAndAreNotRefused() {
        val book = Catalogs.url(Catalog.OPEN_LIBRARY, "  A  synthetic\nbook & more ")
        assertEquals(
            "https://openlibrary.org/search.json?q=A+synthetic+book+%26+more&limit=5&fields=key,title,author_name,first_publish_year",
            book,
        )
        val film = Catalogs.url(Catalog.WIKIDATA, "Synthetic film")
        assertTrue(film.startsWith("https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en"))
        assertTrue(film.endsWith("&search=Synthetic+film"))
        listOf(book, film).forEach {
            val url = UrlRules.parse(it)!!
            assertNull(UrlRules.unsafe(url))
            assertTrue(!UrlRules.sensitive(url))
        }
    }

    @Test
    fun parsesCatalogRepliesAsUntrustedText() {
        val long = "x".repeat(5_000)
        val books = Catalogs.parse(
            Catalog.OPEN_LIBRARY,
            """{"docs":[
                {"key":"/works/OL1W","title":"One\u202e\n two","author_name":["A",5,"B"],"first_publish_year":1999},
                {"key":"javascript:alert(1)","title":"$long","author_name":"not a list","first_publish_year":"1999"},
                {"title":7}, "text", null, {},
                {"title":"3"},{"title":"4"},{"title":"5"},{"title":"6"}
            ]}""".toByteArray(),
        )!!
        assertEquals(5, books.size)
        assertEquals(Candidate("One two", "A, B", "1999", "", "https://openlibrary.org/works/OL1W"), books[0])
        assertEquals(200, books[1].title.length)
        assertEquals("", books[1].url)
        assertEquals("", books[1].year)

        val films = Catalogs.parse(
            Catalog.WIKIDATA,
            """{"search":[{"id":"Q42","label":"Film","description":"synthetic"},{"id":"../x","label":"Other"}]}""".toByteArray(),
        )!!
        assertEquals("https://www.wikidata.org/wiki/Q42", films[0].url)
        assertEquals("", films[1].url)

        listOf("", "not json", "[]", "{}", """{"docs":{}}""", """{"docs":[""", "[".repeat(100_000)).forEach {
            assertNull(it.take(20), Catalogs.parse(Catalog.OPEN_LIBRARY, it.toByteArray()))
        }
        assertNull(Catalogs.parse(Catalog.OPEN_LIBRARY, ByteArray(Accept.JSON.maxBytes + 1)))
    }

    @Test
    fun lookupAsksForJsonWithoutTheManualOverrideAndReportsFailures() = runBlocking {
        var seen: Triple<String, Accept, Boolean>? = null
        var reply: Fetch = Fetch.Ok("u", """{"search":[]}""".toByteArray(), null, false)
        val fetcher = Fetcher { url, accept, manual, _ -> seen = Triple(url, accept, manual); reply }
        assertEquals(Lookup.Found(emptyList()), Catalogs.search(fetcher, Catalog.WIKIDATA, "x") { true })
        assertEquals(Triple(Catalogs.url(Catalog.WIKIDATA, "x"), Accept.JSON, false), seen)
        for (failure in listOf(Fetch.Status(500, "u"), Fetch.Closed(Gate.OFFLINE_MODE), Fetch.Unsupported("text/html"))) {
            reply = failure
            assertTrue(Catalogs.search(fetcher, Catalog.WIKIDATA, "x") { true } is Lookup.Failed)
        }
        seen = null
        assertTrue(Catalogs.search(fetcher, Catalog.WIKIDATA, "   ") { true } is Lookup.Failed)
        assertNull(seen)
    }

    @Test
    fun aCatalogResultNeverReplacesWhatTheOwnerTyped() {
        val filled = Catalogs.fill(mapOf("creator" to "Mine"), Candidate("T", creator = "Theirs", year = "2001"))
        assertEquals(mapOf("creator" to "Mine", "year" to "2001"), filled)
    }

    @Test
    fun aSecondQuantityIsKeptAsWrittenAndNeverScaled() {
        for (line in listOf(
            "1 kg 500 g potatoes", "1 lb 4 oz flour", "1 cup flour plus 2 tbsp", "1 cup (240 ml) plus 2 tbsp milk",
            "2 cups milk and 100ml cream", "2 eggs and 100 g flour", "1 can tomatoes plus 200 g cheese",
            "1 can 400 g tomatoes plus 200 g cheese",
        )) {
            assertEquals(Ingredient(null, "", line), Ingredients.parse(line))
            assertEquals(listOf("$line (not scaled)"), Ingredients.combine(listOf(RecipeLines(listOf(line), 2.0))))
        }
        assertEquals(1.0, Ingredients.parse("1 tin (400 g) tomatoes")!!.quantity)
        assertEquals(2.0, Ingredients.parse("2 cans 400 g chickpeas")!!.quantity)
        assertEquals(1.0, Ingredients.parse("1 can 400g tomatoes, drained and chopped")!!.quantity)
        assertEquals(1.0, Ingredients.parse("1 bunch spinach, roughly 250g")!!.quantity)
        assertEquals(500.0, Ingredients.parse("500 g chicken, cut into 2 pieces")!!.quantity)
    }
}
