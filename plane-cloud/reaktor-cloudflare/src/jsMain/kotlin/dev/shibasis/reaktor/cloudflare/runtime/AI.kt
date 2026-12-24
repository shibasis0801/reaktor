package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.cloudflare.ai.AiChatMessage
import dev.shibasis.reaktor.cloudflare.ai.AiChatRequest
import dev.shibasis.reaktor.cloudflare.ai.AiGateway
import dev.shibasis.reaktor.cloudflare.ai.AiGatewayClient
import dev.shibasis.reaktor.cloudflare.ai.AiInvocationOutput
import dev.shibasis.reaktor.cloudflare.ai.AiModelInvoker
import dev.shibasis.reaktor.cloudflare.ai.AiModelRoute
import dev.shibasis.reaktor.cloudflare.ai.AiSpendCap
import dev.shibasis.reaktor.cloudflare.ai.AiStreamChunk
import dev.shibasis.reaktor.cloudflare.ai.GenAiTelemetryHook
import dev.shibasis.reaktor.cloudflare.ai.SpendSession
import kotlinx.coroutines.await
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise

internal external interface RawWorkersAI {
    fun run(model: String, inputs: dynamic, options: dynamic): Promise<dynamic>
}

class WorkersAI internal constructor(private val raw: RawWorkersAI, private val bindingName: String? = null) {
    private val serviceSession = SpendSession(AiSpendCap(1.0, 10.0))

    suspend fun textGeneration(
        model: String,
        systemPrompt: String,
        userMessage: String,
        temperature: Double = 0.7,
        maxTokens: Int? = null,
    ): String = service(model).complete(
        AiChatRequest(
            listOf(AiChatMessage("system", systemPrompt), AiChatMessage("user", userMessage)),
            temperature,
            maxTokens ?: 512,
        ),
    ).text

    suspend fun embed(
        model: String,
        texts: List<String>,
        timeoutMillis: Long = DefaultAiTimeoutMillis,
    ): List<List<Double>> {
        require(model.isNotBlank()) { "Embedding model must not be blank" }
        if (texts.isEmpty()) return emptyList()
        require(texts.size <= MaxEmbedBatchSize) { "Embedding batch exceeds limit of $MaxEmbedBatchSize texts" }
        return bindingWrite(bindingName, "embed") {
            val options = js("({gateway: {skipCache: true, collectLog: false}})")
            options.gateway.id = ServiceGateway
            val inputs = js("({})")
            inputs.text = texts.toTypedArray()
            val result = raw.run(model, inputs, options).awaitWithTimeout(timeoutMillis)
            parseEmbeddingVectors(result, texts.size)
        }
    }

    suspend fun isSafe(text: String): Boolean = llamaGuardClassify(text) == "safe"

    suspend fun llamaGuardClassify(text: String): String =
        service("@cf/meta/llama-guard-3-8b").complete(
            AiChatRequest(listOf(AiChatMessage("user", text)), maxTokens = GuardTokens, operation = "classify"),
        ).text.trim()

    suspend fun describeImage(
        bytes: ByteArray,
        prompt: String,
        model: String = "@cf/llava-hf/llava-1.5-7b-hf",
        maxTokens: Int = 64,
        timeoutMillis: Long = DefaultAiTimeoutMillis,
    ): String = service(model, bytes, timeoutMillis).complete(
        AiChatRequest(listOf(AiChatMessage("user", prompt)), maxTokens = maxTokens, operation = "vision"),
    ).text.trim()

    /** Binding-owned service operations share a budget. These rates are policy reserves, not provider prices. */
    private fun service(
        model: String,
        image: ByteArray? = null,
        timeoutMillis: Long = DefaultAiTimeoutMillis,
    ): AiGateway = AiGatewayClient(
        gatewayId = ServiceGateway,
        primary = AiModelRoute(model, "workers-ai", model, 0.01, 0.05, supportsStreaming = false),
        fallbacks = emptyList(),
        session = serviceSession,
        invoker = WorkersAiModelInvoker(raw, bindingName, ServiceGateway, image, timeoutMillis),
        telemetryHook = null,
        auth = null,
    )

