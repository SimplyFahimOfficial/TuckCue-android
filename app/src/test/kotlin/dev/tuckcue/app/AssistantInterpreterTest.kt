package dev.tuckcue.app

import dev.tuckcue.app.extract.LocalAnalyzer
import dev.tuckcue.app.assistant.Chip
import dev.tuckcue.app.assistant.Intent
import dev.tuckcue.app.assistant.Interpreter
import dev.tuckcue.app.assistant.Progress
import dev.tuckcue.app.assistant.Request
import dev.tuckcue.app.storage.EntryType
import dev.tuckcue.app.storage.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AssistantInterpreterTest {
    /** A Wednesday. */
    private val today = LocalDate.of(2027, 3, 10)

    private fun ask(question: String, previous: Request? = null) = Interpreter.interpret(question, today, previous)

    private fun day(month: Int, day: Int) = LocalDate.of(2027, month, day).toEpochDay()

    private val notes = setOf(Kind.NOTE, Kind.TEXT)

    @Test
    fun chemistryNotesSavedLastWeek() {
        val request = ask("find the chemistry notes I saved last week")
        assertEquals(listOf("chemistry"), request.terms)
        assertEquals(notes, request.kinds)
        assertEquals(day(3, 1) to day(3, 7), request.saved!!.from to request.saved!!.to)
        assertNull(request.due)
    }

    @Test
    fun screenshotsContainingPaymentDeadlines() {
        val request = ask("show screenshots containing payment deadlines")
        assertEquals(listOf("payment"), request.terms)
        assertEquals(setOf(Kind.IMAGE), request.kinds)
        assertTrue(request.deadline)
    }

    @Test
    fun tasksDueTomorrow() {
        val request = ask("what tasks are due tomorrow")
        assertEquals(emptyList<String>(), request.terms)
        assertEquals(setOf(Kind.TASK), request.kinds)
        assertEquals(day(3, 11) to day(3, 11), request.due!!.from to request.due!!.to)
        assertNull(request.saved)
        assertTrue(!request.deadline)
    }

    @Test
    fun recipeContainingPotatoes() {
        val request = ask("find that recipe containing potatoes")
        assertEquals(EntryType.RECIPE, request.entryType)
        assertEquals(listOf("potatoes"), request.terms)
        assertTrue(!request.followUp)
    }

    @Test
    fun filmsSavedButNotWatched() {
        for (question in listOf("show films I saved but have not watched", "show films I saved but haven’t watched", "unwatched movies")) {
            val request = ask(question)
            assertEquals(question, EntryType.MOVIE, request.entryType)
            assertEquals(question, Progress.NOT_DONE, request.progress)
            assertEquals(question, emptyList<String>(), request.terms)
        }
    }

    @Test
    fun summariseThisCollection() {
        val request = ask("summarize the documents in this collection")
        assertEquals(Intent.SUMMARIZE, request.intent)
        assertTrue(request.thisCollection)
        assertTrue(request.kinds.isEmpty())
        assertEquals(emptyList<String>(), request.terms)
        assertEquals("Physics", ask("summarise the Physics collection").collectionName)
        assertEquals("Physics", ask("notes in collection Physics").collectionName)
        assertNull(ask("find my stamp collection").collectionName)
    }

    @Test
    fun whatDidISaveAbout() {
        val request = ask("what did I save about black holes")
        assertEquals(listOf("black", "holes"), request.terms)
        assertTrue(request.kinds.isEmpty())
        assertNull(request.saved)
    }

    @Test
    fun followUpsNarrowThePreviousQuestion() {
        val films = ask("show films about space")
        val unwatched = ask("which of those are unwatched", films)
        assertEquals(EntryType.MOVIE, unwatched.entryType)
        assertEquals(Progress.NOT_DONE, unwatched.progress)
        assertEquals(listOf("space"), unwatched.terms)

        val lastMonth = ask("only from last month", unwatched)
        assertEquals(EntryType.MOVIE, lastMonth.entryType)
        assertEquals(day(2, 1) to day(2, 28), lastMonth.saved!!.from to lastMonth.saved!!.to)
        assertEquals(listOf("space"), lastMonth.terms)

        // A new question does not inherit anything.
        assertNull(ask("find the chemistry notes", lastMonth).entryType)
    }

    @Test
    fun countsRandomAmountsAndTags() {
        assertEquals(Intent.COUNT, ask("how many recipes did I save").intent)
        assertEquals(Intent.RANDOM, ask("pick a random film").intent)
        val cheap = ask("things under ₹1,000 #home")
        assertEquals(100_000L to "INR", cheap.maxAmount to cheap.currency)
        assertEquals(listOf("home"), cheap.tags)
        assertEquals(emptyList<String>(), cheap.terms)
        assertEquals(2_000L to "USD", ask("invoices over $20").let { it.minAmount to it.currency })
        assertEquals(day(3, 9) to null, ask("overdue tasks").due!!.let { it.to to it.from })
    }

    @Test
    fun weekdaysAndPossessives() {
        assertEquals(day(3, 12), ask("tasks due on Friday").due!!.from)
        assertEquals(day(3, 5), ask("notes I saved on Friday").saved!!.from)
        ask("today's recent tasks").let {
            assertEquals(day(3, 10), it.due!!.from)
            assertEquals(emptyList<String>(), it.terms)
        }
    }

    @Test
    fun aMisreadFilterCanBeRemoved() {
        val request = ask("find the chemistry notes I saved last week")
        val chips = request.chips()
        assertEquals(listOf(Chip.Type.TERM, Chip.Type.KIND, Chip.Type.SAVED), chips.map { it.type })
        assertTrue(request.without(chips[1]).kinds.isEmpty())
        assertNull(request.without(chips[2]).saved)
        assertTrue(request.without(chips[0]).terms.isEmpty())
    }

    @Test
    fun hindi() {
        ask("पिछले हफ्ते के रसायन नोट दिखाओ").let {
            assertEquals(listOf("रसायन"), it.terms)
            assertEquals(notes, it.kinds)
            assertEquals(day(3, 1) to day(3, 7), it.saved!!.from to it.saved!!.to)
        }
        ask("कल कौन से काम देय हैं").let {
            assertEquals(setOf(Kind.TASK), it.kinds)
            assertEquals(day(3, 11), it.due!!.from)
            assertEquals(emptyList<String>(), it.terms)
        }
        // The same word means yesterday when the question is about something already saved.
        assertEquals(day(3, 9), ask("कल सेव किए नोट").saved!!.from)
        ask("आलू वाली रेसिपी खोजो").let {
            assertEquals(EntryType.RECIPE, it.entryType)
            assertEquals(listOf("आलू"), it.terms)
        }
        ask("फिल्में जो मैंने नहीं देखी").let {
            assertEquals(EntryType.MOVIE, it.entryType)
            assertEquals(Progress.NOT_DONE, it.progress)
            assertEquals(emptyList<String>(), it.terms)
        }
        assertEquals(Intent.SUMMARIZE, ask("इस संग्रह का सारांश").intent)
        assertEquals(Intent.COUNT, ask("कितने काम हैं").intent)
    }

    @Test
    fun bengali() {
        ask("গত সপ্তাহের রসায়ন নোট দেখাও").let {
            assertEquals(listOf(java.text.Normalizer.normalize("রসায়ন", java.text.Normalizer.Form.NFKC)), it.terms)
            assertEquals(notes, it.kinds)
            assertEquals(day(3, 1) to day(3, 7), it.saved!!.from to it.saved!!.to)
        }
        ask("আগামীকাল কোন কাজ বাকি").let {
            assertEquals(setOf(Kind.TASK), it.kinds)
            assertEquals(day(3, 11), it.due!!.from)
            assertEquals(emptyList<String>(), it.terms)
        }
        ask("আলু দিয়ে রেসিপি খুঁজে দাও").let {
            assertEquals(EntryType.RECIPE, it.entryType)
            assertTrue("আলু" in it.terms)
        }
        ask("যে সিনেমা দেখিনি").let {
            assertEquals(EntryType.MOVIE, it.entryType)
            assertEquals(Progress.NOT_DONE, it.progress)
        }
        ask("যে সিনেমা দেখা হয়নি").let { assertEquals(Progress.NOT_DONE, it.progress) }
        ask("গত মাসে সেভ করা স্ক্রিনশট").let {
            assertEquals(setOf(Kind.IMAGE), it.kinds)
            assertEquals(day(2, 1), it.saved!!.from)
        }
    }

    private fun Request.labels() = chips().map { it.label }

    @Test
    fun anExcludedWordIsLeftOutNeverSearchedFor() {
        for ((question, word) in listOf(
            "recipes without onion" to "onion", "recipes with no egg" to "egg", "recipes without any onion" to "onion",
            "बिना प्याज की रेसिपी" to "प्याज", "प्याज के बिना रेसिपी" to "प्याज", "পেঁয়াজ ছাড়া রেসিপি" to "পেঁয়াজ",
        )) {
            val request = ask(question)
            assertEquals(question, emptyList<String>(), request.terms)
            assertEquals(question, EntryType.RECIPE, request.entryType)
            assertTrue(question + request.labels(), "without: " + LocalAnalyzer.normalize(word) in request.labels())
        }
        ask("recipes with potato without onion or garlic").let {
            assertEquals(listOf("potato"), it.terms)
            assertTrue(it.labels().containsAll(listOf("without: onion", "without: garlic")))
        }
    }

    @Test
    fun aLongerExclusionIsOnePhraseAndNoPartOfItIsRequired() {
        for ((question, phrase) in listOf(
            "recipes without green chilli" to "green chilli", "recipes without olive oil" to "olive oil",
            "recipes with no baking powder" to "baking powder", "recipes without added sugar" to "sugar",
            "recipes without using oven" to "oven", "recipes without cream cheese" to "cream cheese",
            "recipes without egg yolk" to "egg yolk", "recipes without chilli powder" to "chilli powder",
            "recipes without maple syrup" to "maple syrup", "recipes without corn flour" to "corn flour",
        )) {
            val request = ask(question)
            assertEquals(question, emptyList<String>(), request.terms)
            assertEquals(question, listOf(phrase), request.without)
        }
    }

    @Test
    fun anExclusionNeverSwallowsTheWordsAfterIt() {
        for ((question, word) in listOf(
            "recipes without eggs yesterday" to "eggs", "recipes without egg vegetarian" to "egg",
            "recipes without onion last week" to "onion", "बिना प्याज रेसिपी" to "प्याज",
        )) {
            assertEquals(question, listOf(LocalAnalyzer.normalize(word)), ask(question).without)
        }
        assertEquals(EntryType.RECIPE, ask("बिना प्याज रेसिपी").entryType)
        for (question in listOf("todos in 3 days", "anything coming up in 3 days")) {
            assertEquals(question, day(3, 13), ask(question).due?.from)
        }
    }

    @Test
    fun aDurationInATitleIsNotADate() {
        for (question in listOf("learn Spanish in 30 days", "Rome in a day", "article about sleeping in one day")) {
            assertEquals(question, null, ask(question).due)
            assertTrue(question, ask(question).terms.isNotEmpty())
        }
        ask("bills in 3 days").let { assertEquals(day(3, 13), it.due!!.from) }
        ask("notes saved within a week").let {
            assertEquals(day(3, 3) to day(3, 10), it.saved!!.from to it.saved!!.to)
        }
    }

    @Test
    fun thingsStillToDoAreNotFinishedOnes() {
        for (question in listOf(
            "tasks not yet finished", "tasks to be done", "tasks that still need to be done", "tasks I haven't finished",
            "tasks I have not yet completed", "films I never watched", "books I've never read", "films I haven't yet seen",
            "फिल्में जो मैंने नहीं देखीं", "किताबें जो मैंने नहीं पढ़ीं",
        )) {
            val request = ask(question)
            assertEquals(question, Progress.NOT_DONE, request.progress)
            assertEquals(question, emptyList<String>(), request.terms)
        }
        ask("what needs to be done today").let {
            assertEquals(Progress.NOT_DONE, it.progress)
            assertEquals(setOf(Kind.TASK), it.kinds)
            assertEquals(day(3, 10), it.due?.from)
            assertNull(it.saved)
            assertEquals(emptyList<String>(), it.terms)
        }
    }

    @Test
    fun timesAreNotMoneyAndMultipliersCount() {
        for (question in listOf("recipes under 30 minutes", "saved more than 2 weeks ago", "recipes over 45 mins", "bags under 2 kg")) {
            ask(question).let { assertEquals(question, null to null, it.minAmount to it.maxAmount) }
        }
        assertEquals(20_000_000L, ask("invoices over 2 lakh").minAmount)
        assertEquals(100_000L, ask("things under 1k").maxAmount)
        assertEquals(150_000_00L, ask("things under ₹1.5 lakh").maxAmount)
        assertEquals(500_000L, ask("5 हज़ार से कम").maxAmount)
        assertEquals(50_000L, ask("things under 500.").maxAmount)
        assertEquals(emptyList<String>(), ask("invoices over 2 lakh").terms - "invoices")
        ask("notes saved more than 2 weeks ago").let {
            assertNull(it.saved?.from)
            assertEquals(LocalDate.of(2027, 2, 24).toEpochDay(), it.saved?.to)
            assertEquals(emptyList<String>(), it.terms)
        }
    }

    @Test
    fun completedTasksAreDatedByWhenTheyWereFinished() {
        for (question in listOf("tasks I completed last week", "finished tasks last week")) {
            val request = ask(question)
            assertEquals(question, Progress.DONE, request.progress)
            assertNull(question, request.due)
            assertNull(question, request.saved)
            assertTrue(question + request.labels(), "finished last week (1 Mar 2027 to 7 Mar 2027)" in request.labels())
        }
        ask("completed tasks due last week").let { assertEquals(day(3, 1), it.due!!.from) }
    }

    @Test
    fun relativeDaysAndLatestAreUnderstood() {
        fun due(question: String) = ask(question).let {
            assertEquals(question, emptyList<String>(), it.terms)
            it.due!!.from to it.due!!.to
        }
        fun saved(question: String) = ask(question).let {
            assertEquals(question, emptyList<String>(), it.terms)
            it.saved!!.from to it.saved!!.to
        }
        assertEquals(day(3, 13) to day(3, 13), due("tasks due in 3 days"))
        assertEquals(day(3, 10) to day(3, 13), due("tasks due within 3 days"))
        assertEquals(day(3, 13) to day(3, 14), due("events this weekend"))
        assertEquals(day(3, 8) to day(3, 8), saved("notes saved 2 days ago"))
        assertEquals(day(3, 1) to day(3, 7), saved("notes saved a week ago"))
        ask("latest recipes").let {
            assertEquals(emptyList<String>(), it.terms)
            assertTrue("newest first" in it.labels())
        }
    }
}
