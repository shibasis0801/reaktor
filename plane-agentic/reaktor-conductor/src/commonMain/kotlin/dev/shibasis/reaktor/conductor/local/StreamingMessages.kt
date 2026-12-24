package dev.shibasis.reaktor.conductor.local

import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.local.stream.StreamToolCall
import dev.shibasis.reaktor.conductor.local.stream.ToolCallAssembler
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Pure OpenAI chat payload builders and turn heuristics shared across local streaming runtimes.
 */
internal object StreamingMessages {
    const val MAX_COMPLETION_TOKENS: Int = 16_384
    const val CONTINUATION_NUDGE: String =
        "Continue with your next tool call or provide your complete final answer now."
    const val CHARS_PER_TOKEN: Long = 3L
    const val WINDOW_SHARE: Double = 0.85

    fun systemInstructions(agent: AgentSpec, workspaceName: String): String = buildString {
        if (agent.instructions.isNotBlank()) {
            appendLine(agent.instructions.trim())
            appendLine()
        }
        append("You are working in the repository $workspaceName. ")
        append("Read it with read_file, search and list; those tools see only this repository. ")
        append("Search for specific identifiers and narrow with a glob: tool outputs persist in context. ")
        append("You cannot edit files or run commands, so state exact changes and locations. ")
        append("Ground every claim in files and lines you read, and state plainly when something was not checked.")
    }

    fun chatBody(
        model: String,
        messages: List<JsonObject>,
        tools: JsonArray,
        agent: AgentSpec,
        stream: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("max_tokens", MAX_COMPLETION_TOKENS)
        put("messages", JsonArray(messages))
        if (tools.isNotEmpty()) put("tools", tools)
        put("stream", stream)
        if (stream) {
            putJsonObject("stream_options") {
                put("include_usage", true)
            }
        }
        agent.effort?.let { put("reasoning_effort", it.value) }
    }

    fun roleMessage(role: String, content: String): JsonObject = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    fun assistantToolMessage(
        content: String,
        reasoningContent: String?,
        calls: List<StreamToolCall>,
    ): JsonObject = buildJsonObject {
        put("role", "assistant")
        put("content", content)
        reasoningContent?.takeIf(String::isNotBlank)?.let { put("reasoning_content", it) }
        put("tool_calls", ToolCallAssembler.toAssistantToolCallsJson(calls))
    }

    fun assistantReplyMessage(content: String, reasoningContent: String?): JsonObject = buildJsonObject {
        put("role", "assistant")
        put("content", content)
        reasoningContent?.takeIf(String::isNotBlank)?.let { put("reasoning_content", it) }
    }

    fun toolResultMessage(callId: String, output: String): JsonObject = buildJsonObject {
        put("role", "tool")
        put("tool_call_id", callId)
        put("content", output)
    }

    fun estimateTokens(reportedPromptTokens: Long, messages: List<JsonObject>): Long {
        val approx = messages.sumOf { it.toString().length.toLong() } / CHARS_PER_TOKEN
        return maxOf(reportedPromptTokens, approx)
    }

    fun isUnfinishedNarration(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 160) return false
        val lower = trimmed.lowercase()
        return lower.startsWith("now let me ") ||
            lower.startsWith("let me inspect ") ||
            lower.startsWith("let me check ") ||
            lower.startsWith("let me read ") ||
            trimmed.endsWith(":")
    }
}
