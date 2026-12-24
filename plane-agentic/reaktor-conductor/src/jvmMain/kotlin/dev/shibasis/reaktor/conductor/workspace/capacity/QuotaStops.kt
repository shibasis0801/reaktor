package dev.shibasis.reaktor.conductor.workspace.capacity

import dev.shibasis.reaktor.conductor.AgentKind
import dev.shibasis.reaktor.conductor.AgentUsageLimit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

object QuotaStops {
    const val Tool = "kernel"
    const val Operation = "capacity.quota"

    fun vendor(provider: AgentKind): String = when (provider.name) {
        "ClaudeCode" -> "claude"
        else -> provider.name.lowercase()
    }

    fun live(limit: AgentUsageLimit?, nowMillis: Long): AgentUsageLimit? =
        limit?.takeIf { it.resetsAtEpochMillis.let { reset -> reset == null || reset > nowMillis } }

    fun call(limit: AgentUsageLimit, observedAtMillis: Long): JsonObject = buildJsonObject {
        put("operation", Operation)
        putJsonObject("arguments") {
            put("vendor", vendor(limit.provider))
            put("observedAtMillis", observedAtMillis)
            putJsonObject("stop") {
                put("code", limit.code)
                limit.resetsAtEpochMillis?.let { put("resetsAtMillis", it) }
            }
        }
    }
}
