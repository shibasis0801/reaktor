package dev.shibasis.reaktor.exemplar.runtime

import dev.shibasis.reaktor.actor.ActorKey
import dev.shibasis.reaktor.actor.ActorNode
import dev.shibasis.reaktor.actor.Reply
import dev.shibasis.reaktor.actor.actorKey
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.exemplar.api.CreateTaskRequest
import dev.shibasis.reaktor.exemplar.api.ListTasksRequest
import dev.shibasis.reaktor.exemplar.api.TaskService
import dev.shibasis.reaktor.exemplar.api.TransitionTaskRequest
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.exemplar.model.TaskPriority
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.state.Move
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Duration

val TaskSyncKey: ActorKey<TaskSyncCommand> = actorKey("task-sync", namespace = "exemplar")

/** Serialized command protocol handled by [TaskSyncActor]. */
sealed interface TaskSyncCommand {
    data class Refresh(val reply: Reply<Result<List<Task>>>) : TaskSyncCommand
    data class Create(
        val title: String,
        val notes: String,
        val priority: TaskPriority,
        val reply: Reply<Result<Task>>,
    ) : TaskSyncCommand

    data class ApplyMove(
        val taskId: String,
        val moveName: String,
        val targetPhase: TaskPhase?,
        val reply: Reply<Result<Task>>,
    ) : TaskSyncCommand

    data class ArmReviewEscalation(val taskId: String, val after: Duration) : TaskSyncCommand
    data class EscalateDue(val taskId: String) : TaskSyncCommand
}

/**
 * Serialized state-owning actor synchronizing tasks with [TaskService] and checking moves
 * against [TaskLifecycle] before sending them over the wire.
 *
 * Notice there is zero manual `Mutex` or `synchronized` code: the actor mailbox serializes all
 * state mutations and timers deterministically.
 */
class TaskSyncActor(
    graph: Graph,
) : ActorNode<TaskSyncCommand>(graph, TaskSyncKey) {
    private val service by consumes(TaskService())
    private val tasksById = LinkedHashMap<String, Task>()
    private val mutableTasks = MutableStateFlow<List<Task>>(emptyList())

    val tasks: StateFlow<List<Task>> = mutableTasks.asStateFlow()

    override suspend fun receive(message: TaskSyncCommand) {
        when (message) {
            is TaskSyncCommand.Refresh -> handleRefresh(message.reply)
            is TaskSyncCommand.Create -> handleCreate(message)
            is TaskSyncCommand.ApplyMove -> handleApplyMove(message)
            is TaskSyncCommand.ArmReviewEscalation -> armEscalationTimer(message.taskId, message.after)
            is TaskSyncCommand.EscalateDue -> handleEscalateDue(message.taskId)
        }
    }

    private suspend fun handleRefresh(reply: Reply<Result<List<Task>>>) {
        val result = runCatchingCancellable {
            val loaded = service.listTasks(ListTasksRequest(includeArchived = false)).tasks
            replaceCache(loaded)
            loaded
        }
        reply.complete(result)
    }

    private suspend fun handleCreate(command: TaskSyncCommand.Create) {
        val result = runCatchingCancellable {
            val created = service.createTask(
                CreateTaskRequest(
                    title = command.title,
                    notes = command.notes,
                    priority = command.priority,
                ),
            )
            upsertTask(created)
            created
        }
        command.reply.complete(result)
    }

    private suspend fun handleApplyMove(command: TaskSyncCommand.ApplyMove) {
        val result = runCatchingCancellable {
            validateCachedMove(command)
            val updated = service.transitionTask(
                TransitionTaskRequest(
                    id = command.taskId,
                    moveName = command.moveName,
                    targetPhase = command.targetPhase,
                ),
            )
            updateTimers(updated)
            upsertTask(updated)
            updated
        }
        command.reply.complete(result)
    }

    private fun validateCachedMove(command: TaskSyncCommand.ApplyMove) {
        val existing = tasksById[command.taskId] ?: return
        val move = TaskLifecycle.move(command.moveName)
            ?: throw IllegalArgumentException("Unknown TaskLifecycle move '${command.moveName}'")
        when (move) {
            is Move.To -> TaskLifecycle.step(existing.phase, move)

            is Move.Choice -> {
                val chosen = requireNotNull(command.targetPhase) {
                    "Choice move '${move.name}' requires an explicit targetPhase"
                }
                TaskLifecycle.step(existing.phase, move, chosen)
            }
        }
    }

    private fun armEscalationTimer(taskId: String, after: Duration) {
        startTimer(
            timerKey = escalationTimerKey(taskId),
            delay = after,
            message = TaskSyncCommand.EscalateDue(taskId),
        )
    }

    private suspend fun handleEscalateDue(taskId: String) {
        val current = tasksById[taskId] ?: return
        if (!TaskLifecycle.isOpen(current.phase, TaskLifecycle.escalate)) return
        runCatchingCancellable {
            val updated = service.transitionTask(
                TransitionTaskRequest(
                    id = taskId,
                    moveName = TaskLifecycle.escalate.name,
                ),
            )
            upsertTask(updated)
        }
    }

    private fun updateTimers(task: Task) {
        if (task.phase != TaskPhase.InReview) {
            cancelTimer(escalationTimerKey(task.id))
        }
    }

    private fun replaceCache(loaded: List<Task>) {
        tasksById.clear()
        for (task in loaded) {
            tasksById[task.id] = task
        }
        publishTasks()
    }

    private fun upsertTask(task: Task) {
        if (task.phase == TaskPhase.Archived) {
            tasksById.remove(task.id)
        } else {
            tasksById[task.id] = task
        }
        publishTasks()
    }

    private fun publishTasks() {
        mutableTasks.value = tasksById.values.toList()
    }

    private fun escalationTimerKey(taskId: String): String = "review-escalation:$taskId"
}