    fun asAiGateway(
        gatewayId: String,
        primary: AiModelRoute,
        fallbacks: List<AiModelRoute> = emptyList(),
        spendCap: AiSpendCap,
        auth: AuthContext,
        telemetryHook: GenAiTelemetryHook? = null,
    ): AiGateway = asAiGateway(
        WorkersAiGatewayConfig(
            gatewayId = gatewayId,
            primary = primary,
            fallbacks = fallbacks,
            spendCap = spendCap,
            auth = auth,
            telemetryHook = telemetryHook,
        ),
    )

    fun asAiGateway(
        gatewayId: String,
        primary: AiModelRoute,
        spendCap: AiSpendCap,
        auth: AuthContext,
        collectLog: Boolean,
        metadata: Map<String, String> = emptyMap(),
    ): AiGateway = asAiGateway(
        WorkersAiGatewayConfig(
            gatewayId = gatewayId,
            primary = primary,
            spendCap = spendCap,
            auth = auth,
            collectLog = collectLog,
            metadata = metadata,
        ),
    )

    fun asAiGateway(config: WorkersAiGatewayConfig): AiGateway = AiGatewayClient(
        gatewayId = config.gatewayId,
        primary = config.primary,
        fallbacks = config.fallbacks,
        spendCap = config.spendCap,
        invoker = WorkersAiModelInvoker(
            raw = raw,
            bindingName = bindingName,
            gatewayId = config.gatewayId,
            collectLog = config.collectLog,
            metadata = config.metadata,
        ),
        telemetryHook = config.telemetryHook,
        auth = config.auth,
    )

    fun modelInvoker(
        gatewayId: String,
        collectLog: Boolean = false,
        timeoutMillis: Long = DefaultAiTimeoutMillis,
        metadata: Map<String, String> = emptyMap(),
    ): AiModelInvoker = WorkersAiModelInvoker(
        raw = raw,
        bindingName = bindingName,
        gatewayId = gatewayId,
        timeoutMillis = timeoutMillis,
        collectLog = collectLog,
        metadata = metadata,
    )
}

data class WorkersAiGatewayConfig(
    val gatewayId: String,
    val primary: AiModelRoute,
    val fallbacks: List<AiModelRoute> = emptyList(),
    val spendCap: AiSpendCap,
    val auth: AuthContext,
    val telemetryHook: GenAiTelemetryHook? = null,
    val collectLog: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
)

class WorkersAiModelInvoker internal constructor(
    private val raw: RawWorkersAI,
    private val bindingName: String?,
    private val gatewayId: String,
    private val image: ByteArray? = null,
    private val timeoutMillis: Long = DefaultAiTimeoutMillis,
    private val collectLog: Boolean = false,
    private val metadata: Map<String, String> = emptyMap(),
) : AiModelInvoker {
    private suspend fun run(model: String, request: AiChatRequest, streaming: Boolean): dynamic =
        bindingWrite(bindingName, "run") {
            val options = js("({gateway: {skipCache: true}})")
            options.gateway.id = gatewayId
            options.gateway.collectLog = collectLog
            if (metadata.isNotEmpty()) {
                val meta = js("({})")
                for ((key, value) in metadata) meta[key] = value
                options.gateway.metadata = meta
            }
            val inputs = js("({})")
            if (image != null) {
                inputs.image = IntArray(image.size) { image[it].toInt() and 0xFF }
                inputs.prompt = request.messages.single().content
            } else {
                inputs.messages = request.messages.map { message ->
                    val obj = js("({})")
                    obj.role = message.role
                    obj.content = message.content
                    obj
                }.toTypedArray()
                if (request.operation == "chat") inputs.temperature = request.temperature
            }
            inputs.max_tokens = request.maxTokens
            if (streaming) inputs.stream = true
            raw.run(model, inputs, options).awaitWithTimeout(timeoutMillis)
        }

    override suspend fun complete(route: AiModelRoute, request: AiChatRequest): AiInvocationOutput {
        val result = run(route.model, request, false)
        val text = result.description as? String ?: result.response as? String ?: error("Missing AI response")
        return AiInvocationOutput(
            text = text,
            inputTokens = (result.usage?.prompt_tokens as? Number)?.toLong() ?: request.estimatedInputTokens(),
            outputTokens = (result.usage?.completion_tokens as? Number)?.toLong() ?: 0L,
        )
    }

    override fun stream(route: AiModelRoute, request: AiChatRequest): Flow<AiStreamChunk> = flow {
        val reader = run(route.model, request, true).getReader()
        val decoder = js("new TextDecoder('utf-8', {fatal: true})")
        var pending = ""
        try {
            while (true) {
                val part = reader.read().unsafeCast<Promise<dynamic>>().awaitWithTimeout(timeoutMillis)
                check(part.done != true) { "Truncated AI stream" }
                pending += decoder.decode(part.value, js("({stream:true})")) as String
                val lines = pending.split('\n')
                pending = lines.last()
                check(pending.length <= 1_048_576) { "Oversized AI stream event" }
                for (line in lines.dropLast(1)) {
                    val chunk = parseEvent(line) ?: continue
                    emit(chunk)
                    if (chunk.done) return@flow
                }
            }
        } finally {
            try {
                reader.cancel().unsafeCast<Promise<dynamic>>().await()
            } finally {
                reader.releaseLock()
            }
        }
    }
}

