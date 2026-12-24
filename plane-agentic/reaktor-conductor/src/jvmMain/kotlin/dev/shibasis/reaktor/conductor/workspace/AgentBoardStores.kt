package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskWorkSummary
import java.nio.file.Path

fun WorkspaceTasks(directory: Path, clock: () -> Long = System::currentTimeMillis,
    scopeModules: (List<String>) -> List<String> = { emptyList() }, summarize: (BoardTask) -> TaskWorkSummary? = { null }): WorkspaceTasks =
    WorkspaceTasks(directory, clock, TaskSeatResolver()::resolve, scopeModules, summarize)
