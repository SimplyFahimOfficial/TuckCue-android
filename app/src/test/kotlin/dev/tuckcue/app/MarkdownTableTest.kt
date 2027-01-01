package dev.tuckcue.app

import dev.tuckcue.app.ui.Markdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableTest {
    @Test
    fun aTableIsOneBlockAndLinesAfterItKeepTheirNumbers() {
        val body = "Prices\n| Item | Cost |\n|------|:----:|\n| Rice \\| lentils | 40 |\nShort |\n\n- [ ] buy"
        val blocks = Markdown.parse(body)
        val table = blocks[1] as Markdown.Block.Table
        assertEquals(listOf("Item", "Cost"), table.header)
        assertEquals(listOf(listOf("Rice | lentils", "40"), listOf("Short", "")), table.rows)
        assertEquals(Markdown.Block.Check(6, false, "buy"), blocks[2])
        assertTrue(Markdown.toggle(body, 6).endsWith("- [x] buy"))
    }

    @Test
    fun aChecklistRightAfterATableStaysAChecklist() {
        val blocks = Markdown.parse("| a | b |\n|---|---|\n| 1 | 2 |\n- [ ] this | that")
        assertEquals(1, (blocks[0] as Markdown.Block.Table).rows.size)
        assertEquals(Markdown.Block.Check(3, false, "this | that"), blocks[1])
    }

    @Test
    fun textThatOnlyLooksLikeATableStaysText() {
        for (body in listOf("a | b", "a | b\n---", "| a | b |\n|---|", "|a|\nnot dashes |", "---\n---", "a|".repeat(9) + "\n" + "-|".repeat(9))) {
            assertTrue(body, Markdown.parse(body).none { it is Markdown.Block.Table })
        }
    }

    /** Actions are read from the words as before, so a table does not change what is suggested. */
    @Test
    fun theTextForReadingActionsKeepsTheTableAsWritten() {
        val body = "| Task | When |\n| --- | --- |\n| Pay fee | Friday |"
        assertEquals(body, Markdown.openText(body))
    }
}
