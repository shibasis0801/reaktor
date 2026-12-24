package dev.shibasis.reaktor.telemetry.genai

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanCreationAction
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.Tracer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** OpenTelemetry `gen_ai.*` semantic convention attribute keys. */
object GenAiAttributes {
    const val SYSTEM = "gen_ai.system"
    const val OPERATION_NAME = "gen_ai.operation.name"
    const val REQUEST_MODEL = "gen_ai.request.model"
    const val RESPONSE_MODEL = "gen_ai.response.model"
    const val RESPONSE_ID = "gen_ai.response.id"
    const val RESPONSE_FINISH_REASONS = "gen_ai.response.finish_reasons"
    const val USAGE_INPUT_TOKENS = "gen_ai.usage.input_tokens"
    const val USAGE_OUTPUT_TOKENS = "gen_ai.usage.output_tokens"
    const val USAGE_TOTAL_TOKENS = "gen_ai.usage.total_tokens"
    const val USAGE_CACHE_READ_INPUT_TOKENS = "gen_ai.usage.cache_read.input_tokens"
    const val USAGE_CACHE_CREATION_INPUT_TOKENS = "gen_ai.usage.cache_creation.input_tokens"
    const val TIME_TO_FIRST_TOKEN_MS = "gen_ai.server.time_to_first_token_ms"
    const val REQUEST_MAX_TOKENS = "gen_ai.request.max_tokens"
    const val REQUEST_TEMPERATURE = "gen_ai.request.temperature"
    const val REQUEST_TOP_P = "gen_ai.request.top_p"
    const val AGENT_ID = "gen_ai.agent.id"
    const val AGENT_NAME = "gen_ai.agent.name"
    const val CONVERSATION_ID = "gen_ai.conversation.id"
    const val TOOL_NAME = "gen_ai.tool.name"
    const val TOOL_CALL_ID = "gen_ai.tool.call.id"
    const val GATEWAY_ID = "gen_ai.gateway.id"
    const val PROVIDER_NAME = "gen_ai.provider.name"
    const val FALLBACK_USED = "gen_ai.fallback.used"
    const val COST_USD = "gen_ai.cost.usd"
    const val ERROR_TYPE = "error.type"
    const val GRAPH_DIGEST = "reaktor.graph.digest"
    const val NODE_ID = "reaktor.node.id"
    const val DURATION_NANOS = "reaktor.duration.nanos"
    const val CANCELLED = "reaktor.cancelled"
}

enum class GenAiOperation(val wireName: String) {
    CHAT("chat"),
    EMBEDDINGS("embeddings"),
    INVOKE_AGENT("invoke_agent"),
    EXECUTE_TOOL("execute_tool"),
}

data class GenAiCallSpec(
    val system: String,
    val operation: GenAiOperation,
    val requestModel: String,
    val maxTokens: Long? = null,
    val temperature: Double? = null,
    val topP: Double? = null,
    val agentId: String? = null,
    val agentName: String? = null,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val gatewayId: String? = null,
    val conversationId: String? = null,
    val graphDigest: String? = null,
    val nodeId: String? = null,
)

data class GenAiCallOutcome(
    val responseModel: String? = null,
    val responseId: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val finishReasons: List<String> = emptyList(),
    val providerName: String? = null,
    val fallbackUsed: Boolean = false,
    val costUsd: Double? = null,
    val totalTokens: Long? = null,
    val cacheReadInputTokens: Long? = null,
    val cacheCreationInputTokens: Long? = null,
    val timeToFirstTokenMs: Double? = null,
)

@OptIn(ExperimentalApi::class)
private class ActiveGenAiSpan(val span: Span) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveGenAiSpan>
}

/**
 * Traces an LLM or agent call with OpenTelemetry `gen_ai.*` semantic attributes, parent span propagation,
 * monotonic duration recording, and PII-safe failure classification (never logging prompt or exception text).
 */
@OptIn(ExperimentalApi::class)
suspend fun <T> Tracer.traceGenAiCall(
    spec: GenAiCallSpec,
    extractOutcome: (T) -> GenAiCallOutcome = { GenAiCallOutcome() },
    parentContext: Context? = null,
    block: suspend (Span) -> T,
): T {
    val started = TimeSource.Monotonic.markNow()
    val resolvedParent = parentContext ?: currentCoroutineContext()[ActiveGenAiSpan]?.span
        ?.takeIf { it.spanContext.isValid }
        ?.let(rootContext()::storeSpan)
    val span = startSpan(
        name = "${spec.operation.wireName} ${spec.requestModel}".trim(),
        parentContext = resolvedParent,
        spanKind = spanKindFor(spec.operation),
    ) {
        applySpecAttributes(spec)
    }
    return try {
        runCatchingCancellable { withContext(ActiveGenAiSpan(span)) { block(span) } }
            .onSuccess { result ->
                span.applyOutcomeAttributes(extractOutcome(result))
                span.setStatus(StatusData.Ok)
            }
            .onFailure { failure ->
                val errorType = failure::class.simpleName ?: "Throwable"
                span.setStringAttribute(GenAiAttributes.ERROR_TYPE, errorType)
                span.setStatus(StatusData.Error(errorType))
            }
            .getOrThrow()
    } catch (cancelled: CancellationException) {
        span.setBooleanAttribute(GenAiAttributes.CANCELLED, true)
        throw cancelled
    } finally {
        span.setLongAttribute(GenAiAttributes.DURATION_NANOS, started.elapsedNow().inWholeNanoseconds)
        span.end()
    }
}

