package dev.tuckcue.app.analysis

import kotlin.math.ceil

/**
 * How a long recording is cut. Part i owns the time from ends[i-1] to ends[i] and is sent from
 * [OVERLAP_MS] earlier, so a word at the cut is heard whole by one of the two parts.
 */
object AudioParts {
    /** The longest stretch one part owns, which keeps a request short and a lost one cheap. */
    const val PART_MS = 600_000L
    const val OVERLAP_MS = 2_000L
    private const val TAIL_WORDS = 30

    fun start(ends: List<Long>, index: Int) = if (index == 0) 0L else ends[index - 1]

    /** Where the sound sent for part [index] begins. */
    fun from(ends: List<Long>, index: Int) = (start(ends, index) - OVERLAP_MS).coerceAtLeast(0)

    /** Seconds each part takes from the day's audio budget, overlap included. */
    fun seconds(provider: ProviderId, ends: List<Long>): List<Long> =
        ends.indices.map { MediaModels.billedSeconds(provider, ends[it] - from(ends, it)) }

    /** Fed every sound sample in order, cuts before a part would pass [maxBytes] or [partMs]. */
    class Planner(private val maxBytes: Long, private val partMs: Long = PART_MS) {
        private val ends = mutableListOf<Long>()
        private var start = 0L
        private var bytes = 0L
        private var owned = 0L
        private val recent = ArrayDeque<Pair<Long, Int>>()

        fun add(timeMs: Long, size: Int) {
            if (owned > 0 && (bytes + size > maxBytes || timeMs - start >= partMs)) {
                ends += timeMs
                start = timeMs
                owned = 0
                // The next part is sent with the overlap before it.
                bytes = recent.filter { it.first >= timeMs - OVERLAP_MS }.sumOf { it.second.toLong() }
            }
            bytes += size
            owned++
            recent.addLast(timeMs to size)
            while (recent.first().first < timeMs - OVERLAP_MS) recent.removeFirst()
        }

        fun ends(durationMs: Long): List<Long> = ends + maxOf(durationMs, (ends.lastOrNull() ?: 0) + 1)
    }

    /**
     * What one part adds to the transcript. [lines] are in the recording's time; [before] is the text
     * already kept up to [boundaryMs]. Lines heard only in the overlap are dropped, and a line running
     * across the cut loses the words the part before already gave. Untimed text is kept whole.
     */
    fun stitch(before: String, lines: List<SpokenLine>, boundaryMs: Long): List<SpokenLine> {
        if (boundaryMs <= 0) return lines
        val tail = words(before).takeLast(TAIL_WORDS).map(::plain)
        return lines.mapNotNull { line ->
            when {
                line.startMs >= boundaryMs -> line
                // Without a measured length nothing shows the words were only in the overlap.
                line.endMs <= line.startMs -> line.copy(startMs = boundaryMs, endMs = boundaryMs)
                line.endMs <= boundaryMs -> null
                else -> {
                    val said = words(line.text)
                    // Only words spoken before the cut can be repeats. Speech is uneven, so half as many again
                    // are allowed; beyond that the words are kept, as digits and choruses do repeat.
                    val share = (boundaryMs - line.startMs).toDouble() / (line.endMs - line.startMs)
                    val most = ceil(said.size * share * 1.5).toInt()
                    val repeated = (minOf(tail.size, said.size, most) downTo 1).firstOrNull { count ->
                        tail.takeLast(count) == said.take(count).map(::plain)
                    } ?: 0
                    val rest = said.drop(repeated).joinToString(" ")
                    if (rest.isEmpty()) null else line.copy(startMs = boundaryMs, text = rest)
                }
            }
        }
    }

    private fun words(text: String) = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** Case and punctuation differ between two hearings of the same words; vowel signs are kept. */
    private fun plain(word: String) = word.lowercase().filter {
        it.isLetterOrDigit() || Character.getType(it).toByte().let { t ->
            t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK
        }
    }
}
