package dev.tuckcue.app.ui

/** The small Markdown subset notes use. The body stays plain text, so search and export read it as is. */
object Markdown {

    sealed interface Block {
        data class Heading(val level: Int, val text: String) : Block
        data class Bullet(val marker: String, val text: String) : Block
        data class Check(val line: Int, val done: Boolean, val text: String) : Block
        data class Paragraph(val text: String) : Block
    }

    private val heading = Regex("^(#{1,3}) +(.*)$")
    private val check = Regex("^\\s*[-*] \\[([ xX])] ?(.*)$")
    private val bullet = Regex("^\\s*[-*] +(.*)$")
    private val numbered = Regex("^\\s*(\\d{1,3}[.)]) +(.*)$")

    fun parse(body: String): List<Block> = body.lines().mapIndexedNotNull { index, line ->
        heading.find(line)?.let { return@mapIndexedNotNull Block.Heading(it.groupValues[1].length, it.groupValues[2]) }
        check.find(line)?.let { return@mapIndexedNotNull Block.Check(index, it.groupValues[1] != " ", it.groupValues[2]) }
        bullet.find(line)?.let { return@mapIndexedNotNull Block.Bullet("•", it.groupValues[1]) }
        numbered.find(line)?.let { return@mapIndexedNotNull Block.Bullet(it.groupValues[1], it.groupValues[2]) }
        line.takeIf { it.isNotBlank() }?.let { Block.Paragraph(it) }
    }

    /** The body as sentences, for finding actions: markers removed and ticked boxes left out. */
    fun openText(body: String): String = parse(body).mapNotNull {
        when (it) {
            is Block.Heading -> it.text
            is Block.Bullet -> it.text
            is Block.Check -> it.text.takeUnless { _ -> it.done }
            is Block.Paragraph -> it.text
        }
    }.joinToString("\n")

    /** Ticks or unticks the checkbox on [line]. */
    fun toggle(body: String, line: Int): String = body.lines().mapIndexed { index, text ->
        if (index != line || check.find(text) == null) {
            text
        } else {
            val box = text.indexOf('[')
            text.substring(0, box + 1) + (if (text[box + 1] == ' ') "x" else " ") + text.substring(box + 2)
        }
    }.joinToString("\n")

    /** A replacement for part of the text, and where the selection goes afterwards. */
    data class Change(val from: Int, val to: Int, val text: String, val selectionStart: Int, val selectionEnd: Int)

    private val prefix = Regex("^(#{1,3} +|[-*] \\[[ xX]] ?|[-*] +|\\d{1,3}[.)] +)")

    /** Adds [marker] to the start of the cursor's line, replacing another marker, or removes it. */
    fun prefixLine(text: String, cursor: Int, marker: String): Change {
        val start = text.lastIndexOf('\n', cursor - 1).let { if (cursor == 0) 0 else it + 1 }
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        val old = prefix.find(text.substring(start, end))?.value.orEmpty()
        val new = if (old == marker) "" else marker
        val moved = (cursor - old.length + new.length).coerceAtLeast(start + new.length)
        return Change(start, start + old.length, new, moved, moved)
    }

    /** Surrounds the selection with [mark]; with nothing selected the cursor lands between the marks. */
    fun wrap(text: String, start: Int, end: Int, mark: String): Change =
        Change(start, end, mark + text.substring(start, end) + mark, start + mark.length, end + mark.length)
}
