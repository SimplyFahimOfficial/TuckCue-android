package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.planning.Wanted
import dev.tuckcue.app.sources.Recipe
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.LinkState
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.RelationKind
import dev.tuckcue.app.storage.SavedSearch
import dev.tuckcue.app.storage.Source
import dev.tuckcue.app.storage.Tags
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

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

    private suspend fun planNames() = Organizer.planOrder(knowledge.planEntries())

    @Test
    fun plansAreRenamedReorderedAndReset(): Unit = runBlocking {
        organizer.addToPlan("Meals", null, null, "a")
        organizer.addToPlan("Meals", null, null, "b")
        organizer.addToPlan("Routine", null, null, "c")
        assertFalse(organizer.renamePlan("Routine", "meals"))
        assertFalse(organizer.renamePlan("Routine", "  "))
        assertTrue(organizer.renamePlan("Routine", "Morning"))
        assertEquals(listOf("Meals", "Morning"), planNames())
        organizer.movePlan("Morning", up = true)
        assertEquals(listOf("Morning", "Meals"), planNames())
        // Reordering inside a plan keeps where the plan is, and a new plan goes last.
        organizer.movePlanEntry(knowledge.planEntries().single { it.note == "b" }.id, up = true)
        organizer.addToPlan("Aaa", null, null, "d")
        assertEquals(listOf("Morning", "Meals", "Aaa"), planNames())
        assertEquals(listOf("b", "a"), knowledge.planEntries().filter { it.plan == "Meals" }.map { it.note })

        val c = knowledge.planEntries().single { it.note == "c" }
        organizer.setPlanDone(c.id, true)
        organizer.resetPlan("Morning")
        assertFalse(knowledge.planEntries().single { it.note == "c" }.done)
    }

    @Test
    fun theGroceryListLeavesOutThePantry(): Unit = runBlocking {
        organizer.addToPlan(Organizer.PANTRY, null, null, "500 g rice")
        organizer.addToPlan(Organizer.PANTRY, null, null, "6 eggs")
        organizer.addToPlan(Organizer.PANTRY, null, null, "milk")
        organizer.setPlanDone(knowledge.planEntries().single { it.note == "milk" }.id, true)
        val recipe = item("Synthetic khichdi", "Ingredients\n1 kg rice\n2 eggs\n1 l milk")
        val list = organizer.groceryList(listOf(Wanted(organizer.recipe(recipe.id)!!)), 5)!!
        assertTrue("- [ ] 0.5 kg rice (0.5 kg already in the pantry)" in list.body)
        assertTrue("- [ ] 1 l milk" in list.body)
        assertTrue("Already in the pantry: eggs" in list.body)
    }

    @Test
    fun suggestionsShareATagMakerOrLinkAndASavedPartPointsBack(): Unit = runBlocking {
        val first = item("First film", "See https://example.org/list")
        val tagged = item("Tagged note")
        val maker = item("Second film")
        val linked = item("Linking note", "https://example.org/list")
        item("Unrelated")
        repository.modify(first.id) { it.copy(userTags = Tags.store(listOf("goa"))) }
        repository.modify(tagged.id) { it.copy(userTags = Tags.store(listOf("goa"))) }
        organizer.setEntry(first.id, EntryType.MOVIE, null, mapOf("creator" to "Zorblat"), "", 1)
        organizer.setEntry(maker.id, EntryType.MOVIE, null, mapOf("creator" to "Zorblat"), "", 1)
        assertEquals(
            setOf(tagged.id, maker.id, linked.id),
            organizer.suggestions(first.id).map { it.itemId }.toSet(),
        )
        organizer.relate(first.id, maker.id, RelationKind.RELATED, 2)
        assertFalse(maker.id in organizer.suggestions(first.id).map { it.itemId })

        val part = organizer.saveAsItem(first.id, EntryType.RECIPE, "Soup", "1 l water", 3)!!
        assertEquals(Privacy.PRIVATE, part.privacy)
        assertEquals("1 l water", EntryFields.read(knowledge.entry(part.id)!!.fields)["ingredients"])
        val link = knowledge.observeRelated(part.id).first().single()
        assertEquals(RelationKind.EXTRACTED_FROM, link.kind)
        assertEquals(first.id, link.itemId)
        assertNull(organizer.saveAsItem(first.id, EntryType.PLACE, " ", "x", 4))
    }

    @Test
    fun manualCorrectionsSurviveReadingAgain(): Unit = runBlocking {
        val saved = item("Draft name", "Ingredients\n1 kg rice")
        repository.edit(saved.id, 2) { it.copy(title = "My title", titleEdited = true) }
        organizer.setEntry(saved.id, EntryType.RECIPE, EntryStatus.DONE, mapOf("ingredients" to "2 kg rice"), "", 3)
        organizer.addCard(saved.id, "Q", "A", 10, 3)
        val pipeline = AnalysisPipeline(repository, ContentExtractor(repository.attachments, Ocr(targetContext)))
        pipeline.analyze(saved.id)
        // Changed words are read again too.
        repository.edit(saved.id, 4) { it.copy(body = "Ingredients\n3 kg rice") }
        pipeline.analyze(saved.id)
        assertEquals("My title", repository.items.get(saved.id)!!.title)
        val entry = knowledge.entry(saved.id)!!
        assertEquals(EntryType.RECIPE, entry.type)
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(listOf("2 kg rice"), organizer.recipe(saved.id)!!.lines)
        assertEquals("A", knowledge.cards(saved.id).single().back)
    }

    @Test
    fun newTypesAndPlanOrderComeBackFromABackup(): Unit = runBlocking {
        val bill = item("Synthetic bill")
        organizer.setEntry(bill.id, EntryType.BILL, EntryStatus.DONE, mapOf("price" to "10", "paidOn" to "2027-01-02"), "", 1)
        organizer.addToPlan("Alpha", null, null, "a")
        organizer.addToPlan("Beta", null, null, "b")
        organizer.movePlan("Beta", up = true)
        val archive = ByteArrayOutputStream()
        Backup(repository, iterations = 1_000).export(archive, "synthetic passphrase".toCharArray())
        TestLibrary().use { other ->
            Backup(other.repository, iterations = 1_000)
                .restore(ByteArrayInputStream(archive.toByteArray()), "synthetic passphrase".toCharArray())
            val restored = other.repository.knowledge
            assertEquals(listOf("Synthetic bill"), restored.observeShelf(EntryType.BILL).first().map { it.title })
            assertEquals(listOf("Beta", "Alpha"), Organizer.planOrder(restored.planEntries()))
        }
    }
}
