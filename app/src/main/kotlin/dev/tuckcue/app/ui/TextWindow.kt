package dev.tuckcue.app.ui

/**
 * Long extracted text is shown a window at a time, so a large document never becomes one huge text
 * node. A search opens the window at the first match, with some context before it.
 */
object TextWindow {
    const val SIZE = 4_000
    private const val CONTEXT = 300

    /** Start of the window to show first: at the earliest match of any term, or the beginning. */
    fun initialStart(text: String, terms: List<String>): Int {
        val match = terms.filter { it.isNotBlank() }.mapNotNull { term ->
            text.indexOf(term, ignoreCase = true).takeIf { it >= 0 }
        }.minOrNull() ?: return 0
        return clamp(text, match - CONTEXT)
    }

    fun clamp(text: String, start: Int) = start.coerceIn(0, maxOf(0, text.length - 1))

    fun end(text: String, start: Int) = minOf(text.length, start + SIZE)
}
