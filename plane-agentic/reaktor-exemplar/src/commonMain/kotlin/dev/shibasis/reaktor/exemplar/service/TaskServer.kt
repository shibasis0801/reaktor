@file:OptIn(ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.exemplar.service

import dev.shibasis.reaktor.exemplar.api.CreateTaskRequest
import dev.shibasis.reaktor.exemplar.api.ListTasksRequest
import dev.shibasis.reaktor.exemplar.api.ListTasksResponse
import dev.shibasis.reaktor.exemplar.api.TaskProblem
import dev.shibasis.reaktor.exemplar.api.TaskService
import dev.shibasis.reaktor.exemplar.api.TransitionTaskRequest
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.exemplar.store.TaskLedger
import dev.shibasis.reaktor.exemplar.store.TaskStore
import dev.shibasis.reaktor.service.contract.reject
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.WorkId
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TaskServer(
    private val store: TaskStore,
    private val ledger: TaskLedger = TaskLedger(),
) : TaskService() {
    private val nextSequence = AtomicInt(0)
    private val ledgerMutex = Mutex()
    private val ledgerIds = LinkedHashMap<String, WorkId>()

    override val listTasks = super.listTasks.handle { request ->
        handleList(request)
    }

    override val createTask = super.createTask.handle { request ->
        handleCreate(request)
    }

    override val transitionTask = super.transitionTask.handle { request ->
        handleTransition(request)
    }

    private suspend fun handleList(request: ListTasksRequest): ListTasksResponse {
        val tasks = store.list()
        val filtered = if (request.includeArchived) tasks else tasks.filter { it.phase != TaskPhase.Archived }
        return ListTasksResponse(filtered)
    }

    private suspend fun handleCreate(request: CreateTaskRequest): Task {
        val cleanTitle = request.title.trim()
        if (cleanTitle.isEmpty()) {
            reject(TaskProblem.BlankTitle(), status = 400, message = "Task title must not be blank")
        }
        val seq = nextSequence.fetchAndAdd(1) + 1
        val task = Task(
            id = "task-$seq",
            title = cleanTitle,
            notes = request.notes.trim(),
            phase = TaskPhase.Backlog,
            priority = request.priority,
        )
        val (workId, outcome) = ledger.registerTask(TaskPhase.Backlog, now = seq.toLong())
        check(outcome is Outcome.Admitted) { "TaskLedger refused task creation: $outcome" }
        ledgerMutex.withLock { ledgerIds[task.id] = workId }
        return store.save(task)
    }

    private suspend fun handleTransition(request: TransitionTaskRequest): Task {
        val current = store.get(request.id)
            ?: reject(TaskProblem.NotFound(request.id), status = 404, message = "Task ${request.id} not found")
        val move = TaskLifecycle.move(request.moveName) ?: illegalTransition(current, request)
        val nextPhase = resolveNextPhase(current, move, request)
        ledgerMutex.withLock { ledgerIds[current.id] }?.let { workId ->
            val outcome = ledger.applyMove(workId, move, nextPhase, now = nextSequence.fetchAndAdd(1).toLong())
            if (outcome !is Outcome.Admitted) illegalTransition(current, request)
        }
        return store.save(current.copy(phase = nextPhase))
    }

    private fun resolveNextPhase(
        current: Task,
        move: Move<TaskPhase>,
        request: TransitionTaskRequest,
    ): TaskPhase {
        val resolved = when (move) {
            is Move.To -> TaskLifecycle.next(current.phase, move)
            is Move.Choice -> request.targetPhase?.let { TaskLifecycle.next(current.phase, move, it) }
        }
        return resolved ?: illegalTransition(current, request)
    }

    private fun illegalTransition(current: Task, request: TransitionTaskRequest): Nothing {
        reject(
            problem = TaskProblem.IllegalTransition(
                taskId = current.id,
                from = current.phase,
                moveName = request.moveName,
                requestedTarget = request.targetPhase,
            ),
            status = 409,
            message = "Cannot apply '${request.moveName}' to task ${current.id} in ${current.phase.name}",
        )
    }
}
