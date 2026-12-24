package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery")
enum class AgentRecovery { None, Pending, Resuming, NeedsReview }
