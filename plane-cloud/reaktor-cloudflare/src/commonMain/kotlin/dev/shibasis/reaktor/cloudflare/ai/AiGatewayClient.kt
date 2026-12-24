package dev.shibasis.reaktor.cloudflare.ai

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloudflare.access.authorizedTenant
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable

@Serializable
data class AiModelRoute(
    val id: String,
    val provider: String,
    val model: String,
    val costPer1kInputTokensUsd: Double,
    val costPer1kOutputTokensUsd: Double,
    val supportsStreaming: Boolean = true,
) {
    init {
        require(id.isNotBlank()) { "Route id must not be blank" }
        require(provider.isNotBlank()) { "Route provider must not be blank" }
        require(model.isNotBlank()) { "Route model must not be blank" }
        require(costPer1kInputTokensUsd.isFinite() && costPer1kOutputTokensUsd.isFinite())
        require(costPer1kInputTokensUsd > 0.0 || costPer1kOutputTokensUsd > 0.0) { "Route pricing required" }
        require(costPer1kInputTokensUsd >= 0.0 && costPer1kOutputTokensUsd >= 0.0) {
            "Token costs must be non-negative"
        }
    }

    fun estimateCostUsd(inputTokens: Long, outputTokens: Long): Double =
        (inputTokens.coerceAtLeast(0L) / 1_000.0) * costPer1kInputTokensUsd +
            (outputTokens.coerceAtLeast(0L) / 1_000.0) * costPer1kOutputTokensUsd
}

@Serializable
data class AiSpendCap(
    val maxRequestUsd: Double,
    val maxSessionUsd: Double,
    val maxTokensPerRequest: Int = 4_096,
) {
    init {
        require(maxRequestUsd >= 0.0 && maxRequestUsd.isFinite()) { "maxRequestUsd must be finite and non-negative" }
        require(maxSessionUsd >= maxRequestUsd && maxSessionUsd.isFinite()) { "maxSessionUsd must be >= maxRequestUsd" }
        require(maxTokensPerRequest > 0) { "maxTokensPerRequest must be positive" }
    }
}

@Serializable
data class AiChatMessage(
    val role: String,
    val content: String,
)

@Serializable
data class AiChatRequest(
    val messages: List<AiChatMessage>,
    val temperature: Double = 0.7,
    val maxTokens: Int = 512,
    val tenantId: String? = null,
    val operation: String = "chat",
) {
    init {
        require(messages.isNotEmpty()) { "At least one chat message is required" }
        require(maxTokens > 0) { "maxTokens must be positive" }
    }

    fun estimatedInputTokens(): Long =
        messages.sumOf { it.content.encodeToByteArray().size + it.role.length + 4L }
}

@Serializable
data class AiInvocationOutput(
    val text: String,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val responseId: String? = null,
    val finishReasons: List<String> = listOf("stop"),
)

@Serializable
data class AiChatResponse(
    val text: String,
    val routeId: String,
    val provider: String,
    val model: String,
    val fallbackUsed: Boolean,
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: Double,
    val responseId: String? = null,
    val finishReasons: List<String> = emptyList(),
)

@Serializable
data class AiStreamChunk(
    val delta: String,
    val done: Boolean = false,
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val finishReason: String? = null,
)

data class GenAiTelemetryEvent(
    val gatewayId: String,
    val provider: String,
    val operation: String,
    val requestModel: String,
    val responseModel: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: Double,
    val fallbackUsed: Boolean,
    val finishReasons: List<String>,
    val succeeded: Boolean,
    val errorKind: String? = null,
) {
    /** Returns OpenTelemetry `gen_ai.*` semantic convention attributes. */
    fun toOtelAttributes(): Map<String, Any> = buildMap {
        put("gen_ai.system", provider)
        put("gen_ai.provider.name", provider)
        put("gen_ai.operation.name", operation)
        put("gen_ai.request.model", requestModel)
        put("gen_ai.response.model", responseModel)
        put("gen_ai.usage.input_tokens", inputTokens)
        put("gen_ai.usage.output_tokens", outputTokens)
        put("gen_ai.gateway.id", gatewayId)
        put("gen_ai.fallback.used", fallbackUsed)
        put("gen_ai.cost.usd", costUsd)
        if (finishReasons.isNotEmpty()) put("gen_ai.response.finish_reasons", finishReasons)
        if (errorKind != null) put("error.type", errorKind)
    }
}

fun interface GenAiTelemetryHook {
    fun record(event: GenAiTelemetryEvent)
}

interface AiModelInvoker {
    suspend fun complete(route: AiModelRoute, request: AiChatRequest): AiInvocationOutput
    fun stream(route: AiModelRoute, request: AiChatRequest): Flow<AiStreamChunk>
}

class AiSpendCapExceededException(message: String) : IllegalStateException(message)

class AiRoutingExhaustedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Workers AI client with deterministic route fallbacks, hard per-request/session spend caps,
 * streaming support, and OpenTelemetry `gen_ai.*` telemetry hooks.
 */
class AiGatewayClient internal constructor(
    val gatewayId: String,
    val primary: AiModelRoute,
    fallbacks: List<AiModelRoute>,
    private val session: SpendSession,
    private val invoker: AiModelInvoker,
    private val telemetryHook: GenAiTelemetryHook?,
    private val auth: AuthContext?,
) {
    constructor(
        gatewayId: String,
        primary: AiModelRoute,
        fallbacks: List<AiModelRoute> = emptyList(),
        spendCap: AiSpendCap,
        invoker: AiModelInvoker,
        telemetryHook: GenAiTelemetryHook? = null,
        auth: AuthContext,
    ) : this(gatewayId, primary, fallbacks, SpendSession(spendCap), invoker, telemetryHook, auth)

    private val routes = listOf(primary) + fallbacks
    val fallbacks: List<AiModelRoute> get() = routes.drop(1)
    val spendCap: AiSpendCap get() = session.cap
    val totalSpentUsd: Double get() = session.spentUsd
    val remainingBudgetUsd: Double get() = session.remainingUsd

    init {
        require(gatewayId.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        require(routes.distinctBy { it.id }.size == routes.size)
    }

    private fun bind(request: AiChatRequest): AiChatRequest {
        val tenant = auth?.authorizedTenant("ai:invoke")?.value
        require(request.tenantId == null || request.tenantId == tenant) { "Tenant mismatch" }
        require(request.operation in setOf("chat", "classify", "vision"))
        require(request.temperature.isFinite())
        session.checkUsage(0.0, 0L, request.maxTokens)
        return request.copy(messages = request.messages.toList(), tenantId = tenant)
    }

    suspend fun complete(request: AiChatRequest): AiChatResponse {
        val bound = bind(request)
        for (route in routes) {
            val attempt = Attempt(route, bound)
            val output = attempt.invoke {
                val reply = invoker.complete(route, bound)
                attempt.record(reply.inputTokens, reply.outputTokens, reply.text, reply.finishReasons)
                reply
            } ?: continue
            return AiChatResponse(
                output.text, route.id, route.provider, route.model, route != primary,
                attempt.input, attempt.output, attempt.cost, output.responseId, output.finishReasons,
            )
        }
        throw AiRoutingExhaustedException("All AI routes failed")
    }

    fun stream(request: AiChatRequest): Flow<AiStreamChunk> = flow {
        val bound = bind(request)
        for (route in routes.filter(AiModelRoute::supportsStreaming)) {
            val attempt = Attempt(route, bound)
            val success = attempt.invoke {
                var finished = false
                invoker.stream(route, bound).collect { chunk ->
                    check(!finished) { "AI stream continued after completion" }
                    attempt.record(
                        chunk.inputTokens, chunk.outputTokens, chunk.delta, listOfNotNull(chunk.finishReason),
                    )
                    finished = chunk.done
                    emit(chunk)
                }
                check(finished) { "Incomplete AI stream" }
                true
            }
            if (success == true) return@flow
        }
        throw AiRoutingExhaustedException("No streaming AI route succeeded")
    }

    private inner class Attempt(val route: AiModelRoute, val request: AiChatRequest) {
        var input = request.estimatedInputTokens()
        var output = 0L
        private var received = false
        private var reasons = emptyList<String>()
        val cost: Double get() = if (received) route.estimateCostUsd(input, output) else 0.0

        fun record(prompt: Long, generated: Long, text: String, finish: List<String>) {
            received = true
            require(prompt >= 0 && generated >= 0) { "Invalid AI usage" }
            if (prompt > 0) input = prompt
            output = if (generated > 0) generated else output + (text.length + 3L) / 4L
            reasons = finish.filter { it in setOf("stop", "length", "tool_calls", "content_filter") }
            session.checkUsage(cost, output, request.maxTokens)
            if (cost > session.remainingUsd + estimate) throw AiSpendCapExceededException("AI session exceeded")
        }

        private val estimate = route.estimateCostUsd(input, request.maxTokens.toLong())

        suspend fun <T : Any> invoke(block: suspend () -> T): T? {
            val result = runCatchingCancellable { session.reserved(estimate, { cost }, block) }
            val failure = result.exceptionOrNull()
            val event = GenAiTelemetryEvent(
                gatewayId, route.provider, request.operation, primary.model, route.model,
                if (received) input else 0L, output, cost, route != primary, reasons, result.isSuccess,
                if (failure == null) null else "invocation_failed",
            )
            runCatchingCancellable { telemetryHook?.record(event) }
            if (failure != null && (received || failure is AiSpendCapExceededException)) throw failure
            return result.getOrNull()
        }
    }
}

typealias AiGateway = AiGatewayClient
