package dev.shibasis.reaktor.exemplar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.exemplar.model.BoardIntent
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.surface.compose.Badge
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.ListRow
import dev.shibasis.reaktor.surface.compose.foundation.BasicText
import dev.shibasis.reaktor.surface.compose.foundation.Row

/**
 * Layer 2 Leaf Atom rendering a single [Task] via `reaktor-surface-compose`.
 *
 * Available actions are derived directly from [TaskLifecycle] so the UI never offers an
 * illegal state transition.
 */
@Composable
fun TaskRow(
    task: Task,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    ListRow(
        onActivate = { onIntent(BoardIntent.InspectTask(task.id)) },
        modifier = modifier,
        leading = { Badge { BasicText(task.phase.name) } },
        supporting = task.notes.takeIf { it.isNotBlank() }?.let { notes -> { BasicText(notes) } },
        trailing = { TaskRowActions(task = task, onIntent = onIntent) },
        headline = { BasicText(task.title) },
    )
}

@Composable
private fun TaskRowActions(
    task: Task,
    onIntent: (BoardIntent) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        primaryMoveAction(task)?.let { (label, intent) ->
            Button(onActivate = { onIntent(intent) }) {
                BasicText(label)
            }
        }
        if (TaskLifecycle.isOpen(task.phase, TaskLifecycle.archive)) {
            Button(onActivate = { onIntent(BoardIntent.RequestArchive(task.id)) }) {
                BasicText("Archive")
            }
        }
    }
}

private fun primaryMoveAction(task: Task): Pair<String, BoardIntent>? = when {
    TaskLifecycle.isOpen(task.phase, TaskLifecycle.start) ->
        "Start" to BoardIntent.TransitionTask(task.id, TaskLifecycle.start.name)

    TaskLifecycle.isOpen(task.phase, TaskLifecycle.submit) ->
        "Review" to BoardIntent.TransitionTask(task.id, TaskLifecycle.submit.name)

    TaskLifecycle.isOpen(task.phase, TaskLifecycle.review) ->
        "Approve" to BoardIntent.TransitionTask(task.id, TaskLifecycle.review.name, TaskPhase.Done)

    TaskLifecycle.isOpen(task.phase, TaskLifecycle.unblock) ->
        "Unblock" to BoardIntent.TransitionTask(task.id, TaskLifecycle.unblock.name)

    else -> null
}
