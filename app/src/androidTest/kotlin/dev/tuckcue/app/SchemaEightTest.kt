package dev.tuckcue.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tuckcue.app.storage.EntryFields
import dev.tuckcue.app.storage.EncryptedDatabase
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Recurrence
import dev.tuckcue.app.storage.Reminder
import dev.tuckcue.app.tasks.TaskGroups
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** Start days, blockers, custom fields, manual order, covers and the merge preview. */
@RunWith(AndroidJUnit4::class)
class SchemaEightTest {
    private val library = TestLibrary()
    private val repository get() = library.repository
    private val today = LocalDate.of(2027, 3, 10)
    private val day = today.toEpochDay()

    @After fun tearDown() = library.close()

    private suspend fun note(title: String, body: String = title, change: Item.() -> Item = { this }) =
        repository.insert(Item(kind = Kind.NOTE, title = title, body = body, createdAt = 1).change())

    private suspend fun task(title: String, change: Item.() -> Item = { this }) =
        repository.insert(Item(kind = Kind.TASK, title = title, body = title, createdAt = 1).change())

    private suspend fun blocked() = repository.items.observeTasks(50).first().filter { it.blocked }.map { it.title }

    private suspend fun found(text: String) = repository.search(text).second.map { it.id }

    private fun files() = library.attachmentDir.listFiles().orEmpty().map { it.name }.toSet()

    @Test
    fun aStartDayLeavesTheDueDayAndReminderAloneAndIsNeverAfterTheDueDay(): Unit = runBlocking {
        val task = task("later") { copy(dueDay = day) }
        repository.reminders.insert(Reminder(itemId = task.id, text = "t", startLocal = "2099-01-01T09:00", nextAt = 42))
        assertNull(repository.setStart(task.id, day))
        assertNotNull("after the due day", repository.setStart(task.id, day + 1))
        assertNotNull("before the start day", repository.setDue(task.id, day - 1))
        val stored = repository.items.get(task.id)!!
        assertEquals(day to day, stored.startDay to stored.dueDay)
        assertEquals(42L, repository.reminders.forItem(task.id).single().nextAt)
        val undated = task("undated")
        assertNull(repository.setStart(undated.id, day + 1))
        val listed = repository.items.observeTasks(50).first().single { it.id == undated.id }
        assertEquals(TaskGroups.Group.UPCOMING, TaskGroups.of(listed, day))
        assertEquals(TaskGroups.Group.UNDATED, TaskGroups.of(listed, day + 1))
    }

    @Test
    fun aRepeatingTasksStartDayMovesWithItsDueDay(): Unit = runBlocking {
        val task = task("weekly") { copy(startDay = day - 2, dueDay = day, recurrence = Recurrence.WEEKLY) }
        repository.setDone(task.id, true, now = 5, today = today)
        val next = repository.items.get(task.id)!!
        assertEquals(day + 5 to day + 7, next.startDay to next.dueDay)
    }

    @Test
    fun blockersRefuseCyclesAndCompletingOneUnblocks(): Unit = runBlocking {
        val paint = task("paint")
        val sand = task("sand")
        val buy = task("buy")
        assertNull(repository.block(paint.id, sand.id, 1))
        assertNull(repository.block(sand.id, buy.id, 1))
        assertNotNull("itself", repository.block(buy.id, buy.id, 1))
        assertNotNull("direct", repository.block(sand.id, paint.id, 1))
        assertNotNull("through another", repository.block(buy.id, paint.id, 1))
        assertNotNull("not a task", repository.block(buy.id, note("n").id, 1))
        assertEquals(setOf("paint", "sand"), blocked().toSet())

        repository.setDone(buy.id, true, now = 5)
        assertEquals(listOf("paint"), blocked())
        repository.setDone(buy.id, false, now = 6)
        assertEquals(setOf("paint", "sand"), blocked().toSet())

        repository.trash(sand.id, now = 7)
        assertTrue("a trashed blocker blocks nothing", "paint" !in blocked())
        repository.restoreFromTrash(sand.id)
        assertTrue("paint" in blocked())
        repository.delete(sand.id)
        assertEquals(emptyList<Any>(), repository.knowledge.dependencies())
    }

