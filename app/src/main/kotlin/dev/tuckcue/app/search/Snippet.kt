package dev.tuckcue.app.search

/** A short piece of an item's text around a match, with the ranges to highlight. */
data class Snippet(val text: String, val highlights: List<IntRange>) {
    companion object {
        private const val BEFORE = 40
        private const val LENGTH = 140

        /** Where [terms] start a word in [text]. The same prefix and whole-word rules the index uses. */
        fun matches(text: String, terms: List<String>): List<IntRange> {
            val (keys, words) = terms.filter { it.isNotEmpty() }.partition { it[0] == Multilingual.MARK }
            val literal = words.flatMap { typed ->
                val term = typed.removeSuffix(Multilingual.EXACT.toString())
                val whole = term != typed
                generateSequence(text.indexOf(term, ignoreCase = true).takeIf { it >= 0 }) { from ->
                    text.indexOf(term, from + 1, ignoreCase = true).takeIf { it >= 0 }
                }.filter { (it == 0 || !isWord(text[it - 1])) && (!whole || it + term.length >= text.length || !isWord(text[it + term.length])) }
                    .take(20).map { it until it + term.length }.toList()
            }
            // A match by sound is looked for only when nothing was typed the way it is written.
            if (literal.isNotEmpty() || keys.isEmpty()) return literal.sortedBy { it.first }
            return Multilingual.INDIC.findAll(text)
                .filter { word -> keys.any { Multilingual.sounds(word.value, it.substring(1)) } }
                .take(20).map { it.range }.toList()
        }

        private fun isWord(c: Char) = c.isLetterOrDigit() ||
            Character.getType(c).toByte().let { it == Character.NON_SPACING_MARK || it == Character.COMBINING_SPACING_MARK }

        /** From the first of [sources] that holds a match; null if the match cannot be shown. */
        fun of(sources: List<String>, terms: List<String>): Snippet? = sources.firstNotNullOfOrNull { source ->
            val first = matches(source, terms).firstOrNull() ?: return@firstNotNullOfOrNull null
            var start = maxOf(0, first.first - BEFORE)
            var end = minOf(source.length, start + LENGTH)
            // Never split a surrogate pair.
            if (start > 0 && source[start].isLowSurrogate()) start--
            if (end < source.length && source[end].isLowSurrogate()) end--
            val cut = (if (start > 0) "…" else "") + source.substring(start, end).replace('\n', ' ') +
                (if (end < source.length) "…" else "")
            Snippet(cut, matches(cut.removePrefix("…"), terms).map { if (start > 0) it.first + 1..it.last + 1 else it })
        }
    }
}
