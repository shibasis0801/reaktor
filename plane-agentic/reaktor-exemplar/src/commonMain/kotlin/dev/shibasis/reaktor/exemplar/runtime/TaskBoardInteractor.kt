package dev.shibasis.reaktor.exemplar.runtime

import dev.shibasis.reaktor.actor.askResult
import dev.shibasis.reaktor.actor.consumes
import dev.shibasis.reaktor.core.state.Loadable
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.exemplar.model.BoardIntent
import dev.shibasis.reaktor.exemplar.model.BoardOverlay
import dev.shibasis.reaktor.exemplar.model.TaskBoardState
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.StartableInteractor
import kotlinx.coroutines.launch

/**
 * Unidirectional presentation interactor for the exemplar task board.
 *
 * Consumes [TaskSyncActor] via a typed graph port, handles [BoardIntent] exhaustively, and
 * emits a single immutable [TaskBoardState] with zero loose boolean state flags.
 */
class TaskBoardInteractor(
    graph: Graph,
) : StartableInteractor<TaskBoardState>(graph, TaskBoardState()) {
    private val syncPort by consumes<TaskSyncCommand, TaskSyncActor>(TaskSyncKey)

    override fun onStart() {
        observeActorTasks()
        refreshTasks()
    }

    fun dispatch(intent: BoardIntent) {
        when (intent) {
            BoardIntent.Refresh -> refreshTasks()
            is BoardIntent.SelectFilter -> reduce { it.copy(filter = intent.filter) }
            is BoardIntent.UpdateQuery -> reduce { it.copy(query = intent.query) }
            BoardIntent.OpenComposer -> reduce { it.copy(overlay = BoardOverlay.Composer) }
            is BoardIntent.CreateTask -> createTask(intent)
            is BoardIntent.TransitionTask -> transitionTask(intent.taskId, intent.moveName, intent.target)
            is BoardIntent.InspectTask -> reduce { it.copy(overlay = BoardOverlay.Inspecting(intent.taskId)) }
            is BoardIntent.RequestArchive -> requestArchive(intent.taskId)
            is BoardIntent.ConfirmArchive -> confirmArchive(intent.taskId)
            BoardIntent.DismissOverlay -> reduce { it.copy(overlay = BoardOverlay.None) }
            BoardIntent.DismissNotice -> reduce { it.copy(notice = null) }
        }
    }

    private fun observeActorTasks() {
        val actor = syncPort.impl ?: return
        coroutineScope.launch {
            actor.tasks.collect { tasks ->
                if (current.content is Loadable.Ready) {
                    reduce { it.copy(content = Loadable.Ready(tasks)) }
                }
            }
        }
    }

    private fun refreshTasks() {
        val actor = syncPort.impl ?: return
        coroutineScope.launch {
            if (current.content !is Loadable.Ready) {
                reduce { it.copy(content = Loadable.Loading) }
            }
            val result = runCatchingCancellable {
                actor.askResult { reply -> TaskSyncCommand.Refresh(reply) }.getOrThrow()
            }
            result.fold(
                onSuccess = { tasks ->
                    reduce { it.copy(content = Loadable.Ready(tasks), notice = null) }
                },
                onFailure = { error ->
                    reduce {
                        it.copy(content = Loadable.Failed(error.message ?: "Unable to load tasks"))
                    }
                },
            )
        }
    }

    private fun createTask(intent: BoardIntent.CreateTask) {
        val actor = syncPort.impl ?: return
        coroutineScope.launch {
            val result = runCatchingCancellable {
                actor.askResult { reply ->
                    TaskSyncCommand.Create(intent.title, intent.notes, intent.priority, reply)
                }.getOrThrow()
            }
            result.fold(
                onSuccess = { created ->
                    reduce {
                        it.copy(
                            content = Loadable.Ready(actor.tasks.value),
                            overlay = BoardOverlay.None,
                            notice = "Created '${created.title}'",
                        )
                    }
                },
                onFailure = { error ->
                    reduce { it.copy(notice = error.message ?: "Could not create task") }
                },
            )
        }
    }

    private fun transitionTask(taskId: String, moveName: String, target: TaskPhase?) {
        val actor = syncPort.impl ?: return
        coroutineScope.launch {
            val result = runCatchingCancellable {
                actor.askResult { reply ->
                    TaskSyncCommand.ApplyMove(taskId, moveName, target, reply)
                }.getOrThrow()
            }
            result.fold(
                onSuccess = { updated ->
                    reduce {
                        it.copy(
                            content = Loadable.Ready(actor.tasks.value),
                            overlay = BoardOverlay.None,
                            notice = "Moved '${updated.title}' to ${updated.phase.name}",
                        )
                    }
                },
                onFailure = { error ->
                    reduce { it.copy(notice = error.message ?: "Move '$moveName' was refused") }
                },
            )
        }
    }

    private fun requestArchive(taskId: String) {
        val task = current.taskById(taskId) ?: return
        reduce { it.copy(overlay = BoardOverlay.ConfirmArchive(task.id, task.title)) }
    }

    private fun confirmArchive(taskId: String) {
        transitionTask(taskId, TaskLifecycle.archive.name, target = null)
    }
}
