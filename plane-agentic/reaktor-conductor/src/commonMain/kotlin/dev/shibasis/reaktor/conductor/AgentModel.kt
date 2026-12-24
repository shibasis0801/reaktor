package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.conductor.local.catalog.CatalogSnapshot
import dev.shibasis.reaktor.conductor.local.catalog.FallbackModels
import dev.shibasis.reaktor.conductor.local.catalog.ProbedModel
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

@Serializable
@JvmInline
value class AgentId(val value: String)

/**
 * Which harness executes an agent.
 *
 * An agent's identity is its [AgentSpec], not its runtime. Moving `architect` from Codex to Claude
 * Code changes one field and leaves the thread, its history, and its role intact.
 */
@Serializable
enum class RuntimeKind {
    ClaudeCode,
    Codex,
    Gemini,
    ChatGptGemini,
    Gateway,
    Local,

    /** Deterministic, no-subprocess runtime. Used by tests and by offline dry runs. */
    Echo,
}

@Serializable
enum class WorkspaceMode {
    /** Every agent reads one checkout. Correct for thinking, unsafe for writing. */
    SharedReadOnly,

    /** The caller supplies a private directory per agent: a git worktree, a copy, or a sandbox. */
    Isolated,
}

/**
 * A durable, user-defined participant. Everything that makes an agent itself lives here, so a
 * roster is data the user can write, version, and hand to someone else.
 */
@Serializable
data class AgentSpec(
    val id: AgentId,
    val name: String,
    val runtime: RuntimeKind,
    val instructions: String,
    val model: String? = null,
    /**
     * Reasoning effort in the provider's own vocabulary, or null for the provider's default.
     *
     * Kept beside [model] rather than folded into [harnessArgs] so the workspace can validate it
     * against what the provider advertises, record what was granted, and show it in the ledger.
     */
    val effort: NativeEffort? = null,
    val tools: ToolPolicy = ToolPolicy(),
    val budget: AgentBudget = AgentBudget(),
    val workspace: WorkspaceMode = WorkspaceMode.SharedReadOnly,
    /**
     * Extra flags appended verbatim to the harness command.
     *
     * The escape hatch that keeps this layer from capping what a harness can do: anything the
     * underlying CLI supports and this model has not modelled is still reachable, without waiting
     * for `reaktor-conductor` to grow a field for it.
     */
    val harnessArgs: List<String> = emptyList(),
    val attributes: Map<String, String> = emptyMap(),
) {
    /**
     * Resolves this agent's selected or default model against [snapshot], falling back to
     * [FallbackModels] when no runtime snapshot is supplied.
     */
    fun resolveCatalogModel(snapshot: CatalogSnapshot? = null): ProbedModel? {
        val active = snapshot ?: FallbackModels.forRuntime(runtime)
        val requested = model?.trim()?.takeIf(String::isNotEmpty)
        return if (requested != null) {
            active.findModel(requested)
        } else {
            active.findModel(active.resolvedDefaultModelId) ?: active.models.firstOrNull()
        }
    }

    /**
     * Returns a copy whose unset [model] and [effort] are populated from a runtime-probed
     * [CatalogSnapshot] without overriding explicit user choices.
     */
    fun withCatalogDefault(snapshot: CatalogSnapshot?): AgentSpec {
        val active = snapshot ?: FallbackModels.forRuntime(runtime)
        val resolvedModel = model?.takeIf(String::isNotBlank) ?: active.resolvedDefaultModelId
        val matched = active.findModel(resolvedModel)
        val resolvedEffort = effort ?: matched?.efforts?.default
        return copy(model = resolvedModel, effort = resolvedEffort)
    }
}
