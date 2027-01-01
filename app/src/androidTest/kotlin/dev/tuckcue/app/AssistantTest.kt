package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tuckcue.app.assistant.Answer
import dev.tuckcue.app.assistant.Assistant
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.assistant.Request
import dev.tuckcue.app.assistant.Resurfacing
import dev.tuckcue.app.storage.ChatTurn
import dev.tuckcue.app.storage.Entry
import dev.tuckcue.app.storage.EntryStatus
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Resurfaced
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** The assistant's local answers on the encrypted database, with synthetic items only. */
@RunWith(AndroidJUnit4::class)
class AssistantTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val today = LocalDate.now()
    private val now = System.currentTimeMillis()

    @After fun tearDown() = library.close()

    private suspend fun add(
        title: String, body: String = "", kind: Kind = Kind.NOTE, due: Long? = null, extracted: String = "", created: Long = now,
        type: EntryType? = null, status: EntryStatus? = null,
    ): Item {
        val item = repository.insert(Item(kind = kind, title = title, body = body, dueDay = due, extractedText = extracted, createdAt = created))
        repository.refreshFacts(item.id)
        type?.let { repository.knowledge.put(Entry(item.id, it, status, updatedAt = now)) }
        return item
    }

    private suspend fun ask(question: String, previous: Request? = null, collection: Long? = null): Answer =
        Assistant(repository).answer(Interpreter.interpret(question, today, previous), collection)

    private fun Answer.titles() = hits.map { it.item.title }.toSet()

    @Test
    fun tasksDueTomorrowAreCountedFromTheLibrary(): Unit = runBlocking {
        add("Submit form", kind = Kind.TASK, due = today.toEpochDay() + 1)
        add("Later task", kind = Kind.TASK, due = today.toEpochDay() + 5)
        val done = add("Done task", kind = Kind.TASK, due = today.toEpochDay() + 1)
        repository.setDone(done.id, true, now)
        val answer = ask("what tasks are due tomorrow")
        assertEquals(setOf("Submit form"), answer.titles())
        assertTrue(answer.hits.single().why.startsWith("Due "))
        assertEquals(1, answer.total)
    }

    @Test
    fun aRecipeIsFoundByItsIngredientInAnyScript(): Unit = runBlocking {
        add("Aloo dum", "Ingredients: आलू, jeera", type = EntryType.RECIPE)
        add("Dal", "Ingredients: lentils", type = EntryType.RECIPE)
        add("Potato prices", "potatoes cost ₹30")
        assertEquals(setOf("Aloo dum"), ask("find that recipe containing potatoes").titles())
    }

    @Test
    fun filmsNotWatchedAndTheFollowUp(): Unit = runBlocking {
        add("Space film", type = EntryType.MOVIE, status = EntryStatus.WANT)
        add("Seen film", type = EntryType.MOVIE, status = EntryStatus.DONE)
        add("Old film", type = EntryType.MOVIE, status = EntryStatus.WANT, created = now - 200L * 86_400_000)
        add("A note about film cameras")
        val unwatched = ask("show films I saved but have not watched")
        assertEquals(setOf("Space film", "Old film"), unwatched.titles())
        assertEquals(setOf("Space film"), ask("only from this month", unwatched.request).titles())
        assertEquals(setOf("Space film", "Old film", "Seen film", "A note about film cameras"), ask("films").titles())
    }

    @Test
    fun screenshotsWithPaymentDeadlinesLeaveOutWhatIsPaid(): Unit = runBlocking {
        add("Fee notice", kind = Kind.IMAGE, extracted = "Fee payment of ₹2,500 due 5 January 2030")
        add("Paid receipt", kind = Kind.IMAGE, extracted = "Payment received 5 January 2030")
        add("Holiday photo", kind = Kind.IMAGE, extracted = "payment terms")
        val answer = ask("show screenshots containing payment deadlines")
        assertEquals(setOf("Fee notice"), answer.titles())
        assertTrue("5 January 2030" in answer.hits.single().quote.orEmpty())
    }

    @Test
    fun aCollectionIsSummarisedFromItsOwnSentences(): Unit = runBlocking {
        val inside = add("Optics", "Light bends in a prism. Refraction depends on wavelength.")
        add("Outside", "Nothing to do with it.")
        val collection = repository.library.insert(ItemCollection(name = "Physics"))
        repository.library.join(collection, inside.id)
        assertTrue(ask("summarize the documents in this collection").chooseCollection)
        val answer = ask("summarize the documents in this collection", collection = collection)
        assertEquals(setOf("Optics"), answer.titles())
        val sentences = answer.summary.single().sentences
        assertTrue(sentences.isNotEmpty() && sentences.all { it in inside.body })
    }

    @Test
    fun missingEvidenceIsSaidPlainly(): Unit = runBlocking {
        add("Something else", "unrelated")
        val answer = ask("what did I save about volcanoes")
        assertTrue(answer.hits.isEmpty())
        assertTrue(answer.headline, answer.headline.startsWith("I do not have enough"))
    }

    @Test
    fun deletingAnItemDeletesAnswersDrawnFromIt(): Unit = runBlocking {
        val kept = add("Kept")
        val gone = add("Gone")
        repository.knowledge.insert(ChatTurn(question = "a", answer = "1", sources = kept.uuid, origin = "test", createdAt = now))
        repository.knowledge.insert(ChatTurn(question = "b", answer = "2", sources = "${kept.uuid} ${gone.uuid}", origin = "test", createdAt = now))
        repository.delete(gone.id)
        assertEquals(listOf("a"), repository.knowledge.turns().map { it.question })
    }

    @Test
    fun forgottenItemsResurfaceUntilDismissed(): Unit = runBlocking {
        val old = add("Forgotten note", created = now - 90L * 86_400_000)
        add("Due soon", kind = Kind.TASK, due = today.toEpochDay() + 2)
        assertEquals(setOf("Forgotten note", "Due soon"), Resurfacing.load(library.db, 5).map { it.title }.toSet())
        repository.knowledge.put(Resurfaced(old.id, now, dismissed = true))
        assertEquals(listOf("Due soon"), Resurfacing.load(library.db, 5).map { it.title })
    }
}
