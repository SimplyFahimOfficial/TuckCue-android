package dev.tuckcue.app.tasks

import dev.tuckcue.app.storage.Item

/** How the task list is divided. Due dates are whole days, so this needs no time zone beyond "today". */
object TaskGroups {
    enum class Group(val label: String) {
        OVERDUE("Overdue"), TODAY("Today"), UPCOMING("Upcoming"), UNDATED("No date"), DONE("Completed")
    }

    fun of(task: Item, today: Long): Group = when {
        task.completedAt != null -> Group.DONE
        task.dueDay == null -> Group.UNDATED
        task.dueDay < today -> Group.OVERDUE
        task.dueDay == today -> Group.TODAY
        else -> Group.UPCOMING
    }

    /** Non-empty groups in display order; the order within a group is the caller's. */
    fun group(tasks: List<Item>, today: Long): List<Pair<Group, List<Item>>> {
        val byGroup = tasks.groupBy { of(it, today) }
        return Group.entries.mapNotNull { group -> byGroup[group]?.let { group to it } }
    }
}
