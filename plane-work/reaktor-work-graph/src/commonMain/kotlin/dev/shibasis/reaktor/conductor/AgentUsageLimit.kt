package dev.shibasis.reaktor.conductor

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.AgentUsageLimit")
data class AgentUsageLimit(
    val provider: AgentKind,
    val code: String,
    val resetsAtEpochMillis: Long? = null,
)
