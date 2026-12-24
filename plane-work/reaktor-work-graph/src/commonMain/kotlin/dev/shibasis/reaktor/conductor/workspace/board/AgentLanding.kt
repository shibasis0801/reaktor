package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.workspace.ResolvedTaskSeat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentLanding")
data class AgentLanding(val candidate: String, val at: Long, val commits: Map<String, String>, val seat: ResolvedTaskSeat?)
