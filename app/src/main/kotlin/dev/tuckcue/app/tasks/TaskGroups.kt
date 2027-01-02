package dev.tuckcue.app.tasks

import dev.tuckcue.app.storage.Item
import dev.tuckcue.app.storage.FactType
import dev.tuckcue.app.storage.FactState
import dev.tuckcue.app.storage.Fact
import dev.tuckcue.app.storage.Listed

/** How the task list is divided. Due dates are whole days, so this needs no time zone beyond "today". */
object TaskGroups {
    enum class Group(val label: String) {
        OVERDUE("Overdue"), TODAY("Today"), UPCOMING("Upcoming"), UNDATED("No date"), DONE("Completed")
    }

    /** Not started yet. A start day is never after the due day, so such a task is not due or overdue either. */
    fun waiting(task: Listed, today: Long) = task.startDay.let { it != null && it > today }

    fun of(task: Listed, today: Long): Group = when {
        task.completedAt != null -> Group.DONE
        waiting(task, today) -> Group.UPCOMING
        task.dueDay == null -> Group.UNDATED
        task.dueDay!! < today -> Group.OVERDUE
        task.dueDay == today -> Group.TODAY
        else -> Group.UPCOMING
    }

    /** Non-empty groups in display order; the order within a group is the caller's. */
    fun <T : Listed> group(tasks: List<T>, today: Long): List<Pair<Group, List<T>>> {
        val byGroup = tasks.groupBy { of(it, today) }
        return Group.entries.mapNotNull { group -> byGroup[group]?.let { group to it } }
    }
}

private val WORD_BREAK = Regex("[^\\p{L}\\p{M}\\p{N}]+")

private fun words(text: String) = text.lowercase().split(WORD_BREAK).filterTo(HashSet()) { it.isNotEmpty() }

/**
 * Open tasks made from a note whose wording the note no longer has, each with the new suggestion that
 * shares the most words with it, at least half of the task's.
 */
fun changedTasks(tasks: List<Item>, facts: List<Fact>): List<Pair<Item, Fact>> {
    val actions = facts.filter { it.type == FactType.ACTION }
    val open = actions.filterTo(ArrayList()) { it.state == FactState.FOUND }
    return tasks.filter { task -> actions.none { it.text.trim() == task.body } }.mapNotNull { task ->
        val old = words(task.body)
        val best = open.maxByOrNull { words(it.text).count(old::contains) } ?: return@mapNotNull null
        if (words(best.text).count(old::contains) * 2 < old.size) return@mapNotNull null
        open.remove(best)
        task to best
    }
}
