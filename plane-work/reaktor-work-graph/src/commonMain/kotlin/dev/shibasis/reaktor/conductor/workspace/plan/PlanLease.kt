package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanLease")
data class PlanLease(val by: BoardActor, val takenAt: Long, val expiresAt: Long) {
    companion object { const val DurationMillis = 600_000L }
}
