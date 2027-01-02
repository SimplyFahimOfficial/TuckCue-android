package dev.tuckcue.app.search

/** A short piece of an item's text around a match, with the ranges to highlight. */
data class Snippet(val text: String, val highlights: List<IntRange>) {
    /** [terms] compiled once: one pass over a text looks for all of them, however many there are. */
    class Finder(terms: List<String>) {
        private val keys: List<String>
        private val pattern: java.util.regex.Pattern?

        init {
            val (sounds, words) = terms.filter { it.isNotEmpty() }.partition { it[0] == Multilingual.MARK }
            keys = sounds.map { it.substring(1) }
            // The same prefix and whole-word rules the index uses, the longest first.
            val choices = words.distinct().sortedByDescending { it.length }.joinToString("|") {
                val word = it.removeSuffix(Multilingual.EXACT.toString())
                Regex.escape(word) + if (word != it) "(?!$WORD)" else ""
            }
            pattern = choices.takeIf { it.isNotEmpty() }?.let { Regex("(?<!$WORD)(?:$it)", RegexOption.IGNORE_CASE).toPattern() }
        }

        /** Matches in reading order, found as they are asked for. */
        fun ranges(text: String): Sequence<IntRange> {
            // shortcut: a match past this is not shown, keep the place of each match in the index if that matters.
            val end = minOf(text.length, SCANNED)
            val literal = pattern?.matcher(text)?.region(0, end)?.useTransparentBounds(true)
            // A match by sound is looked for only when nothing was typed the way it is written.
            if (literal != null && literal.find()) {
                return generateSequence(literal.start() until literal.end()) { if (literal.find()) literal.start() until literal.end() else null }
            }
            if (keys.isEmpty()) return emptySequence()
            return Multilingual.INDIC.findAll(text).takeWhile { it.range.first < end }
                .filter { word -> Multilingual.key(word.value).let { sound -> keys.any { if (it.length <= 3) sound == it else sound.startsWith(it) } } }
                .map { it.range }
        }

        /** From the first of [sources] that holds a match; null if the match cannot be shown. */
        fun snippet(sources: List<String>): Snippet? = sources.firstNotNullOfOrNull { source ->
            val first = ranges(source).firstOrNull() ?: return@firstNotNullOfOrNull null
            var start = maxOf(0, first.first - BEFORE)
            var end = minOf(source.length, start + LENGTH)
            // Never split a surrogate pair.
            if (start > 0 && source[start].isLowSurrogate()) start--
            if (end < source.length && source[end].isLowSurrogate()) end--
            val cut = (if (start > 0) "…" else "") + source.substring(start, end).replace('\n', ' ') +
                (if (end < source.length) "…" else "")
            Snippet(cut, ranges(cut.removePrefix("…")).map { if (start > 0) it.first + 1..it.last + 1 else it }.take(SHOWN).toList())
        }
    }

    companion object {
        private const val BEFORE = 40
        private const val LENGTH = 140
        private const val SCANNED = 100_000
        private const val SHOWN = 20
        private const val WORD = "[\\p{L}\\p{M}\\p{N}]"

        /** Where [terms] start a word in [text]. */
        fun matches(text: String, terms: List<String>): List<IntRange> = Finder(terms).ranges(text).take(SHOWN).toList()

        fun of(sources: List<String>, terms: List<String>): Snippet? = Finder(terms).snippet(sources)
    }
}
