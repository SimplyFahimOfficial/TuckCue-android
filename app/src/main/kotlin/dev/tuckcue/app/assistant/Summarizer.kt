package dev.tuckcue.app.assistant

/**
 * An extractive summary: sentences copied word for word from the text, chosen by how often their
 * words recur in it. Nothing is rewritten, so nothing can be invented.
 */
object Summarizer {
    private const val LIMIT = 60_000
    private const val LENGTH = 300

    fun summarize(text: String, count: Int): List<String> {
        val sentences = text.take(LIMIT)
            .split(Regex("(?i)(?<!\\b(?:rs|no|dr|mr|mrs)\\.)(?<=[.!?।॥])\\s+|\\n+"))
            .map { it.trim().trimStart('#', '-', '*', '>', ' ') }
            .filter { it.length >= 3 }
            .distinct()
        if (sentences.size <= count) return sentences.map(::cut)
        val words = sentences.map { sentence ->
            Regex("[\\p{L}\\p{M}\\p{N}]{3,}").findAll(sentence.lowercase()).map { it.value }.filter { it !in COMMON }.toList()
        }
        val frequency = words.flatten().groupingBy { it }.eachCount()
        return sentences.indices
            .sortedByDescending { i ->
                // The opening sentence usually says what the text is about.
                val opening = if (i == 0) 1.5 else 1.0
                opening * words[i].sumOf { frequency.getValue(it) } / (words[i].size + 4.0)
            }
            .take(count).sorted().map { cut(sentences[it]) }
    }

    private fun cut(sentence: String): String {
        if (sentence.length <= LENGTH) return sentence
        val end = if (Character.isHighSurrogate(sentence[LENGTH - 1])) LENGTH - 1 else LENGTH
        return sentence.substring(0, end) + "…"
    }

    private val COMMON = "the and for are but not you all was were with this that from have has had its their they will can our your"
        .split(' ').toSet()
}
