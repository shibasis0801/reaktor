package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.conductor.EffortSupport
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal data class RawModelEntry(
    val id: String,
    val ownedBy: String? = null,
    val contextWindow: Int? = null,
    val supportsTools: Boolean? = null,
    val supportsReasoning: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
)

/**
 * Pure JSON payload parser for `/v1/models`, Ollama `/api/tags` + `/api/ps`, and llama.cpp `/props`.
 */
internal object EndpointResponseParser {
    private val LOCAL_EFFORTS: List<NativeEffort> = listOf("low", "medium", "high").map(::NativeEffort)

    fun detectKind(
        kindHint: EndpointKind?,
        serverHeader: String?,
        openAiBody: JsonObject?,
        hasOllamaTags: Boolean,
        hasLlamaProps: Boolean,
    ): EndpointKind {
        kindHint?.let { return it }
        if (hasOllamaTags) return EndpointKind.Ollama
        if (hasLlamaProps) return EndpointKind.LlamaCpp
        val header = serverHeader?.lowercase().orEmpty()
        return when {
            "llama" in header -> EndpointKind.LlamaCpp
            "mlx" in header -> EndpointKind.Mlx
            "ollama" in header -> EndpointKind.Ollama
            else -> detectKindFromModels(openAiBody)
        }
    }

    fun buildModels(
        kind: EndpointKind,
        openAiBody: JsonObject?,
        ollamaTagsBody: JsonObject?,
        ollamaPsBody: JsonObject?,
        llamaPropsBody: JsonObject?,
    ): List<ProbedModel> {
        val entries = mergeEntries(parseOpenAiModels(openAiBody), parseOllamaTags(ollamaTagsBody))
        val contextById = extractOllamaContexts(ollamaPsBody)
        val propsContext = extractPropsContext(llamaPropsBody)
        val propsTools = extractPropsToolSupport(llamaPropsBody)
        return entries.map { entry ->
            ProbedModel(
                id = entry.id,
                displayName = entry.id,
                runtime = RuntimeKind.Local,
                contextWindow = contextById[entry.id] ?: entry.contextWindow ?: propsContext,
                efforts = EffortSupport(
                    supported = LOCAL_EFFORTS,
                    default = NativeEffort("high"),
                    source = "${kind.label} endpoint",
                ),
                capabilities = ModelCapabilities(
                    tools = entry.supportsTools ?: propsTools ?: true,
                    streaming = true,
                    reasoning = entry.supportsReasoning,
                ),
                endpointKind = kind,
                origin = ModelOrigin.Probed,
                metadata = entry.metadata,
            )
        }
    }

    private fun detectKindFromModels(body: JsonObject?): EndpointKind {
        val data = (body?.get("data") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val owners = data.mapNotNull { it.stringValue("owned_by")?.lowercase() }
        val ids = data.mapNotNull { it.stringValue("id")?.lowercase() }
        return when {
            owners.any { "mlx" in it } || ids.any { "mlx" in it } -> EndpointKind.Mlx
            owners.any { "llama" in it } -> EndpointKind.LlamaCpp
            owners.any { it == "library" || "ollama" in it } -> EndpointKind.Ollama
            else -> EndpointKind.OpenAiCompatible
        }
    }

    private fun mergeEntries(
        fromOpenAi: List<RawModelEntry>,
        fromTags: List<RawModelEntry>,
    ): List<RawModelEntry> {
        if (fromOpenAi.isEmpty()) return fromTags
        if (fromTags.isEmpty()) return fromOpenAi
        val tagById = fromTags.associateBy { it.id }
        val merged = fromOpenAi.map { entry ->
            val tag = tagById[entry.id]
            if (tag == null) entry else entry.copy(metadata = tag.metadata + entry.metadata)
        }
        val seen = merged.mapTo(HashSet()) { it.id }
        return merged + fromTags.filterNot { it.id in seen }
    }

    private fun parseOpenAiModels(body: JsonObject?): List<RawModelEntry> {
        val data = (body?.get("data") as? JsonArray).orEmpty()
        return data.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.stringValue("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val meta = obj["meta"] as? JsonObject
            val caps = obj["capabilities"] as? JsonObject
            val context = meta.intValue("n_ctx")
                ?: obj.intValue("context_length")
                ?: obj.intValue("max_model_len")
            val tools = (caps?.get("tools") as? JsonPrimitive)?.booleanOrNull
                ?: (obj["supports_tools"] as? JsonPrimitive)?.booleanOrNull
            val reasoning = (caps?.get("reasoning") as? JsonPrimitive)?.booleanOrNull
                ?: looksLikeReasoningModel(id)
            val metadata = buildMap {
                obj.stringValue("owned_by")?.let { put("ownedBy", it) }
                obj.stringValue("architecture")?.let { put("architecture", it) }
            }
            RawModelEntry(id, obj.stringValue("owned_by"), context?.takeIf { it > 0 }, tools, reasoning, metadata)
        }
    }

    private fun parseOllamaTags(body: JsonObject?): List<RawModelEntry> {
        val models = (body?.get("models") as? JsonArray).orEmpty()
        return models.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = (obj.stringValue("model") ?: obj.stringValue("name"))?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val details = obj["details"] as? JsonObject
            val meta = buildMap {
                details.stringValue("family")?.let { put("family", it) }
                details.stringValue("parameter_size")?.let { put("parameterSize", it) }
                details.stringValue("quantization_level")?.let { put("quantization", it) }
            }
            RawModelEntry(id, "ollama", supportsReasoning = looksLikeReasoningModel(id), metadata = meta)
        }
    }

    private fun extractOllamaContexts(body: JsonObject?): Map<String, Int> {
        val models = (body?.get("models") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return buildMap {
            models.forEach { entry ->
                val ctx = entry.intValue("context_length")?.takeIf { it > 0 } ?: return@forEach
                entry.stringValue("name")?.let { put(it, ctx) }
                entry.stringValue("model")?.let { put(it, ctx) }
            }
        }
    }

    private fun extractPropsContext(body: JsonObject?): Int? {
        val defaults = body?.get("default_generation_settings") as? JsonObject
        val value = defaults.intValue("n_ctx") ?: body.intValue("n_ctx")
        return value?.takeIf { it > 0 }
    }

    private fun extractPropsToolSupport(body: JsonObject?): Boolean? {
        val caps = body?.get("chat_template_caps") as? JsonObject
        return (caps?.get("supports_tools") as? JsonPrimitive)?.booleanOrNull
    }

    private fun looksLikeReasoningModel(id: String): Boolean {
        val lower = id.lowercase()
        return "qwen" in lower || "deepseek-r" in lower || "r1" in lower || "thinking" in lower || "reason" in lower
    }

    private fun JsonObject?.stringValue(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull

    private fun JsonObject?.intValue(key: String): Int? =
        (this?.get(key) as? JsonPrimitive)?.intOrNull
}
