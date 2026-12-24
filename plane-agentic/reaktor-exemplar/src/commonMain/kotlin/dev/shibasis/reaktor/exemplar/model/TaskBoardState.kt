package dev.shibasis.reaktor.exemplar.model

import dev.shibasis.reaktor.core.state.Loadable

/**
 * Mutually exclusive modal/overlay state so two dialogs can never open simultaneously.
 */
sealed interface BoardOverlay {
    data object None : BoardOverlay
    data object Composer : BoardOverlay
    data class Inspecting(val taskId: String) : BoardOverlay
    data class ConfirmArchive(val taskId: String, val title: String) : BoardOverlay
}

/** Single immutable UI state snapshot observed by Layer 0 composables. */
data class TaskBoardState(
    val content: Loadable<List<Task>> = Loadable.Loading,
    val filter: TaskFilter = TaskFilter.All,
    val query: String = "",
    val overlay: BoardOverlay = BoardOverlay.None,
    val notice: String? = null,
) {
    val allTasks: List<Task>
        get() = (content as? Loadable.Ready)?.value.orEmpty()

    val visibleTasks: List<Task>
        get() = filterTasks(allTasks, filter, query)

    val summary: BoardSummary
        get() = BoardSummary.from(allTasks)

    fun taskById(taskId: String): Task? = allTasks.firstOrNull { it.id == taskId }
}

/** Exhaustive user intents dispatched from UI to [dev.shibasis.reaktor.exemplar.runtime.TaskBoardInteractor]. */
sealed interface BoardIntent {
    data object Refresh : BoardIntent
    data class SelectFilter(val filter: TaskFilter) : BoardIntent
    data class UpdateQuery(val query: String) : BoardIntent
    data object OpenComposer : BoardIntent
    data class CreateTask(val title: String, val notes: String, val priority: TaskPriority) : BoardIntent
    data class TransitionTask(val taskId: String, val moveName: String, val target: TaskPhase? = null) : BoardIntent
    data class InspectTask(val taskId: String) : BoardIntent
    data class RequestArchive(val taskId: String) : BoardIntent
    data class ConfirmArchive(val taskId: String) : BoardIntent
    data object DismissOverlay : BoardIntent
    data object DismissNotice : BoardIntent
}
