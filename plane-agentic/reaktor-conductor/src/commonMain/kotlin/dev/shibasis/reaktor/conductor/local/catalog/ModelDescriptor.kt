package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.conductor.AgentEntitlement
import dev.shibasis.reaktor.conductor.EffortSupport
import dev.shibasis.reaktor.conductor.ModelChoice
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.Qualification
import dev.shibasis.reaktor.conductor.ReasoningFidelity
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.entitlements
import kotlinx.serialization.Serializable

/** Recognized OpenAI-compatible local inference server families. */
@Serializable
enum class EndpointKind(val label: String) {
    Ollama("Ollama"),
    LlamaCpp("llama.cpp"),
    Mlx("MLX"),
    OpenAiCompatible("OpenAI-compatible"),
}

/** Provenance of a model entry or catalog snapshot. */
@Serializable
enum class ModelOrigin {
    Probed,
    Cached,
    Fallback,
}

@Serializable
data class ModelCapabilities(
    val tools: Boolean = true,
    val streaming: Boolean = true,
    val reasoning: Boolean = false,
)

/**
 * Runtime-observed or fallback metadata for one selectable model on a [RuntimeKind].
 */
@Serializable
data class ProbedModel(
    val id: String,
    val displayName: String,
    val runtime: RuntimeKind,
    val contextWindow: Int? = null,
    val efforts: EffortSupport? = null,
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val endpointKind: EndpointKind? = null,
    val origin: ModelOrigin = ModelOrigin.Fallback,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(id.isNotBlank()) { "Model id must not be blank" }
        require(displayName.isNotBlank()) { "Model displayName must not be blank" }
        require(contextWindow == null || contextWindow > 0) { "Model contextWindow must be positive" }
    }

    fun toModelChoice(): ModelChoice = ModelChoice(
        id = id,
        name = displayName,
        effort = efforts,
    )
}

/**
 * Point-in-time model catalog for one [RuntimeKind], carrying provenance and endpoint details so
 * callers can distinguish live discovery from cached or fallback defaults.
 */
@Serializable
data class CatalogSnapshot(
    val runtime: RuntimeKind,
    val endpoint: String? = null,
    val endpointKind: EndpointKind? = null,
    val models: List<ProbedModel> = emptyList(),
    val defaultModelId: String? = null,
    val probedAtMillis: Long = 0L,
    val origin: ModelOrigin = ModelOrigin.Fallback,
    val notes: List<String> = emptyList(),
) {
    val resolvedDefaultModelId: String?
        get() = defaultModelId?.takeIf(String::isNotBlank) ?: models.firstOrNull()?.id

    fun findModel(id: String?): ProbedModel? {
        val wanted = id?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return models.firstOrNull { it.id == wanted }
            ?: models.firstOrNull { it.id.equals(wanted, ignoreCase = true) }
    }

    fun isFresh(nowMillis: Long, ttlMillis: Long): Boolean {
        if (origin == ModelOrigin.Fallback || models.isEmpty()) return false
        return nowMillis - probedAtMillis <= ttlMillis
    }

    fun toCapability(
        entitlements: List<AgentEntitlement> = runtime.entitlements(this),
    ): ProviderCapability {
        val primary = findModel(resolvedDefaultModelId) ?: models.firstOrNull()
        val hasReasoning = models.any { it.capabilities.reasoning }
        val streamingControl = Qualification(
            advertised = models.any { it.capabilities.streaming },
            configured = models.isNotEmpty(),
            implemented = true,
        )
        val toolsControl = Qualification(
            advertised = models.any { it.capabilities.tools },
            configured = models.isNotEmpty(),
            implemented = true,
        )
        return ProviderCapability(
            runtime = runtime,
            version = describeVersion(),
            effort = primary?.efforts,
            reasoning = if (hasReasoning) ReasoningFidelity.Thinking else ReasoningFidelity.Unavailable,
            notes = notes,
            controls = mapOf(
                "streaming" to streamingControl,
                "tools" to toolsControl,
            ),
            entitlements = entitlements,
            models = models.map(ProbedModel::toModelChoice),
            defaultModel = resolvedDefaultModelId,
            probedAt = probedAtMillis.takeIf { it > 0L },
        )
    }

    private fun describeVersion(): String? {
        val kindLabel = endpointKind?.label ?: "OpenAI-compatible"
        return when {
            endpoint != null && origin != ModelOrigin.Fallback -> "$kindLabel server at $endpoint"
            endpoint != null -> "$kindLabel fallback ($endpoint)"
            else -> null
        }
    }
}

/** Result of resolving a requested or default model against the dynamic catalog. */
sealed interface ModelResolution {
    data class Resolved(
        val model: ProbedModel,
        val snapshot: CatalogSnapshot,
    ) : ModelResolution

    data class ExplicitOverride(
        val modelId: String,
        val snapshot: CatalogSnapshot,
    ) : ModelResolution

    data class Unavailable(
        val runtime: RuntimeKind,
        val reason: String,
    ) : ModelResolution
}
