package dev.tuckcue.app

import dev.tuckcue.app.security.AppLock
import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.Kind
import dev.tuckcue.app.storage.Merge
import dev.tuckcue.app.storage.ReadableExport
import dev.tuckcue.app.tasks.TaskGroups
import dev.tuckcue.app.ui.Markdown
import dev.tuckcue.app.ui.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryLogicTest {
    @Test
    fun mergeKeepsTheOnlyChangeAndRefusesTwo() {
        assertEquals("theirs", Merge.field("base", "base", "theirs"))
        assertEquals("mine", Merge.field("base", "mine", "base"))
        assertEquals("same", Merge.field("base", "same", "same"))
        assertNull(Merge.field("base", "mine", "theirs"))
    }

    @Test
    fun markdownBlocksAndCheckboxToggle() {
        val body = "## Trip\n\n- [ ] tickets\n- [x] hotel\n- map\n1. go\nplain - not a bullet"
        val blocks = Markdown.parse(body)
        assertEquals(Markdown.Block.Heading(2, "Trip"), blocks[0])
        assertEquals(Markdown.Block.Check(2, false, "tickets"), blocks[1])
        assertEquals(Markdown.Block.Check(3, true, "hotel"), blocks[2])
        assertEquals(Markdown.Block.Bullet("•", "map"), blocks[3])
        assertEquals(Markdown.Block.Bullet("1.", "go"), blocks[4])
        assertEquals(Markdown.Block.Paragraph("plain - not a bullet"), blocks[5])
        val ticked = Markdown.toggle(body, 2)
        assertTrue("- [x] tickets" in ticked)
        assertEquals(body, Markdown.toggle(ticked, 2))
        assertEquals("a line without a box is left alone", body, Markdown.toggle(body, 0))
    }

    @Test
    fun finishedChecklistLinesAreNotSuggestedAndMarkersAreDropped() {
        assertEquals("Trip\nbuy film\ncall", Markdown.openText("## Trip\n- [x] book tickets\n- [ ] buy film\n- call"))
    }

    private fun Markdown.Change.on(text: String) = text.replaceRange(from, to, this.text)

    @Test
    fun formattingButtonsAddReplaceAndRemoveMarkers() {
        assertEquals("one\n- two", Markdown.prefixLine("one\ntwo", 5, "- ").on("one\ntwo"))
        assertEquals("- [ ] two", Markdown.prefixLine("- two", 3, "- [ ] ").on("- two"))
        assertEquals("two", Markdown.prefixLine("## two", 4, "## ").on("## two"))
        assertEquals("- ", Markdown.prefixLine("", 0, "- ").on(""))
        assertEquals("a **b** c", Markdown.wrap("a b c", 2, 3, "**").on("a b c"))
        assertEquals(2, Markdown.wrap("", 0, 0, "**").selectionStart)
    }

    @Test
    fun tasksAreGroupedByDueDay() {
        fun task(due: Long?, done: Long? = null) = Item(kind = Kind.TASK, title = "t", createdAt = 1, dueDay = due, completedAt = done)
        val groups = TaskGroups.group(listOf(task(null), task(11), task(10), task(9), task(9, done = 1)), today = 10)
        assertEquals(TaskGroups.Group.entries.toList(), groups.map { it.first })
    }

    @Test
    fun appLockWaitsForTheGracePeriod() {
        assertFalse("never left", AppLock.expired(null, 1_000, 0))
        assertFalse(AppLock.expired(1_000, 1_999, 1_000))
        assertTrue(AppLock.expired(1_000, 2_000, 1_000))
        assertTrue("at once", AppLock.expired(1_000, 1_000, 0))
    }

    @Test
    fun exportNamesCannotEscapeTheirFolder() {
        assertEquals("_.._etc_passwd", ReadableExport.safeName("/../etc/passwd").let { it.replace("_.._", "_.._") })
        assertFalse('/' in ReadableExport.safeName("a/b\\c\u0000d"))
        assertEquals("item", ReadableExport.safeName("..."))
        assertEquals("किताब", ReadableExport.safeName("किताब"))
    }

    @Test
    fun routesRoundTrip() {
        assertEquals(7L, Route.id(Route.item(7), Route.ITEM))
        assertNull(Route.id(Route.HOME, Route.ITEM))
    }
}
