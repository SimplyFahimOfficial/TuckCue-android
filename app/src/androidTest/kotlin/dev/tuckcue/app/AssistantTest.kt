package dev.tuckcue.app

import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.storage.ReminderState
import dev.tuckcue.app.storage.SegmentKind
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.ContentSegment
import dev.tuckcue.app.storage.AnalysisStatus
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
    fun anOverdueReminderOnANoteIsOverdue(): Unit = runBlocking {
        val note = add("Library books")
        repository.reminders.insert(
            Reminder(itemId = note.id, text = "Return them", startLocal = "2020-01-01T09:00", nextAt = now - 86_400_000, state = ReminderState.FIRED),
        )
        assertEquals(setOf("Library books"), ask("what is overdue").titles())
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

    @Test
    fun anExcludedWordLeavesItsItemsOut(): Unit = runBlocking {
        add("Plain dal", "lentils and cumin", type = EntryType.RECIPE)
        add("Onion soup", "onions and stock", type = EntryType.RECIPE)
        add("Pyaz pakora", "प्याज and besan", type = EntryType.RECIPE)
        add("Onionskin paper cake", "onionskin", type = EntryType.RECIPE)
        assertEquals(setOf("Plain dal", "Onionskin paper cake"), ask("recipes without onion").titles())
    }

    @Test
    fun completedTasksAreFoundByWhenTheyWereFinished(): Unit = runBlocking {
        val yesterday = add("Finished yesterday", kind = Kind.TASK, due = today.toEpochDay() - 40)
        repository.setDone(yesterday.id, true, now - 86_400_000)
        val old = add("Finished long ago", kind = Kind.TASK, due = today.toEpochDay() - 1)
        repository.setDone(old.id, true, now - 40L * 86_400_000)
        val answer = ask("tasks I completed yesterday")
        assertEquals(setOf("Finished yesterday"), answer.titles())
        assertTrue(answer.hits.single().why.startsWith("Finished "))
        // An open start is allowed.
        assertEquals(setOf("Finished long ago"), ask("tasks I completed more than 2 weeks ago").titles())
    }

    @Test
    fun aDateTypedOnAnEventOrProjectIsADate(): Unit = runBlocking {
        val soon = today.plusWeeks(1).with(java.time.DayOfWeek.WEDNESDAY)
        suspend fun entry(title: String, type: EntryType, date: LocalDate) {
            val item = add(title)
            repository.knowledge.put(Entry(item.id, type, fields = EntryFields.write(mapOf("date" to date.toString())), updatedAt = now))
        }
        entry("Fair", EntryType.EVENT, soon)
        entry("Far fair", EntryType.EVENT, soon.plusWeeks(5))
        entry("Shed", EntryType.PROJECT, soon)
        // A publication date is not something due.
        entry("Paper", EntryType.ARTICLE, soon)
        assertEquals(setOf("Fair"), ask("what events are next week").titles())
        val deadlines = ask("deadlines next week")
        assertEquals(setOf("Fair", "Shed"), deadlines.titles())
        assertTrue(deadlines.hits.all { it.why.startsWith("Event on ") || it.why.startsWith("Target date ") })
        assertEquals(setOf("Fair", "Far fair", "Shed"), ask("deadlines").titles())
        val ahead = library.db.knowledge().datedBetween(today.toEpochDay(), today.toEpochDay() + 14)
        assertTrue(ahead.toString(), ahead.size == 2 && ahead.all { it.day == soon.toEpochDay() })
        val current = library.db.knowledge().current(today.toEpochDay(), today.toEpochDay() + 14, Long.MAX_VALUE)
        assertEquals(setOf("Fair", "Shed"), current.map { it.title }.toSet())
    }

    @Test
    fun aSummaryOfAPartlyReadItemSaysSo(): Unit = runBlocking {
        val whole = add("Whole", "One full sentence here.")
        val part = add("Half read", "Another sentence here.")
        repository.items.update(repository.items.get(part.id)!!.copy(analysisStatus = AnalysisStatus.PARTIAL))
        val long = add("Very long", "word ".repeat(13_000))
        val assistant = Assistant(repository)
        assertEquals(null, assistant.summarize(whole.id).note)
        assertTrue(assistant.summarize(part.id).note.orEmpty().startsWith("Incomplete"))
        assertTrue(assistant.summarize(long.id).note.orEmpty().startsWith("Incomplete"))
    }

    @Test
    fun anAiReadingIsNotSummarisedAsTheItemsOwnWords(): Unit = runBlocking {
        val photo = add("Photo", kind = Kind.IMAGE, extracted = "Sign says closed today.")
        repository.knowledge.insert(
            ContentSegment(itemId = photo.id, kind = SegmentKind.VISION, text = "Description: guessedthing", source = "synthetic", createdAt = now),
        )
        val sentences = Assistant(repository).summarize(photo.id).summary.single().sentences
        assertTrue(sentences.toString(), sentences.none { "guessedthing" in it })
    }
}