@OptIn(ExperimentalApi::class)
private fun spanKindFor(operation: GenAiOperation): SpanKind = when (operation) {
    GenAiOperation.CHAT, GenAiOperation.EMBEDDINGS -> SpanKind.CLIENT
    GenAiOperation.INVOKE_AGENT, GenAiOperation.EXECUTE_TOOL -> SpanKind.INTERNAL
}

@OptIn(ExperimentalApi::class)
private fun SpanCreationAction.applySpecAttributes(spec: GenAiCallSpec) {
    setStringAttribute(GenAiAttributes.SYSTEM, spec.system)
    setStringAttribute(GenAiAttributes.OPERATION_NAME, spec.operation.wireName)
    setStringAttribute(GenAiAttributes.REQUEST_MODEL, spec.requestModel)
    spec.maxTokens?.let { setLongAttribute(GenAiAttributes.REQUEST_MAX_TOKENS, it) }
    spec.temperature?.let { setDoubleAttribute(GenAiAttributes.REQUEST_TEMPERATURE, it) }
    spec.topP?.let { setDoubleAttribute(GenAiAttributes.REQUEST_TOP_P, it) }
    setIfPresent(GenAiAttributes.AGENT_ID, spec.agentId)
    setIfPresent(GenAiAttributes.AGENT_NAME, spec.agentName)
    setIfPresent(GenAiAttributes.TOOL_NAME, spec.toolName)
    setIfPresent(GenAiAttributes.TOOL_CALL_ID, spec.toolCallId)
    setIfPresent(GenAiAttributes.GATEWAY_ID, spec.gatewayId)
    setIfPresent(GenAiAttributes.CONVERSATION_ID, spec.conversationId)
    setIfPresent(GenAiAttributes.GRAPH_DIGEST, spec.graphDigest)
    setIfPresent(GenAiAttributes.NODE_ID, spec.nodeId)
}

@OptIn(ExperimentalApi::class)
private fun SpanCreationAction.setIfPresent(key: String, value: String?) {
    value?.takeIf(String::isNotBlank)?.let { setStringAttribute(key, it) }
}

@OptIn(ExperimentalApi::class)
private fun Span.applyOutcomeAttributes(outcome: GenAiCallOutcome) {
    outcome.responseModel?.takeIf(String::isNotBlank)?.let { setStringAttribute(GenAiAttributes.RESPONSE_MODEL, it) }
    outcome.responseId?.takeIf(String::isNotBlank)?.let { setStringAttribute(GenAiAttributes.RESPONSE_ID, it) }
    outcome.inputTokens?.let { setLongAttribute(GenAiAttributes.USAGE_INPUT_TOKENS, it) }
    outcome.outputTokens?.let { setLongAttribute(GenAiAttributes.USAGE_OUTPUT_TOKENS, it) }
    val resolvedTotal = outcome.totalTokens ?: computeTotalTokens(outcome.inputTokens, outcome.outputTokens)
    resolvedTotal?.let { setLongAttribute(GenAiAttributes.USAGE_TOTAL_TOKENS, it) }
    outcome.cacheReadInputTokens?.let { setLongAttribute(GenAiAttributes.USAGE_CACHE_READ_INPUT_TOKENS, it) }
    outcome.cacheCreationInputTokens?.let { setLongAttribute(GenAiAttributes.USAGE_CACHE_CREATION_INPUT_TOKENS, it) }
    outcome.timeToFirstTokenMs?.let { setDoubleAttribute(GenAiAttributes.TIME_TO_FIRST_TOKEN_MS, it) }
    if (outcome.finishReasons.isNotEmpty()) {
        setStringListAttribute(GenAiAttributes.RESPONSE_FINISH_REASONS, outcome.finishReasons)
    }
    outcome.providerName?.takeIf(String::isNotBlank)?.let { setStringAttribute(GenAiAttributes.PROVIDER_NAME, it) }
    if (outcome.fallbackUsed) setBooleanAttribute(GenAiAttributes.FALLBACK_USED, true)
    outcome.costUsd?.let { setDoubleAttribute(GenAiAttributes.COST_USD, it) }
}

private fun computeTotalTokens(input: Long?, output: Long?): Long? =
    if (input != null && output != null) input + output else null