    @Test
    fun completingARepeatingBlockerFreesWhatWaitedOnIt(): Unit = runBlocking {
        val water = task("water plants") { copy(dueDay = day, recurrence = Recurrence.DAILY) }
        val repot = task("repot")
        repository.block(repot.id, water.id, 1)
        repository.setDone(water.id, true, now = 5, today = today)
        assertEquals(emptyList<String>(), blocked())
        assertNull("the next occurrence is still open", repository.items.get(water.id)!!.completedAt)
    }

    @Test
    fun customFieldsAreSearchableUntilRemoved(): Unit = runBlocking {
        val item = note("boiler")
        assertNotNull(repository.setCustom(item.id, "  ", "x"))
        assertNull(repository.setCustom(item.id, "Serial", "Zebrasynthetic 44"))
        assertEquals(listOf(item.id), found("zebrasynthetic"))
        assertEquals(listOf(item.id), found("serial"))
        val (query, results) = repository.search("zebrasynthetic")
        assertTrue("Serial" in repository.snippets(query, results).getValue(item.id).text)
        assertNull(repository.setCustom(item.id, "Serial", ""))
        assertEquals("", repository.items.get(item.id)!!.custom)
        assertEquals(emptyList<Long>(), found("zebrasynthetic"))
    }

    @Test
    fun theOwnersOrderHoldsAndNewMembersComeFirst(): Unit = runBlocking {
        val collection = repository.library.insert(ItemCollection(name = "trip"))
        suspend fun member(title: String, at: Long) =
            note(title) { copy(createdAt = at) }.also { repository.library.join(collection, it.id) }
        val one = member("one", 1)
        val two = member("two", 2)
        suspend fun listed() = repository.items.observeInCollection(collection, 50).first().map { it.title }
        assertEquals("newest first until arranged", listOf("two", "one"), listed())
        repository.reorder(collection, listOf(one.id, two.id))
        assertEquals(listOf("one", "two"), listed())
        member("three", 3)
        assertEquals(listOf("three", "one", "two"), listed())
    }

    @Test
    fun aCoverIsKeptWhileUsedAndGoesWithItsOwner(): Unit = runBlocking {
        val item = note("covered")
        val collection = repository.library.insert(ItemCollection(name = "c"))
        assertTrue(repository.setCover(item.id, "first".toByteArray()))
        val first = repository.items.get(item.id)!!.cover!!
        assertTrue(repository.setCover(item.id, "second".toByteArray()))
        val second = repository.items.get(item.id)!!.cover!!
        assertEquals("the replaced one is deleted", setOf(second), files())
        assertFalse(first == second)
        assertTrue(repository.setCollectionCover(collection, "third".toByteArray()))
        val third = repository.library.collection(collection)!!.cover!!
        assertEquals(1 to 1, repository.items.attachmentUses(second) to repository.items.attachmentUses(third))

        // What the startup cleanup runs.
        repository.attachments.deleteLeftovers(repository.items.attachmentNames().toSet(), Long.MAX_VALUE)
        assertEquals(setOf(second, third), files())

        repository.trash(item.id, 5)
        assertTrue("trash keeps it", second in files())
        repository.delete(item.id)
        repository.deleteCollection(collection)
        assertEquals(emptySet<String>(), files())
        assertFalse("nothing is stored for a deleted item", repository.setCover(item.id, "late".toByteArray()))
        assertEquals(emptySet<String>(), files())
    }

    private suspend fun everything(): Pair<Item, Item> {
        val keep = note("shopping", "milk") { copy(privacy = dev.tuckcue.app.storage.Privacy.PREVIEW) }
        val other = note("shopping", "milk") { copy(createdAt = 2, privacy = dev.tuckcue.app.storage.Privacy.PRIVATE) }
        val collection = repository.library.insert(ItemCollection(name = "week"))
        repository.library.join(collection, other.id)
        repository.reorder(collection, listOf(other.id))
        repository.reminders.insert(Reminder(itemId = other.id, text = "t", startLocal = "2099-01-01T09:00", nextAt = 1))
        repository.setCustom(keep.id, "shop", "corner")
        repository.setCustom(other.id, "aisle", "4")
        repository.setCover(keep.id, "kept cover".toByteArray())
        repository.setCover(other.id, "dropped cover".toByteArray())
        return repository.items.get(keep.id)!! to repository.items.get(other.id)!!
    }

