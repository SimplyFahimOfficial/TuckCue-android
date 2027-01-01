package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.planning.Wanted
import dev.tuckcue.app.sources.Recipe
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.storage.Source
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Types, links, smart collections, cards, plans and grocery lists on the encrypted database. */
@RunWith(AndroidJUnit4::class)
class PlanningTest {
    private lateinit var library: TestLibrary
    private val repository get() = library.repository
    private val knowledge get() = repository.knowledge
    private val organizer get() = Organizer(repository)

    @Before fun setUp() { library = TestLibrary() }

    @After fun tearDown() = library.close()

    private suspend fun item(title: String, body: String = "", kind: Kind = Kind.NOTE, privacy: Privacy = Privacy.PRIVATE) =
        repository.insert(Item(kind = kind, title = title, body = body, privacy = privacy, createdAt = 1))

    private suspend fun titles(query: String) = repository.search(query).second.map { it.title }

    @Test
    fun anEntryIsSearchableUntilRemoved(): Unit = runBlocking {
        val film = item("Synthetic film")
        assertTrue(organizer.setEntry(film.id, EntryType.MOVIE, EntryStatus.WANT, mapOf("creator" to "Zorblat", "year" to " "), "", 5))
        assertEquals(listOf("Synthetic film"), titles("entry:movie status:want"))
        assertEquals(listOf("Synthetic film"), titles("zorblat"))
        assertEquals(listOf("Synthetic film"), knowledge.observeShelf(EntryType.MOVIE).first().map { it.title })
        assertFalse("year" in knowledge.entry(film.id)!!.fields)

        organizer.updateEntry(film.id, 6) { it.copy(status = EntryStatus.DONE) }
        assertTrue(titles("status:want").isEmpty())
        organizer.removeEntry(film.id)
        assertTrue(titles("zorblat").isEmpty())
        assertNull(knowledge.entry(film.id))
        assertFalse(organizer.setEntry(9_999, EntryType.BOOK, null, emptyMap(), "", 1))
    }

    @Test
    fun oneLinkIsReadFromBothEndsAndGoesWithItsItem(): Unit = runBlocking {
        val project = item("Project")
        val task = item("Task", kind = Kind.TASK)
        assertTrue(organizer.relate(task.id, project.id, RelationKind.PART_OF, 1))
        assertFalse(organizer.relate(task.id, project.id, RelationKind.PART_OF, 2))
        assertFalse(organizer.relate(project.id, task.id, RelationKind.PART_OF, 2))
        assertFalse(organizer.relate(task.id, task.id, RelationKind.RELATED, 2))
        val fromProject = knowledge.observeRelated(project.id).first().single()
        assertEquals(task.id, fromProject.itemId)
        assertFalse(fromProject.outgoing)
        assertTrue(knowledge.observeRelated(task.id).first().single().outgoing)

        repository.delete(task.id)
        assertTrue(knowledge.observeRelated(project.id).first().isEmpty())
        assertTrue(knowledge.relations().isEmpty())
    }

    @Test
    fun aSavedSearchFindsWhatMatchesWhenOpened(): Unit = runBlocking {
        val id = knowledge.insert(SavedSearch(name = "Books", query = "entry:book"))
        val book = item("Synthetic book")
        organizer.setEntry(book.id, EntryType.BOOK, null, emptyMap(), "", 1)
        val saved = knowledge.savedSearches().single()
        assertEquals(listOf("Synthetic book"), titles(saved.query))
        knowledge.update(saved.copy(name = "Reading"))
        assertEquals("Reading", knowledge.savedSearches().single().name)
        knowledge.dropSearch(id)
        assertTrue(knowledge.savedSearches().isEmpty())
    }

    @Test
    fun cardsComeDueByLeitnerBox(): Unit = runBlocking {
        val notes = item("Notes")
        assertFalse(organizer.addCard(notes.id, "Question", " ", 100, 1))
        assertTrue(organizer.addCard(notes.id, "Question", "Answer", 100, 1))
        val card = knowledge.observeDueCards(100, 10).first().single()
        organizer.review(card, good = true, today = 100, now = 2)
        assertTrue(knowledge.observeDueCards(100, 10).first().isEmpty())
        val next = knowledge.observeDueCards(101, 10).first().single()
        assertEquals(1, next.box)
        organizer.editCard(next, "New question", "New answer")
        assertEquals("New question", knowledge.cards(notes.id).single().front)
        repository.trash(notes.id, 3)
        assertTrue(knowledge.observeDueCards(500, 10).first().isEmpty())
    }

