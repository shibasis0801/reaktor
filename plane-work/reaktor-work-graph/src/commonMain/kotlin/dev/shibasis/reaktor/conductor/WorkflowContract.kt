package dev.shibasis.reaktor.conductor

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@SerialName("dev.shibasis.reaktor.conductor.WorkflowContract")
@Serializable enum class WorkflowContract { Text, Decision }
