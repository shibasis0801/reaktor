package dev.shibasis.reaktor.exemplar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.core.state.Loadable
import dev.shibasis.reaktor.exemplar.model.BoardIntent
import dev.shibasis.reaktor.exemplar.model.BoardOverlay
import dev.shibasis.reaktor.exemplar.model.BoardSummary
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskBoardState
import dev.shibasis.reaktor.exemplar.model.TaskFilter
import dev.shibasis.reaktor.exemplar.model.TaskPriority
import dev.shibasis.reaktor.surface.compose.Badge
import dev.shibasis.reaktor.surface.compose.Button
import dev.shibasis.reaktor.surface.compose.foundation.BasicText
import dev.shibasis.reaktor.surface.compose.foundation.Column
import dev.shibasis.reaktor.surface.compose.foundation.Row

/** Layer 1 Molecule: board title, status counters, and primary actions. */
@Composable
fun TaskBoardHeader(
    summary: BoardSummary,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BasicText("Pulse Board")
            BasicText(
                "${summary.activeCount} active · ${summary.reviewCount} in review · ${summary.completedCount} done",
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onActivate = { onIntent(BoardIntent.Refresh) }) {
                BasicText("Refresh")
            }
            Button(onActivate = { onIntent(BoardIntent.OpenComposer) }) {
                BasicText("New Task")
            }
        }
    }
}

/** Layer 1 Molecule: dismissible notice banner. */
@Composable
fun NoticeStrip(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Badge { BasicText(message) }
        Button(onActivate = onDismiss) { BasicText("Dismiss") }
    }
}

/** Layer 1 Molecule: filter chip bar driven by [TaskFilter]. */
@Composable
fun FilterBar(
    selected: TaskFilter,
    onSelect: (TaskFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (filter in TaskFilter.entries) {
            val label = if (filter == selected) "[${filter.label}]" else filter.label
            Button(onActivate = { onSelect(filter) }) {
                BasicText(label)
            }
        }
    }
}

/** Layer 1 Molecule: dispatches exhaustively over [Loadable] content states. */
@Composable
fun TaskBoardContent(
    state: TaskBoardState,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (val content = state.content) {
        Loadable.Loading -> BoardFeedbackPanel(
            title = "Loading tasks",
            actionLabel = null,
            onAction = {},
            modifier = modifier,
        )

        is Loadable.Failed -> BoardFeedbackPanel(
            title = content.message,
            actionLabel = "Retry",
            onAction = { onIntent(BoardIntent.Refresh) },
            modifier = modifier,
        )

        is Loadable.Ready -> TaskListSection(
            tasks = state.visibleTasks,
            onIntent = onIntent,
            modifier = modifier,
        )
    }
}

/** Layer 1 Molecule: renders visible tasks or an empty prompt. */
@Composable
private fun TaskListSection(
    tasks: List<Task>,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tasks.isEmpty()) {
        BoardFeedbackPanel(
            title = "No tasks match this filter.",
            actionLabel = "Create task",
            onAction = { onIntent(BoardIntent.OpenComposer) },
            modifier = modifier,
        )
        return
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (task in tasks) {
            TaskRow(task = task, onIntent = onIntent)
        }
    }
}

/** Layer 1 Molecule: uniform loading/empty/error feedback block. */
@Composable
private fun BoardFeedbackPanel(
    title: String,
    actionLabel: String?,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(title)
        if (actionLabel != null) {
            Button(onActivate = onAction) { BasicText(actionLabel) }
        }
    }
}

/** Layer 1 Molecule: hosts mutually exclusive [BoardOverlay] dialogs. */
@Composable
fun TaskBoardOverlayHost(
    state: TaskBoardState,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (val overlay = state.overlay) {
        BoardOverlay.None -> Unit

        BoardOverlay.Composer -> QuickCreateOverlay(onIntent = onIntent, modifier = modifier)

        is BoardOverlay.Inspecting -> state.taskById(overlay.taskId)?.let { task ->
            InspectTaskOverlay(task = task, onIntent = onIntent, modifier = modifier)
        }

        is BoardOverlay.ConfirmArchive -> ConfirmArchiveOverlay(
            taskId = overlay.taskId,
            title = overlay.title,
            onIntent = onIntent,
            modifier = modifier,
        )
    }
}

@Composable
private fun QuickCreateOverlay(
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onActivate = {
                onIntent(BoardIntent.CreateTask("New deliverable", "", TaskPriority.Normal))
            },
        ) {
            BasicText("Add Deliverable")
        }
        Button(onActivate = { onIntent(BoardIntent.DismissOverlay) }) {
            BasicText("Cancel")
        }
    }
}

@Composable
private fun InspectTaskOverlay(
    task: Task,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BasicText("${task.title} (${task.phase.name})")
        if (task.notes.isNotBlank()) BasicText(task.notes)
        Button(onActivate = { onIntent(BoardIntent.DismissOverlay) }) {
            BasicText("Close")
        }
    }
}

@Composable
private fun ConfirmArchiveOverlay(
    taskId: String,
    title: String,
    onIntent: (BoardIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText("Archive '$title'?")
        Button(onActivate = { onIntent(BoardIntent.ConfirmArchive(taskId)) }) {
            BasicText("Archive")
        }
        Button(onActivate = { onIntent(BoardIntent.DismissOverlay) }) {
            BasicText("Keep")
        }
    }
}
