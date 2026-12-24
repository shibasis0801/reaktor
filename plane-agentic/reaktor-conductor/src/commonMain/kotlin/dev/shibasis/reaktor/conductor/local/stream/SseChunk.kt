package dev.shibasis.reaktor.conductor.local.stream

import dev.shibasis.reaktor.conductor.ReasoningFidelity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** One incremental `delta.tool_calls` fragment emitted over OpenAI-compatible SSE. */
data class StreamToolCallDelta(
    val index: Int,
    val id: String? = null,
    val type: String? = null,
    val name: String? = null,
    val argumentsChunk: String? = null,
)

/** Reassembled function tool call ready for execution after a streaming turn ends. */
data class StreamToolCall(
    val id: String,
    val name: String,
    val rawArguments: String,
    val arguments: JsonObject,
    val parseError: String? = null,
)

/** Token usage summary reported on the final chunk or non-streaming completion payload. */
data class StreamUsage(
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedPromptTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
)

/** Parsed payload from one OpenAI chat completion stream frame or single-shot JSON reply. */
data class StreamChunk(
    val model: String? = null,
    val textDelta: String? = null,
    val reasoningDelta: String? = null,
    val reasoningFidelity: ReasoningFidelity? = null,
    val toolCallDeltas: List<StreamToolCallDelta> = emptyList(),
    val finishReason: String? = null,
    val usage: StreamUsage? = null,
)

/** Line-level decoding result for a Server-Sent Events (SSE) stream. */
sealed interface SseFrame {
    data class Chunk(val chunk: StreamChunk) : SseFrame
    data object Done : SseFrame
    data object Ignore : SseFrame
    data class Malformed(val rawPayload: String, val reason: String) : SseFrame
}

/**
 * Pure OpenAI-compatible SSE and JSON chunk parser supporting Ollama, llama.cpp, MLX, and
 * standard OpenAI Chat Completions streaming payloads.
 */
object SseLineParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseLine(line: String): SseFrame {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(":")) return SseFrame.Ignore
        if (!trimmed.startsWith("data:")) return SseFrame.Ignore
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty()) return SseFrame.Ignore
        if (payload == "[DONE]") return SseFrame.Done
        return parseChunkJson(payload)
    }

    fun parseChunkJson(payload: String): SseFrame {
        val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrElse { error ->
            return SseFrame.Malformed(payload.take(200), error.message ?: "Invalid JSON chunk")
        }
        return SseFrame.Chunk(decodeCompletionObject(root, streaming = true))
    }

    fun parseNonStreamingJson(payload: String): StreamChunk {
        val root = json.parseToJsonElement(payload).jsonObject
        return decodeCompletionObject(root, streaming = false)
    }

    private fun decodeCompletionObject(root: JsonObject, streaming: Boolean): StreamChunk {
        val model = root.stringValue("model")
        val usage = parseUsage(root["usage"] as? JsonObject)
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val containerKey = if (streaming) "delta" else "message"
        val body = (choice?.get(containerKey) as? JsonObject) ?: (choice?.get("message") as? JsonObject)
        val (reasoning, fidelity) = extractReasoning(body)
        val toolCalls = parseToolCallDeltas(body?.get("tool_calls") as? JsonArray)
        return StreamChunk(
            model = model,
            textDelta = body.stringValue("content")?.takeIf(String::isNotEmpty),
            reasoningDelta = reasoning,
            reasoningFidelity = fidelity,
            toolCallDeltas = toolCalls,
            finishReason = choice.stringValue("finish_reason"),
            usage = usage,
        )
    }

    private fun extractReasoning(body: JsonObject?): Pair<String?, ReasoningFidelity?> {
        val thinking = body.stringValue("reasoning_content")?.takeIf(String::isNotEmpty)
        if (thinking != null) return thinking to ReasoningFidelity.Thinking
        val summary = body.stringValue("reasoning")?.takeIf(String::isNotEmpty)
        if (summary != null) return summary to ReasoningFidelity.Summary
        return null to null
    }

    private fun parseToolCallDeltas(array: JsonArray?): List<StreamToolCallDelta> {
        if (array == null || array.isEmpty()) return emptyList()
        return array.mapIndexedNotNull { fallbackIndex, element ->
            val obj = element as? JsonObject ?: return@mapIndexedNotNull null
            val fn = obj["function"] as? JsonObject
            val rawArgs = when (val argElement = fn?.get("arguments")) {
                is JsonPrimitive -> argElement.contentOrNull
                is JsonObject -> argElement.toString()
                else -> null
            }
            StreamToolCallDelta(
                index = (obj["index"] as? JsonPrimitive)?.intOrNull ?: fallbackIndex,
                id = obj.stringValue("id"),
                type = obj.stringValue("type"),
                name = fn.stringValue("name"),
                argumentsChunk = rawArgs,
            )
        }
    }

    private fun parseUsage(usage: JsonObject?): StreamUsage? {
        if (usage == null) return null
        val promptDetails = usage["prompt_tokens_details"] as? JsonObject
        val completionDetails = usage["completion_tokens_details"] as? JsonObject
        val prompt = usage.longValue("prompt_tokens")
        val completion = usage.longValue("completion_tokens")
        val cached = promptDetails.longValue("cached_tokens")
        val reasoning = completionDetails.longValue("reasoning_tokens")
        if (prompt == 0L && completion == 0L && cached == 0L && reasoning == 0L) return null
        return StreamUsage(
            promptTokens = prompt,
            completionTokens = completion,
            cachedPromptTokens = cached,
            reasoningTokens = reasoning,
        )
    }

    private fun JsonObject?.stringValue(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull

    private fun JsonObject?.longValue(key: String): Long =
        (this?.get(key) as? JsonPrimitive)?.longOrNull ?: 0L
}
