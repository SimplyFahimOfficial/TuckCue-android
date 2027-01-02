package dev.tuckcue.app

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.assistant.Chip
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.extract.LocalFacts
import dev.tuckcue.app.planning.Organizer
import dev.tuckcue.app.search.SearchQuery
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.RelationKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** Broadened search, its filters, and what Ask does with plans, study cards and chosen items. */
@RunWith(AndroidJUnit4::class)
class AssistantSearchTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val organizer get() = Organizer(repository)
    private val today = LocalDate.now()

    @After fun tearDown() = library.close()

    private suspend fun add(title: String, body: String = "", kind: Kind = Kind.NOTE, url: String? = null) =
        repository.insert(Item(kind = kind, title = title, body = body, sourceUrl = url, createdAt = System.currentTimeMillis()))

    private suspend fun entry(item: Item, type: EntryType, fields: Map<String, String>, status: EntryStatus? = null) {
        repository.knowledge.put(Entry(item.id, type, status, fields = EntryFields.write(fields), updatedAt = 1))
        repository.refreshIndex(item.id)
    }

    private suspend fun titles(query: String) = repository.search(query).second.map { it.title }.toSet()

    private suspend fun ask(question: String, only: List<Long> = emptyList()) =
        Assistant(repository).answer(Interpreter.interpret(question, today).copy(only = only))

    @Test
    fun wordForWordComesBeforeNarrowerAndClosestAndSaysWhich(): Unit = runBlocking {
        add("Strength routine", "Monday squats")
        add("Gym fees", "paid for exercise classes")
        val (query, results) = repository.search("exercise")
        assertEquals(listOf("Gym fees", "Strength routine"), results.map { it.title })
        assertEquals(SearchQuery.Match.ALL, query.match)
        assertEquals(SearchQuery.Match.RELATED, repository.search("fitness").first.match)
        // Only counted when asked for by name.
        assertEquals(1, ask("how many exercise").total)

        add("Ladakh packing", "thermals")
        add("Split", "the Goa trip")
        // A word found nowhere is too much to leave out; words that only never meet are not.
        assertTrue(ask("zanskar ladakh thermals").hits.isEmpty())
        val closest = ask("ladakh thermals goa")
        assertEquals(listOf("Ladakh packing"), closest.hits.map { it.item.title })
        assertTrue(closest.headline, closest.headline.startsWith("Not enough saved"))
        assertTrue(closest.note!!, "closest" in closest.note!!)
        assertEquals(emptySet<String>(), titles("sushi recipe"))
    }

    @Test
    fun cardsAndPlanNotesAreFoundAndForgottenWithThem(): Unit = runBlocking {
        val item = add("Chapter four")
        val now = System.currentTimeMillis()
        organizer.addCard(item.id, "What is osmosis?", "Water crossing a membrane", today.toEpochDay(), now)
        organizer.addToPlan("Goa", item.id, null, "book the scuba slot")
        organizer.addToPlan("Goa", null, null, "carry snorkel")
        assertEquals(setOf("Chapter four"), titles("osmosis"))
        assertEquals(setOf("Chapter four"), titles("scuba"))
        assertTrue(ask("membrane").hits.single().quote!!.contains("membrane"))
        assertEquals(listOf("Goa: carry snorkel"), ask("snorkel").planned)

        organizer.deleteCard(repository.knowledge.cards(item.id).single())
        organizer.deletePlan("Goa")
        assertEquals(emptySet<String>(), titles("osmosis"))
        assertEquals(emptySet<String>(), titles("scuba"))
    }

    @Test
    fun typedPricesDatesAndRunningTimesFilter(): Unit = runBlocking {
        val shoes = add("Shoes")
        entry(shoes, EntryType.PRODUCT, mapOf("price" to "8999"))
        val chair = add("Chair")
        entry(chair, EntryType.PRODUCT, mapOf("price" to "120", "currency" to "USD"))
        assertEquals(setOf("Shoes"), titles("amount<9000"))
        assertEquals(emptySet<String>(), titles("amount<100"))
        assertEquals(setOf("Chair"), titles("amount>100usd"))

        val bill = add("Water")
        entry(bill, EntryType.BILL, mapOf("date" to "2030-03-05"))
        assertEquals(setOf("Water"), titles("after:2030-03-01 before:2030-03-10"))
        assertEquals(emptySet<String>(), titles("after:2030-04-01"))
        assertEquals("Bill due", ask("what is due in march 2030").hits.single().why.take(8))

        val short = add("Short one")
        entry(short, EntryType.MOVIE, mapOf("runtime" to "95"), EntryStatus.WANT)
        val long = add("Long one")
        entry(long, EntryType.MOVIE, mapOf("runtime" to "190"))
        assertEquals(listOf("Short one"), ask("films under two hours").hits.map { it.item.title })
        assertEquals(setOf("Long one"), titles("films over 2 hours"))
    }

    /** The SQL of the newer filters, which only the packaged SQLite can judge. */
    @Test
    fun untimedFilmsAreNamedAndNegatedDatesKeepWhatHasNoDate(): Unit = runBlocking {
        entry(add("Timed"), EntryType.MOVIE, mapOf("runtime" to "95"))
        entry(add("Untimed"), EntryType.MOVIE, emptyMap())
        val result = Assistant(repository).library("films under two hours", 50)
        assertEquals(listOf("Timed"), result.items.map { it.title })
        assertTrue(result.note!!, "Untimed" in result.note!! && "“Timed”" !in result.note!!)
        assertTrue("Untimed" in ask("films under two hours").note!!)

        entry(add("Undated bill"), EntryType.BILL, emptyMap())
        entry(add("Due now"), EntryType.BILL, mapOf("date" to today.toString()))
        assertEquals(setOf("Undated bill"), titles("bills not due this week"))
        assertEquals(emptySet<String>(), titles("bills not saved this week"))
    }

    @Test
    fun aSavedAnswerAddsNoDatesEvenWhenReadAgain(): Unit = runBlocking {
        val note = organizer.noteFrom("What is due?", "Pay Rs 900 by 5 March 2030", emptyList(), 5)
        repository.update(note.copy(meta = LocalFacts.SAVED_ANSWER))
        repository.refreshFacts(note.id)
        assertEquals(emptyList<Any>(), repository.items.facts(note.id))
    }

    @Test
    fun siteFilterMatchesTheHostAndItsSubdomains(): Unit = runBlocking {
        add("one", kind = Kind.URL, url = "https://www.example.com/a")
        add("two", kind = Kind.URL, url = "https://blog.example.com?x=1")
        add("three", kind = Kind.URL, url = "https://other.test/example.com/")
        assertEquals(setOf("one", "two"), titles("site:example.com"))
    }

    @Test
    fun libraryShowsWhatItReadFromTheWordsAndLetsItGo(): Unit = runBlocking {
        val pather = add("Pather")
        entry(pather, EntryType.MOVIE, emptyMap(), EntryStatus.WANT)
        val seen = add("Seen")
        entry(seen, EntryType.MOVIE, emptyMap(), EntryStatus.DONE)
        val assistant = Assistant(repository)
        val result = assistant.library("films I haven't watched", 50)
        assertEquals(listOf("Pather"), result.items.map { it.title })
        val progress = result.chips.single { it.type == Chip.Type.PROGRESS }
        val wider = assistant.library("films I haven't watched", 50, removed = listOf(progress.label))
        assertEquals(setOf("Pather", "Seen"), wider.items.map { it.title }.toSet())
        // A title that reads like a date is still a title.
        add("The Day After Tomorrow")
        assertEquals(listOf("The Day After Tomorrow"), assistant.library("the day after tomorrow", 50).items.map { it.title })
    }

    @Test
    fun chosenItemsAreAllThatIsReadAndAnAnswerBecomesALinkedNote(): Unit = runBlocking {
        val rent = add("Rent", "deposit 60000")
        add("Locker", "deposit of jewels")
        val answer = ask("deposit", only = listOf(rent.id))
        assertEquals(listOf("Rent"), answer.hits.map { it.item.title })
        assertTrue(ask("passport", only = listOf(rent.id)).headline.contains("do not say enough"))

        val note = organizer.noteFrom("What is the deposit?", "deposit 60000", listOf(rent.id), 5)
        assertEquals(Privacy.PRIVATE, note.privacy)
        val link = repository.knowledge.relationsOf(note.id).single()
        assertEquals(rent.id to RelationKind.EXTRACTED_FROM, link.toId to link.kind)
    }

    private fun waitFor(text: String) = compose.waitUntil(30_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @get:org.junit.Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun askFromAnItemAndSaveTheAnswer(): Unit = runBlocking {
        app.ready.await()
        val item = app.repository.insert(
            Item(kind = Kind.NOTE, title = "Zzz synthetic lease", body = "Synthetic deposit words", createdAt = System.currentTimeMillis()),
        )
        try {
            waitFor("Zzz synthetic lease")
            compose.onAllNodesWithText("Zzz synthetic lease").onFirst().performClick()
            waitFor("Ask about this")
            compose.onNodeWithText("Ask about this").performScrollTo().performClick()
            waitFor("Save answer as note")
            compose.onNodeWithContentDescription("Remove filter in the chosen item").assertExists()
            compose.onNodeWithText("Save answer as note").performScrollTo().performClick()
            eventually { app.repository.knowledge.relationsOf(item.id).isNotEmpty() }
        } finally {
            app.repository.knowledge.relationsOf(item.id).forEach { app.repository.delete(it.fromId) }
            app.repository.delete(item.id)
            app.repository.knowledge.clearTurns()
        }
    }
}
