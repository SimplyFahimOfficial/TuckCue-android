package dev.tuckcue.app.tasks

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
