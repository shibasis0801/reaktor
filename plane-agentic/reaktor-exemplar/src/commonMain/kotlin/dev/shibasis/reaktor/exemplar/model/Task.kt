package dev.shibasis.reaktor.exemplar.model

import kotlinx.serialization.Serializable

/** Control phase of a task, governed exclusively by [TaskLifecycle]. */
@Serializable
enum class TaskPhase {
    Backlog,
    Active,
    Blocked,
    InReview,
    Done,
    Archived,
}

@Serializable
enum class TaskPriority {
    Low,
    Normal,
    High,
}

enum class TaskFilter(val label: String) {
    All("All"),
    Open("Open"),
    InReview("In Review"),
    Completed("Done"),
}

/** Immutable domain entity representing one trackable unit of work. */
@Serializable
data class Task(
    val id: String,
    val title: String,
    val notes: String = "",
    val phase: TaskPhase = TaskPhase.Backlog,
    val priority: TaskPriority = TaskPriority.Normal,
) {
    val isOpen: Boolean
        get() = phase == TaskPhase.Backlog || phase == TaskPhase.Active || phase == TaskPhase.Blocked

    val isCompleted: Boolean
        get() = phase == TaskPhase.Done || phase == TaskPhase.Archived
}

/** Precomputed counts rendered in the board header. */
data class BoardSummary(
    val totalCount: Int,
    val activeCount: Int,
    val reviewCount: Int,
    val completedCount: Int,
) {
    companion object {
        val Empty: BoardSummary = BoardSummary(0, 0, 0, 0)

        fun from(tasks: List<Task>): BoardSummary = BoardSummary(
            totalCount = tasks.size,
            activeCount = tasks.count { it.phase == TaskPhase.Active },
            reviewCount = tasks.count { it.phase == TaskPhase.InReview },
            completedCount = tasks.count { it.isCompleted },
        )
    }
}

/** Pure projection filtering and sorting tasks deterministically by priority and title. */
fun filterTasks(
    tasks: List<Task>,
    filter: TaskFilter,
    query: String,
): List<Task> {
    val needle = query.trim().lowercase()
    return tasks
        .asSequence()
        .filter { task -> matchesFilter(task, filter) }
        .filter { task -> matchesQuery(task, needle) }
        .sortedWith(compareByDescending<Task> { it.priority.ordinal }.thenBy { it.title.lowercase() })
        .toList()
}

private fun matchesFilter(task: Task, filter: TaskFilter): Boolean = when (filter) {
    TaskFilter.All -> task.phase != TaskPhase.Archived
    TaskFilter.Open -> task.isOpen
    TaskFilter.InReview -> task.phase == TaskPhase.InReview
    TaskFilter.Completed -> task.isCompleted
}

private fun matchesQuery(task: Task, needle: String): Boolean {
    if (needle.isEmpty()) return true
    return task.title.lowercase().contains(needle) || task.notes.lowercase().contains(needle)
}
