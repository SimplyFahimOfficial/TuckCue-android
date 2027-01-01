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
}
