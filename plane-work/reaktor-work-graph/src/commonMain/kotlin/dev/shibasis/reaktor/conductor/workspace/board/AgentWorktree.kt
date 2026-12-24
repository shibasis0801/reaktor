package dev.shibasis.reaktor.conductor.workspace.board

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentWorktreeRoot")
@Serializable data class AgentWorktreeRoot(val source: String, val path: String, val baseline: String, val checkout: String? = null)
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentWorktree")
@Serializable data class AgentWorktree(val id: String, val runId: String, val participant: String,
    val sourceRevision: String, val roots: List<AgentWorktreeRoot>, val appliedPatch: String? = null,
    val applyState: String? = null, val approverVerified: Boolean = false, val attemptRuns: List<String> = emptyList(),
    val inputs: Map<String, String> = emptyMap(), val conflicts: List<String> = emptyList())
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentWorktreeReview")
@Serializable data class AgentWorktreeReview(val worktree: AgentWorktree, val patchDigest: String,
    val sourceRevision: String, val changedFiles: List<String>, val diff: String, val conflicts: List<String>)
