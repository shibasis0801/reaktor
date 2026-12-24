package dev.shibasis.reaktor.conductor.local.stream

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Reassembles fragmented OpenAI streaming `delta.tool_calls` into complete [StreamToolCall] values.
 *
 * Handles both indexed streaming deltas (llama.cpp, MLX, OpenAI) and Ollama streams that omit or
 * reuse index 0 with distinct call ids.
 */
class ToolCallAssembler {
    private class Slot(
        var id: String? = null,
        var name: String = "",
        val arguments: StringBuilder = StringBuilder(),
    )

    private val slots = LinkedHashMap<Int, Slot>()
    private var nextSyntheticIndex = 0

    fun accept(deltas: List<StreamToolCallDelta>) {
        deltas.forEach(::acceptOne)
    }

    fun hasCalls(): Boolean = slots.values.any { it.name.isNotBlank() }

    fun buildCalls(): List<StreamToolCall> = slots.entries.mapIndexedNotNull { position, (_, slot) ->
        val name = slot.name.trim()
        if (name.isEmpty()) return@mapIndexedNotNull null
        val id = slot.id?.takeIf(String::isNotBlank) ?: "call-$position"
        val raw = slot.arguments.toString().trim()
        decodeToolCall(id, name, raw)
    }

    private fun acceptOne(delta: StreamToolCallDelta) {
        val targetIndex = resolveSlotIndex(delta)
        val slot = slots.getOrPut(targetIndex) { Slot() }
        if (!delta.id.isNullOrBlank()) slot.id = delta.id
        if (!delta.name.isNullOrEmpty()) slot.name += delta.name
        if (!delta.argumentsChunk.isNullOrEmpty()) slot.arguments.append(delta.argumentsChunk)
        nextSyntheticIndex = maxOf(nextSyntheticIndex, targetIndex + 1)
    }

    private fun resolveSlotIndex(delta: StreamToolCallDelta): Int {
        val existing = slots[delta.index]
        val startsDistinctCall = existing != null &&
            !delta.id.isNullOrBlank() &&
            !existing.id.isNullOrBlank() &&
            existing.id != delta.id
        return if (startsDistinctCall) nextSyntheticIndex else delta.index
    }

    private fun decodeToolCall(id: String, name: String, raw: String): StreamToolCall {
        if (raw.isEmpty()) {
            return StreamToolCall(id, name, "{}", JsonObject(emptyMap()))
        }
        val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }
        return parsed.fold(
            onSuccess = { args -> StreamToolCall(id, name, raw, args) },
            onFailure = { error ->
                StreamToolCall(
                    id = id,
                    name = name,
                    rawArguments = raw,
                    arguments = JsonObject(emptyMap()),
                    parseError = error.message ?: "Malformed tool arguments JSON",
                )
            },
        )
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun toAssistantToolCallsJson(calls: List<StreamToolCall>): JsonArray = buildJsonArray {
            calls.forEach { call ->
                addJsonObject {
                    put("id", call.id)
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", call.name)
                        put("arguments", call.rawArguments)
                    }
                }
            }
        }
    }
}