private fun parseEvent(line: String): AiStreamChunk? {
    if (!line.startsWith("data:")) return null
    val data = line.substringAfter(':').trim()
    if (data == "[DONE]") return AiStreamChunk("", done = true, finishReason = "stop")
    val event = JSON.parse<dynamic>(data)
    check(event.error == null) { "AI stream failed" }
    val first = if (event.choices == null) null else event.choices[0]
    val delta = event.response as? String ?: first?.delta?.content as? String
    check(delta != null || event.usage != null || event.choices != null) { "Invalid AI stream event" }
    return AiStreamChunk(
        delta = delta.orEmpty(),
        inputTokens = (event.usage?.prompt_tokens as? Number)?.toLong() ?: 0L,
        outputTokens = (event.usage?.completion_tokens as? Number)?.toLong() ?: 0L,
    )
}

private const val ServiceGateway = "reaktor"

private suspend fun <T> Promise<T>.awaitWithTimeout(timeoutMillis: Long): T =
    suspendCancellableCoroutine { continuation ->
        var settled = false
        val timer = js("setTimeout")(
            {
                if (!settled) {
                    settled = true
                    continuation.resumeWithException(
                        IllegalStateException("Workers AI request timed out after ${timeoutMillis}ms"),
                    )
                }
            },
            timeoutMillis.toInt(),
        )
        continuation.invokeOnCancellation {
            if (!settled) {
                settled = true
                js("clearTimeout")(timer)
            }
        }
        then(
            onFulfilled = { value ->
                if (!settled) {
                    settled = true
                    js("clearTimeout")(timer)
                    continuation.resume(value)
                }
            },
            onRejected = { error ->
                if (!settled) {
                    settled = true
                    js("clearTimeout")(timer)
                    continuation.resumeWithException(error)
                }
            },
        )
    }

private const val GuardTokens = 16
private const val MaxEmbedBatchSize = 100
private const val DefaultAiTimeoutMillis = 20_000L

private fun parseEmbeddingVectors(result: dynamic, expectedCount: Int): List<List<Double>> {
    val rawData = result?.data
    check(rawData != null && js("Array.isArray(rawData)").unsafeCast<Boolean>()) {
        "Missing embedding data array"
    }
    val rows = rawData.unsafeCast<Array<dynamic>>()
    check(rows.size == expectedCount) {
        "Embedding count mismatch: expected $expectedCount, got ${rows.size}"
    }
    return rows.map { row ->
        check(row != null && js("Array.isArray(row)").unsafeCast<Boolean>()) {
            "Invalid embedding vector row"
        }
        val values = row.unsafeCast<Array<dynamic>>().map { item ->
            val num = (item as? Number)?.toDouble()
            check(num != null && num.isFinite()) { "Embedding vector contains non-finite value" }
            num
        }
        check(values.isNotEmpty()) { "Embedding vector must not be empty" }
        values
    }
}
