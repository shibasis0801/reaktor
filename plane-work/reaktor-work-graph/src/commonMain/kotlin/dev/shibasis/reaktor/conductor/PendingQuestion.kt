package dev.shibasis.reaktor.conductor

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.PendingQuestion")
data class PendingQuestion(val id: String, val title: String, val options: List<String> = emptyList())
