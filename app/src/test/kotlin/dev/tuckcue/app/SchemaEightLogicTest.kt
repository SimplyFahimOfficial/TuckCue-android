package dev.tuckcue.app

import dev.tuckcue.app.storage.Folder
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.ItemCollection
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.privateInBackup
import dev.tuckcue.app.tasks.Dependencies
import dev.tuckcue.app.tasks.TaskGroups
import dev.tuckcue.app.ui.moved
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaEightLogicTest {
    @Test
    fun aTaskWaitsThroughChainsButNotBackwards() {
        // 1 waits on 2, which waits on 3 and 4; 3 also waits on 4.
        val edges = listOf(1L to 2L, 2L to 3L, 2L to 4L, 3L to 4L)
        assertTrue(Dependencies.waitsFor(edges, 1, 2))
        assertTrue(Dependencies.waitsFor(edges, 1, 4))
        assertFalse(Dependencies.waitsFor(edges, 4, 1))
        assertFalse("nothing waits on itself", Dependencies.waitsFor(edges, 1, 1))
        assertTrue("a loop is seen and the walk ends", Dependencies.waitsFor(edges + (4L to 1L), 1, 1))
    }

    @Test
    fun aTaskIsNotDueBeforeItsStartDay() {
        fun task(start: Long?, due: Long?, done: Long? = null) =
            Item(kind = Kind.TASK, title = "t", createdAt = 1, startDay = start, dueDay = due, completedAt = done)
        val today = 10L
        assertEquals(TaskGroups.Group.UPCOMING, TaskGroups.of(task(start = 11, due = null), today))
        assertEquals(TaskGroups.Group.UPCOMING, TaskGroups.of(task(start = 11, due = 12), today))
        assertTrue(TaskGroups.waiting(task(start = 11, due = null), today))
        assertEquals(TaskGroups.Group.TODAY, TaskGroups.of(task(start = 10, due = 10), today))
        assertEquals(TaskGroups.Group.OVERDUE, TaskGroups.of(task(start = 8, due = 9), today))
        assertEquals(TaskGroups.Group.UNDATED, TaskGroups.of(task(start = 10, due = null), today))
        assertEquals(TaskGroups.Group.DONE, TaskGroups.of(task(start = 11, due = null, done = 1), today))
    }

    @Test
    fun arrangingMovesOneEntryAndStopsAtTheEnds() {
        val list = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), list.moved(1, -1))
        assertEquals(listOf("a", "c", "b"), list.moved(1, 1))
        assertEquals(list, list.moved(0, -1))
        assertEquals(list, list.moved(2, 1))
        assertEquals(list, list.moved(5, -1))
    }

    @Test
    fun protectionFromAFolderOrCollectionInTheBackupIsRecognised() {
        val folders = listOf(
            Folder(id = 1, name = "secret", isPrivate = true), Folder(id = 2, name = "inside", parentId = 1), Folder(id = 3, name = "open"),
            // A damaged backup with a loop must still end.
            Folder(id = 4, name = "a", parentId = 5), Folder(id = 5, name = "b", parentId = 4),
        )
        val collections = listOf(ItemCollection(id = 1, uuid = "p", name = "p", isPrivate = true), ItemCollection(id = 2, uuid = "o", name = "o"))
        fun private(folder: Long?, vararg of: String) = privateInBackup(folders, collections, of.map { "item" to it }, "item", folder)
        assertTrue(private(2))
        assertTrue(private(null, "o", "p"))
        assertFalse(private(3, "o"))
        assertFalse(private(4))
        assertFalse(private(null))
        assertFalse("another item's collection", privateInBackup(folders, collections, listOf("other" to "p"), "item", null))
    }

    /** What backup formats 1 to 5 wrote for an item has none of the new keys. */
    @Test
    fun anItemFromAnOlderBackupHasNoStartDayFieldsOrCover() {
        val item = Json.decodeFromString(Item.serializer(), """{"id":1,"uuid":"u","kind":"TASK","title":"t","createdAt":1,"dueDay":5}""")
        assertNull(item.startDay)
        assertEquals("", item.custom)
        assertNull(item.cover)
    }
}
