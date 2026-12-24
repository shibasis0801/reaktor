package dev.shibasis.reaktor.conductor

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.AgentKind")
@JvmInline
value class AgentKind(val name: String) {
    override fun toString(): String = name
}
