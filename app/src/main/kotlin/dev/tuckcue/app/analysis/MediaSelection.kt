package dev.tuckcue.app.analysis

/** A rectangle of a picture, as fractions of its width and height. */
data class Region(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && right - left >= MIN && bottom - top >= MIN) { "Bad region" }
    }

    override fun toString() = "$left,$top,$right,$bottom"

    companion object {
        /** Smaller than this is a tap, not a selection. */
        const val MIN = 0.02f

        fun parse(text: String): Region? = runCatching {
            val (l, t, r, b) = text.split(',').map(String::toFloat)
            Region(l, t, r, b)
        }.getOrNull()

        /** The rectangle between two corners, in any order, kept inside the picture. Null if too small. */
        fun between(x1: Float, y1: Float, x2: Float, y2: Float): Region? = runCatching {
            Region(
                minOf(x1, x2).coerceIn(0f, 1f), minOf(y1, y2).coerceIn(0f, 1f),
                maxOf(x1, x2).coerceIn(0f, 1f), maxOf(y1, y2).coerceIn(0f, 1f),
            )
        }.getOrNull()
    }
}

/** IMAGE and FRAME are pictures for vision; AUDIO is a whole recording; TRACK is the sound of a video. */
enum class Part { IMAGE, FRAME, AUDIO, TRACK }

/**
 * What of which file was chosen. [attachmentId] 0 is the item's own file. A long recording also has
 * the [ends] of its approved parts (see [AudioParts]) and how many are [done].
 */
data class Selection(
    val attachmentId: Long,
    val part: Part,
    val region: Region? = null,
    val atMs: Long? = null,
    val ends: List<Long> = emptyList(),
    val done: Int = 0,
) {
    fun encode() = listOfNotNull(
        "$attachmentId", part.name, atMs?.let { "t=$it" }, region?.let { "r=$it" },
        ends.takeIf { it.isNotEmpty() }?.let { "p=${it.joinToString(",")}" }, done.takeIf { it > 0 }?.let { "d=$it" },
    ).joinToString(";")

    companion object {
        fun parse(text: String): Selection? = runCatching {
            val parts = text.split(';')
            fun value(key: String) = parts.drop(2).find { it.startsWith("$key=") }?.substring(2)
            Selection(
                parts[0].toLong(), Part.valueOf(parts[1]),
                value("r")?.let { requireNotNull(Region.parse(it)) }, value("t")?.toLong(),
                value("p")?.split(',')?.map(String::toLong).orEmpty(), value("d")?.toInt() ?: 0,
            ).also { require(it.done == 0 || it.done < it.ends.size) }
        }.getOrNull()
    }
}
