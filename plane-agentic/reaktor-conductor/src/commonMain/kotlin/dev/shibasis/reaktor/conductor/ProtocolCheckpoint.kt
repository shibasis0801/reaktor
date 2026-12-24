package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import kotlinx.serialization.Serializable

@Serializable
data class ProtocolCheckpoint(
    val thread: ThreadDocument,
    val promptId: EventId,
    val completed: Map<String, ThreadEvent> = emptyMap(),
    val inFlight: Set<String> = emptySet(),
    val workflow: WorkflowProgress = WorkflowProgress(),
    val sourceRevision: String? = null,
    val playbooks: Map<String, PlaybookCheckpoint> = emptyMap(),
    val playbookExecutionPrefix: String? = null,
    val unreportedWork: Map<String, String> = emptyMap(),
    val handoffContinuations: Map<String, Int> = emptyMap(),
)
