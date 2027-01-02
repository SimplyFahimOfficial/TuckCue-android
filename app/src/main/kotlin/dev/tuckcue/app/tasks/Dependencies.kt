package dev.tuckcue.app.tasks

/** "Blocked by" as a graph; each edge is (waiting task, task it waits on). */
object Dependencies {
    /** Whether [from] waits on [target], directly or through others. */
    fun waitsFor(edges: List<Pair<Long, Long>>, from: Long, target: Long): Boolean {
        val next = edges.groupBy({ it.first }, { it.second })
        val seen = HashSet<Long>()
        val queue = ArrayDeque(next[from].orEmpty())
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (id == target) return true
            if (seen.add(id)) queue.addAll(next[id].orEmpty())
        }
        return false
    }
}
