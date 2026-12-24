package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.ResolvedTaskSeat")
data class ResolvedTaskSeat(
    val seat: TaskSeat,
    val profileRevision: Long? = null,
    val instructions: String = "",
    val tools: ToolPolicy = ToolPolicy(),
    val notes: List<String> = emptyList(),
    val name: String? = null,
    val lenses: List<ResolvedTaskSeat> = emptyList(),
)