    @Test
    fun thePreviewSaysWhatAMergeWillDoAndChangesNothing(): Unit = runBlocking {
        val (keep, other) = everything()
        val filesBefore = files()
        val preview = repository.previewMerge(listOf(keep.id, other.id), 9)
        assertNull(preview.refusal)
        assertTrue(preview.combined.toString(), "1 reminder added to the kept item" in preview.combined)
        assertTrue(preview.combined.toString(), "1 collection added to the kept item" in preview.combined)
        assertTrue(preview.combined.toString(), "1 custom field added to the kept item" in preview.combined)
        assertTrue(preview.combined.toString(), "It becomes private" in preview.combined)
        assertTrue(preview.lost.toString(), "1 cover picture" in preview.lost)
        assertEquals(listOf(keep, other), repository.items.all())
        assertEquals(other.id, repository.reminders.all().single().itemId)
        assertEquals(filesBefore, files())
        assertEquals(2, indexRows(library))

        assertNull(repository.merge(listOf(keep.id, other.id), 9))
        val kept = repository.items.all().single()
        assertEquals(mapOf("shop" to "corner", "aisle" to "4"), EntryFields.read(kept.custom))
        assertEquals(keep.cover, kept.cover)
        assertEquals(setOf(kept.cover), files())
        assertEquals("the place in the collection moves too", 1, repository.library.memberships().single().position)
    }

    @Test
    fun differingFieldValuesAndStartDaysAreRefusedWithTheReason(): Unit = runBlocking {
        val keep = note("same", "same")
        val other = note("same", "same")
        repository.setCustom(keep.id, "size", "1")
        repository.setCustom(other.id, "size", "2")
        assertTrue("custom field" in repository.previewMerge(listOf(keep.id, other.id), 1).refusal!!)
        assertTrue("custom field" in repository.merge(listOf(keep.id, other.id), 1)!!)
        val first = task("t") { copy(startDay = day) }
        val second = task("t")
        assertTrue("start dates" in repository.merge(listOf(first.id, second.id), 1)!!)
    }

    @Test
    fun aMergeThatWouldMakeTasksWaitOnThemselvesIsRefused(): Unit = runBlocking {
        val first = task("same")
        val second = task("same")
        val between = task("between")
        repository.block(first.id, between.id, 1)
        repository.block(between.id, second.id, 1)
        val reason = repository.merge(listOf(first.id, second.id), 2)
        assertTrue(reason, "waiting" in reason!!)
        assertEquals(3, repository.items.all().size)
        assertEquals(2, repository.knowledge.dependencies().size)
    }

    @Test
    fun aVersionSevenLibraryUpgradesWithItsData(): Unit = runBlocking {
        val name = "schema7-${System.nanoTime()}.db"
        val file = targetContext.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        val key = library.vault.secret("database", mayCreate = true)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = JSONObject(assets.open("dev.tuckcue.app.storage.TuckCueDatabase/7.json").bufferedReader().readText())
            .getJSONObject("database")
        EncryptedDatabase.driver(key).open(file.path).use { db ->
            fun run(sql: String) = db.prepare(sql).use { it.step() }
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                run(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) run(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) run(setup.getString(i))
            run(
                "INSERT INTO items (id, uuid, kind, title, titleEdited, body, sizeBytes, meta, extractedText, summary, tags, " +
                    "captureStatus, analysisStatus, analysisNote, privacy, revision, analyzedRevision, aiRevision, createdAt, updatedAt) " +
                    "VALUES (1,'u7','TASK','Old',0,'kept words',0,'','','','','SAVED','LOCAL_COMPLETE','','PRIVATE',1,1,0,5,5)",
            )
            run("INSERT INTO collections (id, uuid, name, isPrivate) VALUES (1,'c7','Kept',1)")
            run("INSERT INTO memberships (collectionId, itemId) VALUES (1,1)")
            run("PRAGMA user_version = 7")
        }
        val upgraded = EncryptedDatabase.open(targetContext, library.vault, name)
        val item = upgraded.items().get(1)!!
        assertEquals("kept words", item.body)
        assertEquals(Triple(null, "", null), Triple(item.startDay, item.custom, item.cover))
        assertNull(upgraded.library().collection(1)!!.cover)
        assertEquals(0, upgraded.library().memberships().single().position)
        assertEquals("Old", upgraded.items().observeTasks(5).first().single().title)
        upgraded.close()
        targetContext.deleteDatabase(name)
    }
}
