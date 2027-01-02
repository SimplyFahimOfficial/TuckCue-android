package dev.tuckcue.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.analysis.AnalysisPipeline
import dev.tuckcue.app.assistant.ResurfacingPrefs
import dev.tuckcue.app.extract.ContentExtractor
import dev.tuckcue.app.extract.Ocr
import dev.tuckcue.app.storage.AnalysisStatus
import dev.tuckcue.app.storage.Backup
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.NO_DAY
import dev.tuckcue.app.storage.Privacy
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Tags
import dev.tuckcue.app.tasks.Briefing
import dev.tuckcue.app.tasks.BriefingCounts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.LocalDateTime

/** Extraction decisions, search consistency, merging and tasks, on the real encrypted schema. */
@RunWith(AndroidJUnit4::class)
class IntelligenceTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val pipeline get() = AnalysisPipeline(repository, ContentExtractor(repository.attachments, Ocr(targetContext)))

    @After
    fun close() = library.close()

    private suspend fun note(body: String, kind: Kind = Kind.NOTE): Item {
        val item = repository.insert(Item(kind = kind, title = "Synthetic", body = body, createdAt = System.currentTimeMillis()))
        pipeline.analyze(item.id)
        return repository.items.get(item.id)!!
    }

    private suspend fun facts(id: Long, type: FactType): List<Fact> = repository.items.facts(id).filter { it.type == type }

    private suspend fun found(query: String) = repository.search(query).second.map { it.id }

    private suspend fun suggestions() = repository.items.observeSuggestions(100).first()

    private suspend fun edit(id: Long, body: String) {
        repository.edit(id, System.currentTimeMillis()) { it.copy(body = body) }
        pipeline.analyze(id)
    }

    @Test
    fun correctionsAndDismissalsLastWhileTheirWordsDo(): Unit = runBlocking {
        val item = note("Pay the fee of ₹500 by 2027-01-05.")
        repository.decide(facts(item.id, FactType.AMOUNT).single().id, FactState.CORRECTED) { it.copy(value = 60_000) }
        repository.decide(facts(item.id, FactType.ACTION).single().id, FactState.DISMISSED)
        repository.requestReading(item.id)
        pipeline.analyze(item.id)
        edit(item.id, "Pay the fee of ₹500 by 2027-01-05.\nMore words.")
        assertEquals(listOf(60_000L), facts(item.id, FactType.AMOUNT).map { it.value })
        assertEquals(listOf(FactState.DISMISSED), facts(item.id, FactType.ACTION).map { it.state })
        assertTrue(suggestions().isEmpty())
        // The amount filter follows the correction.
        assertEquals(listOf(item.id), found("amount>550"))
        // Once the words are gone, so is the decision about them.
        edit(item.id, "Nothing to do here.")
        assertTrue(repository.items.facts(item.id).isEmpty())
        assertTrue(found("amount>550").isEmpty())
    }

    @Test
    fun acceptingASuggestionMakesOneTaskThatKnowsItsSource(): Unit = runBlocking {
        val item = note("Submit the synthetic form by 2027-02-01")
        val suggestion = suggestions().single()
        assertEquals(item.id, suggestion.itemId)
        val day = LocalDate.of(2027, 2, 1).toEpochDay()
        val task = repository.accept(suggestion.id, suggestion.text, suggestion.value, 1)!!
        assertEquals(day, task.dueDay)
        assertEquals(item.uuid, task.sourceUuid)
        assertEquals(Privacy.PRIVATE, task.privacy)
        assertNull("a second tap adds nothing", repository.accept(suggestion.id, "again", null, 2))
        pipeline.analyze(task.id)
        assertTrue("a task suggests nothing", suggestions().isEmpty())
        assertTrue(repository.reminders.all().isEmpty())
    }

    @Test
    fun tickedStepsAreNotSuggestedAndUndatedOnesHaveNoDay(): Unit = runBlocking {
        note("- [x] Buy the old thing\n- [ ] Buy the new thing")
        val only = suggestions().single()
        assertTrue(only.text, only.text.contains("new thing"))
        assertEquals(NO_DAY, only.value)
    }

    @Test
    fun searchFollowsEditsTrashRestoreMoveMergeAndDelete(): Unit = runBlocking {
        val folder = repository.library.insert(Folder(name = "Outer"))
        val inner = repository.library.insert(Folder(name = "Inner", parentId = folder))
        val item = note("saffron invoice")
        edit(item.id, "turmeric invoice")
        assertTrue(found("saffron").isEmpty())
        assertEquals(listOf(item.id), found("turmeric"))
        assertEquals(listOf(item.id), found("tumreric"))
        repository.modify(item.id) { it.copy(folderId = inner, userTags = Tags.store(listOf("Kitchen_1")), favorite = true) }
        assertEquals(listOf(item.id), repository.search("turmeric", folderId = folder).second.map { it.id })
        assertTrue(repository.search("turmeric", folderId = 999).second.isEmpty())
        assertEquals(listOf(item.id), found("tag:kitchen_1 is:favorite"))
        assertTrue("_ is not a wildcard", found("tag:kitchenx1").isEmpty())
        repository.modify(item.id) { it.copy(archivedAt = 1) }
        assertTrue(found("turmeric").isEmpty())
        assertEquals(listOf(item.id), found("turmeric is:archived"))
        repository.modify(item.id) { it.copy(archivedAt = null) }
        repository.trash(item.id, 1)
        assertTrue(found("turmeric").isEmpty())
        repository.restoreFromTrash(item.id)
        assertEquals(listOf(item.id), found("turmeric"))
        repository.modify(item.id) { it.copy(folderId = null) }
        val other = note("turmeric invoice")
        repository.modify(other.id) { it.copy(userTags = Tags.store(listOf("cardamom"))) }
        assertTrue(repository.merge(item.id, other.id, 2))
        assertEquals(listOf(item.id), found("cardamom"))
        repository.delete(item.id)
        assertTrue(found("cardamom").isEmpty())
        assertEquals(0, indexRows(library))
    }

    @Test
    fun mergingKeepsEverythingAndTheStricterPrivacy(): Unit = runBlocking {
        val keep = note("same words", Kind.TEXT)
        repository.modify(keep.id) { it.copy(privacy = Privacy.PUBLIC, userTags = Tags.store(listOf("a"))) }
        val other = note("same words", Kind.TEXT)
        val collection = repository.library.insert(ItemCollection(name = "Secret", isPrivate = true))
        repository.library.join(collection, other.id)
        val file = repository.attachments.write("attached".byteInputStream())
        repository.attach(other.id, file, "a.txt", "text/plain")
        repository.modify(other.id) { it.copy(userTags = Tags.store(listOf("b")), favorite = true) }
        assertEquals(listOf(listOf(keep.id, other.id)), repository.duplicates().map { group -> group.map { it.id } })
        repository.library.putDraft(other.id, "t", "typed", "t", "same words", 1)
        assertTrue("unsaved typing blocks the merge", !repository.merge(keep.id, other.id, 1))
        repository.library.dropDraft(other.id)
        assertTrue(repository.merge(keep.id, other.id, 2))
        val merged = repository.items.get(keep.id)!!
        assertNull(repository.items.get(other.id))
        assertEquals(Privacy.PRIVATE, merged.privacy)
        assertEquals(listOf("a", "b"), Tags.list(merged.userTags))
        assertTrue(merged.favorite)
        assertEquals(1, repository.library.attachments(keep.id).size)
        assertTrue(repository.attachments.exists(file.name))
    }

    @Test
    fun tasksWithDifferentDatesAreNotDuplicatesAndWeekendsGoToMonday(): Unit = runBlocking {
        suspend fun task(due: LocalDate, repeat: Recurrence = Recurrence.NONE) = repository.insert(
            Item(kind = Kind.TASK, title = "Bill", body = "Bill", createdAt = 1, dueDay = due.toEpochDay(), recurrence = repeat),
        )
        // 9 January 2027 is a Saturday.
        val saturday = LocalDate.of(2027, 1, 9)
        val first = task(saturday, Recurrence.WEEKDAYS)
        val second = task(saturday.plusDays(30))
        assertTrue(repository.duplicates().isEmpty())
        assertTrue(!repository.merge(first.id, second.id, 1))
        repository.setDone(first.id, true, 2, saturday)
        assertEquals(saturday.plusDays(2).toEpochDay(), repository.items.get(first.id)!!.dueDay)
    }

    @Test
    fun anAttachedFileIsNotDatedByItsNote(): Unit = runBlocking {
        val item = note("holder")
        repository.attach(item.id, repository.attachments.write("Pay tomorrow".byteInputStream()), "flyer.txt", "text/plain")
        pipeline.analyze(item.id)
        assertTrue(facts(item.id, FactType.DATE).isEmpty())
        assertEquals(listOf(NO_DAY), facts(item.id, FactType.ACTION).map { it.value })
    }

    @Test
    fun editingAroundAReadFileDoesNotReadItAgain(): Unit = runBlocking {
        val file = repository.attachments.write("not an image".byteInputStream())
        val item = repository.insert(
            Item(
                kind = Kind.IMAGE, title = "scan", attachment = file.name, createdAt = 1, extractedText = "",
                analysisStatus = AnalysisStatus.LOCAL_COMPLETE, analysisNote = "No text found in the image.",
                analyzedRevision = 1, extractorVersion = 2,
            ),
        )
        repository.edit(item.id, 2) { it.copy(body = "typed beside it") }
        val edited = repository.items.get(item.id)!!
        assertEquals("No text found in the image.", edited.analysisNote)
        assertTrue(item.id !in repository.items.needingAnalysis())
    }

    @Test
    fun aDamagedIndexIsRebuilt(): Unit = runBlocking {
        val item = note("findable words")
        repository.items.clearIndex()
        assertTrue(found("findable").isEmpty())
        repository.repairIndexIfDamaged()
        assertEquals(listOf(item.id), found("findable"))
    }

    @Test
    fun interruptedAttachmentsAreReadAgainAndACrasherStops(): Unit = runBlocking {
        val item = note("holder")
        suspend fun add(text: String, attempts: Int) = repository.attach(
            item.id, repository.attachments.write(text.byteInputStream()), "$text.txt", "text/plain",
        )!!.also { repository.library.update(it.copy(status = AnalysisStatus.RUNNING, attempts = attempts)) }
        val once = add("interrupted pineapple", 1)
        val twice = add("poisonous", 2)
        assertTrue(item.id in repository.items.needingAnalysis())
        pipeline.analyze(item.id)
        assertEquals(AnalysisStatus.LOCAL_COMPLETE, repository.library.attachment(once.id)!!.status)
        assertEquals(AnalysisStatus.FAILED, repository.library.attachment(twice.id)!!.status)
        assertEquals(listOf(item.id), found("pineapple"))
        assertTrue(item.id !in repository.items.needingAnalysis())
        // Retrying by hand clears the count.
        repository.requestReading(item.id)
        pipeline.analyze(item.id)
        assertEquals(AnalysisStatus.LOCAL_COMPLETE, repository.library.attachment(twice.id)!!.status)
    }

    @Test
    fun aRepeatingTaskMovesOnAndKeepsItsHistory(): Unit = runBlocking {
        val today = LocalDate.of(2027, 3, 10)
        val task = repository.insert(
            Item(
                kind = Kind.TASK, title = "Rent", body = "Rent", createdAt = 1,
                dueDay = LocalDate.of(2027, 1, 31).toEpochDay(), recurrence = Recurrence.MONTHLY,
            ),
        )
        repository.setDone(task.id, true, 2, today)
        val moved = repository.items.get(task.id)!!
        assertNull(moved.completedAt)
        assertEquals("overdue periods are skipped and month ends hold", LocalDate.of(2027, 3, 31).toEpochDay(), moved.dueDay)
        val history = repository.items.all().single { it.id != task.id }
        assertNotNull(history.completedAt)
        assertEquals(LocalDate.of(2027, 1, 31).toEpochDay(), history.dueDay)
    }

    @Test
    fun backupKeepsDecisionsTagsAndRepeats(): Unit = runBlocking {
        val item = note("Pay the fee of ₹500 by 2027-01-05.")
        repository.decide(facts(item.id, FactType.AMOUNT).single().id, FactState.CORRECTED) { it.copy(value = 75_000) }
        repository.modify(item.id) { it.copy(userTags = Tags.store(listOf("bills")), favorite = true) }
        val archive = ByteArrayOutputStream()
        Backup(repository, iterations = 1).export(archive, "synthetic passphrase".toCharArray())
        TestLibrary().use { other ->
            Backup(other.repository, iterations = 1).restore(ByteArrayInputStream(archive.toByteArray()), "synthetic passphrase".toCharArray())
            val restored = other.repository.items.all().single()
            AnalysisPipeline(other.repository, ContentExtractor(other.repository.attachments, Ocr(targetContext))).analyze(restored.id)
            assertEquals(listOf(75_000L), other.repository.items.facts(restored.id).filter { it.type == FactType.AMOUNT }.map { it.value })
            assertEquals(listOf("bills"), Tags.list(restored.userTags))
            assertTrue(restored.favorite)
        }
    }

    @Test
    fun turningOnTheLockRedactsAlertsAlreadyShowing(): Unit = runBlocking {
        app.ready.await()
        allowNotifications()
        val item = app.repository.insert(Item(kind = Kind.TASK, title = "Synthetic", createdAt = System.currentTimeMillis()))
        val manager = targetContext.getSystemService(NotificationManager::class.java)
        try {
            val reminder = app.reminders.create(item.id, "secret words", LocalDateTime.now().plusHours(1), Recurrence.NONE)!!
            app.reminders.snoozeUntil(reminder.id, System.currentTimeMillis() + 2_000)
            fun text() = manager.activeNotifications.find { it.id == reminder.id.toInt() }
                ?.notification?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
            eventually(90_000) { text() == "secret words" }
            eventually { app.repository.reminders.get(reminder.id)!!.deliveredAt != null }
            app.lock.set(true, 0)
            eventually { text() == targetContext.getString(R.string.reminder_locked) }
        } finally {
            app.lock.set(false)
            app.reminders.deleteItem(item.id) {
                app.repository.delete(item.id)
                true
            }
        }
    }

    @Test
    fun theBriefingCountsWhatIsDue(): Unit = runBlocking {
        val today = LocalDate.of(2027, 3, 10)
        suspend fun task(due: LocalDate, done: Long? = null) = repository.insert(
            Item(kind = Kind.TASK, title = "t", createdAt = 1, dueDay = due.toEpochDay(), completedAt = done),
        )
        task(today.minusDays(1))
        task(today)
        task(today, done = 1)
        task(today.plusDays(1))
        note("Collect the synthetic parcel")
        assertEquals(BriefingCounts(1, 1, 0, 1), Briefing.counts(library.db, today))
    }

    @Test
    fun theBriefingPostsOnceADayOutsideQuietHoursAndHidesTitlesWhileLocked(): Unit = runBlocking {
        app.ready.await()
        allowNotifications()
        val manager = targetContext.getSystemService(NotificationManager::class.java)
        fun prefs(name: String) = targetContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        fun reset() {
            app.lock.set(false)
            prefs("resurfacing").edit().clear().commit()
            Briefing.set(targetContext, false)
            prefs("briefing").edit().clear().commit()
            manager.cancel(-1)
        }
        fun posted() = manager.activeNotifications.find { it.id == -1 }?.notification
        fun text() = posted()?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        reset()
        try {
            ResurfacingPrefs(targetContext).on = true
            Briefing.set(targetContext, true)
            for (name in listOf("one", "two")) {
                repository.insert(Item(kind = Kind.NOTE, title = "Synthetic forgotten $name", createdAt = 1))
            }
            val day = LocalDate.of(2031, 3, 10)
            repository.insert(Item(kind = Kind.TASK, title = "t", createdAt = 1, dueDay = day.toEpochDay()))
            suspend fun deliver(at: LocalDateTime) = Briefing.deliver(targetContext, library.db, at)
            suspend fun shownSoFar() = repository.knowledge.resurfaced().size

            deliver(day.atTime(6, 0))
            assertNull("quiet hours", posted())
            assertEquals(0, shownSoFar())

            // Quiet hours did not use up the day.
            deliver(day.atTime(9, 0))
            eventually { posted() != null }
            assertTrue(text()!!, "1 due today" in text()!! && "Synthetic forgotten" in text()!!)
            assertEquals(1, posted()!!.actions.size)

            manager.cancel(-1)
            eventually { posted() == null }
            deliver(day.atTime(15, 0))
            assertEquals(1, shownSoFar())
            assertNull("once a day", posted())

            app.lock.set(true, 0)
            deliver(day.plusDays(1).atTime(9, 0))
            eventually { posted() != null }
            assertTrue(text()!!, "1 to look at again" in text()!! && "Synthetic" !in text()!!)
            assertTrue(posted()!!.actions.isNullOrEmpty())
        } finally {
            reset()
        }
    }

    private fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(targetContext.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= 31) shell("appops set ${targetContext.packageName} SCHEDULE_EXACT_ALARM allow")
    }
}
