package dev.tuckcue.app

import dev.tuckcue.app.sources.BookmarkParser
import dev.tuckcue.app.sources.LinkTables
import dev.tuckcue.app.sources.Mapping
import dev.tuckcue.app.sources.TableProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkTablesTest {
    private fun read(text: String, json: Boolean = false) =
        (if (json) LinkTables.json(text) else LinkTables.csv(text)).let { LinkTables.read(it, LinkTables.guess(it)) }

    @Test
    fun csvWithQuotesHeadingsAndFolders() {
        val table = LinkTables.csv(
            "\uFEFFName,URL,Folder,Tags\r\n\"Rice, \"\"lemon\"\"\",https://example.com/rice,Food/South,\"quick; dinner\"\r\n" +
                "\"Two\nlines\",https://example.com/two,,\r\n",
        )
        assertEquals(listOf("Name", "URL", "Folder", "Tags"), table.columns)
        assertEquals(Mapping(url = 1, title = 0, folder = 2, tags = 3), LinkTables.guess(table))
        val parsed = LinkTables.read(table, LinkTables.guess(table))
        assertEquals("Rice, \"lemon\"", parsed.candidates[0].title)
        assertEquals(listOf("Food", "South"), parsed.candidates[0].folder)
        assertEquals(listOf("quick", "dinner"), parsed.candidates[0].tags)
        assertEquals("Two lines", parsed.candidates[1].title)
    }

    @Test
    fun otherDelimitersAndNoHeading() {
        val parsed = read("https://example.com/a;First\nhttps://example.com/b;Second")
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), parsed.candidates.map { it.url })
        assertEquals(listOf("url", "title"), LinkTables.csv("url\ttitle\nhttps://example.com/a\tA").columns)
    }

    @Test
    fun rowsThatCannotBeImportedAreReportedWithTheirPlace() {
        val parsed = read(
            "title,url\na,javascript:alert(1)\n\nb,file:///etc/passwd\nc,\nd,content://x/y\ne,https://\nf,https://example.com/ok\ng," +
                "https://example.com/" + "x".repeat(5_000),
        )
        assertEquals(listOf("https://example.com/ok"), parsed.candidates.map { it.url })
        assertEquals(listOf(2, 4, 5, 6, 7, 9), parsed.problems.map { it.row })
        assertEquals("No link in this row.", parsed.problems[2].reason)
        assertEquals(6, parsed.skipped)
        assertTrue(parsed.problems.all { it.value.length <= 200 })
    }

    @Test
    fun hostileCsvStaysBounded() {
        assertThrows(TableProblem::class.java) { LinkTables.csv("url\n\"https://example.com/never closed") }
        assertThrows(TableProblem::class.java) { LinkTables.csv("\n\n  \n") }
        val wide = LinkTables.csv(",".repeat(10_000) + "\n" + "a,".repeat(10_000))
        assertEquals(LinkTables.MAX_COLUMNS, wide.columns.size)
        val huge = LinkTables.csv("url\n" + "y".repeat(1_000_000))
        assertEquals(LinkTables.MAX_CELL + 1, huge.rows.single().cells.single().length)
        val many = LinkTables.csv("url\n" + (1..BookmarkParser.MAX_LINKS + 50).joinToString("\n") { "https://example.com/$it" })
        assertEquals(BookmarkParser.MAX_LINKS, many.rows.size)
        assertTrue(many.truncated)
        // A stray quote inside a value does not swallow the rest of the file.
        assertEquals(2, read("title,url\n5\" pipe,https://example.com/a\nb,https://example.com/b").candidates.size)
    }

    @Test
    fun jsonArraysObjectsAndPlainLinks() {
        val parsed = read(
            """{"version":2,"links":[{"href":"https://example.com/a","name":"A","tags":["x","y",null],"extra":{"deep":1}},
               {"name":"no link"}, "https://example.com/b", 7, null]}""",
            json = true,
        )
        assertEquals(listOf("https://example.com/a"), parsed.candidates.map { it.url })
        assertEquals(listOf("x", "y"), parsed.candidates.single().tags)
        assertEquals(listOf(2, 3, 4, 5), parsed.problems.map { it.row })
        val plain = read("""["https://example.com/a","https://example.com/b"]""", json = true)
        assertEquals(2, plain.candidates.size)
    }

    @Test
    fun hostileJsonIsRefusedNotCrashedOn() {
        for (text in listOf("[".repeat(200_000), "{\"a\":".repeat(100_000), "[{\"url\":", "42", "{}", "[]", "", "[1,]x")) {
            assertThrows(text.take(20), TableProblem::class.java) { LinkTables.json(text) }
        }
        // Brackets inside a string are not nesting.
        val brackets = "[".repeat(100)
        assertEquals(1, LinkTables.json("""[{"url":"https://example.com/","title":"$brackets"}]""").rows.size)
        val many = LinkTables.json((1..BookmarkParser.MAX_LINKS + 1).joinToString(",", "[", "]") { "\"https://example.com/$it\"" })
        assertEquals(BookmarkParser.MAX_LINKS, many.rows.size)
        assertTrue(many.truncated)
    }
}