    @Test
    fun plansKeepTheOwnersOrder(): Unit = runBlocking {
        val recipe = item("Synthetic dal")
        assertFalse(organizer.addToPlan("Meals", null, null, "  "))
        assertFalse(organizer.addToPlan(" ", recipe.id, null, ""))
        organizer.addToPlan("Meals", null, null, "first")
        organizer.addToPlan("Meals", recipe.id, null, "second")
        organizer.addToPlan("Meals", null, 20_000, "dated")
        suspend fun notes() = knowledge.planEntries().map { it.note }
        assertEquals(listOf("dated", "first", "second"), notes())

        val second = knowledge.planEntries().single { it.note == "second" }
        organizer.movePlanEntry(second.id, up = true)
        assertEquals(listOf("dated", "second", "first"), notes())
        // The top of its day: a dated entry is not a neighbour.
        organizer.movePlanEntry(second.id, up = true)
        assertEquals(listOf("dated", "second", "first"), notes())

        organizer.setPlanDone(second.id, true)
        val planned = knowledge.observePlanned().first().single { it.entry.id == second.id }
        assertTrue(planned.entry.done)
        assertEquals("Synthetic dal", planned.title)

        val list = organizer.planChecklist("Meals", 10)!!
        assertEquals(3, list.body.lines().count { it.startsWith("- [ ] ") })
        assertTrue("second · Synthetic dal" in list.body)
        assertEquals(recipe.id, knowledge.observeRelated(list.id).first().single().itemId)

        organizer.deletePlan("Meals")
        assertTrue(knowledge.planEntries().isEmpty())
        assertNull(organizer.planChecklist("Meals", 11))
        assertNotNull(repository.items.get(recipe.id))
    }

    @Test
    fun aGroceryListCombinesScalesAndLinksItsRecipes(): Unit = runBlocking {
        val typed = item("Typed recipe", privacy = Privacy.PRIVATE)
        organizer.setEntry(typed.id, EntryType.RECIPE, null, mapOf("servings" to "2", "ingredients" to "100 g rice\n1 egg"), "", 1)
        val page = item("Page recipe", kind = Kind.URL, privacy = Privacy.PUBLIC)
        val json = Json.encodeToString(Recipe.serializer(), Recipe("Page recipe", listOf("1 kg rice", "salt to taste"), servings = "4"))
        repository.putSource(Source(page.id, LinkState.PARTIAL, url = "https://example.org/r", recipe = json))
        val written = item("Written recipe", "Ingredients\n- 2 eggs\nMethod\n- Boil for 10 minutes")

        val recipes = listOf(typed, page, written).map { organizer.recipe(it.id)!! }
        assertEquals(listOf(2, 4, null), recipes.map { it.servings })
        assertEquals(listOf("- 2 eggs"), recipes[2].lines)

        val list = organizer.groceryList(listOf(Wanted(recipes[0], 4), Wanted(recipes[1]), Wanted(recipes[2], 10)), 50)!!
        assertEquals(Kind.NOTE, list.kind)
        assertEquals(Privacy.PRIVATE, list.privacy)
        assertEquals(
            listOf("- [ ] 1.2 kg rice", "- [ ] 4 eggs", "- [ ] salt to taste"),
            list.body.lines().filter { it.startsWith("- [") },
        )
        val links = knowledge.observeRelated(list.id).first()
        assertEquals(setOf(typed.id, page.id, written.id), links.map { it.itemId }.toSet())
        assertTrue(links.all { it.kind == RelationKind.EXTRACTED_FROM && it.outgoing })

        val empty = organizer.recipe(item("No list", "2 eggs would be nice").id)!!
        assertNull(organizer.groceryList(listOf(Wanted(empty)), 60))
    }
}
