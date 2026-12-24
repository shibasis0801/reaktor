package dev.shibasis.reaktor.exemplar.api

import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.exemplar.model.TaskPriority
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import kotlinx.serialization.Serializable

@Serializable
data class ListTasksRequest(
    val includeArchived: Boolean = false,
)

@Serializable
data class ListTasksResponse(
    val tasks: List<Task>,
)

@Serializable
data class CreateTaskRequest(
    val title: String,
    val notes: String = "",
    val priority: TaskPriority = TaskPriority.Normal,
)

@Serializable
data class TransitionTaskRequest(
    val id: String,
    val moveName: String,
    val targetPhase: TaskPhase? = null,
)

@Serializable
sealed interface TaskProblem {
    @Serializable
    data class BlankTitle(val field: String = "title") : TaskProblem

    @Serializable
    data class NotFound(val taskId: String) : TaskProblem

    @Serializable
    data class IllegalTransition(
        val taskId: String,
        val from: TaskPhase,
        val moveName: String,
        val requestedTarget: TaskPhase? = null,
    ) : TaskProblem
}

/**
 * Shared typed RPC contract between client nodes, JVM servers, Workers, and in-process tests.
 *
 * Subclasses override operations via `super.<op>.handle { ... }`. Callers invoke operations
 * through wired graph ports (`consumes(TaskService())`) rather than manual HTTP or JSON bags.
 */
open class TaskService : Service(id = "exemplar.tasks", version = 1) {
    open val listTasks by get<ListTasksRequest, ListTasksResponse>(
        path = "/tasks",
        effect = Effect.ReadOnly,
        summary = "Lists tasks stored in the exemplar workspace.",
    )

    open val createTask by post<CreateTaskRequest, Task>(
        path = "/tasks",
        effect = Effect.ProductionReversibleWrite,
        summary = "Creates a new task in Backlog phase.",
    )

    open val transitionTask by post<TransitionTaskRequest, Task>(
        path = "/tasks/{id}/transition",
        effect = Effect.ProductionReversibleWrite,
        summary = "Applies a TaskLifecycle move to an existing task.",
    )
}
