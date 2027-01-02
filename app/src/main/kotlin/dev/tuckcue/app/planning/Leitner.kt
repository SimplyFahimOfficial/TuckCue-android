package dev.tuckcue.app.planning

import dev.tuckcue.app.storage.StudyCard

/** Leitner boxes: each "Good" waits longer before the card returns; "Again" starts it over, today. */
object Leitner {
    val DAYS = listOf(1L, 3L, 7L, 14L, 30L)

    fun review(card: StudyCard, good: Boolean, today: Long, now: Long): StudyCard {
        if (!good) return card.copy(box = 0, dueDay = today, reviewedAt = now)
        val box = card.box.coerceIn(0, DAYS.lastIndex)
        return card.copy(box = (box + 1).coerceAtMost(DAYS.lastIndex), dueDay = today + DAYS[box], reviewedAt = now)
    }

    /** When [card] would come back if answered this way, in words. */
    fun interval(card: StudyCard, good: Boolean, today: Long): String =
        when (val days = review(card, good, today, 0).dueDay - today) {
            0L -> "today"
            1L -> "tomorrow"
            else -> "in $days days"
        }
}
