package dev.shibasis.reaktor.conductor

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a harness is allowed to touch.
 *
 * Writes are opt-in. A default agent runs read-only, which is what lets a council operate long
 * before any mutation gate exists: it can read the repository and argue about it, and it cannot
 * change anything.
 */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.ToolPolicy")
data class ToolPolicy(
    val allowWrites: Boolean = false,
    val allow: List<String> = emptyList(),
    val deny: List<String> = emptyList(),
    val additionalDirectories: List<String> = emptyList(),
    val mcpConfig: String? = null,
    val strictMcpConfig: Boolean = false,
    /**
     * Run the harness without the operator's own configuration.
     *
     * Off by default, because the point of driving a real harness is that it behaves the way the
     * operator's own harness behaves, with their model, profile, MCP servers, skills and hooks.
     * Turn it on for a reproducible run that depends on nothing outside the [AgentSpec].
     */
    val isolateOperatorConfig: Boolean = false,
    val sandboxed: Boolean = false,
)

/**
 * Explicit termination. A protocol without a budget is a protocol that can run forever, which is
 * the most common way a multi-agent system burns money without producing anything.
 */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.AgentBudget")
data class AgentBudget(
    val timeoutMillis: Long = 10 * 60 * 1000L,
    val maxCostUsd: Double? = null,
    val maxTokens: Long? = null,
) {
    init {
        require(timeoutMillis > 0) { "A timeout must be positive" }
        require(maxTokens == null || maxTokens > 0) { "A token budget must be positive" }
        require(maxCostUsd == null || maxCostUsd.isFinite() && maxCostUsd > 0) { "A cost budget must be finite and positive" }
    }
}
