package dev.shibasis.reaktor.conductor.local.stream

import dev.shibasis.reaktor.conductor.local.EndpointConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Raised when a local model endpoint answers with a non-200 HTTP status. */
class EndpointHttpException(
    val statusCode: Int,
    val detail: String,
) : IllegalStateException("HTTP $statusCode: $detail")

/**
 * Streaming OpenAI-compatible HTTP client for `/v1/chat/completions`.
 *
 * Emits parsed [StreamChunk] frames incrementally as SSE lines arrive instead of buffering the
 * full completion body, and falls back transparently when a server returns single-shot JSON.
 */
class OpenAiStreamClient(
    private val http: HttpClient = SharedHttp,
) {
    fun streamChatCompletion(
        endpoint: EndpointConfig,
        body: JsonObject,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): Flow<StreamChunk> = flow {
        val request = buildStreamRequest(endpoint, body, timeoutMillis)
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).awaitCancellable()
        val statusCode = response.statusCode()
        response.body().use { input ->
            if (statusCode != 200) {
                throw EndpointHttpException(statusCode, readPreview(input))
            }
            val contentType = response.headers().firstValue("content-type").orElse("")
            if (isJsonContentType(contentType)) {
                val payload = input.readAllBytes().toString(StandardCharsets.UTF_8)
                emit(SseLineParser.parseNonStreamingJson(payload))
            } else {
                collectSseLines(input)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun buildStreamRequest(
        endpoint: EndpointConfig,
        body: JsonObject,
        timeoutMillis: Long,
    ): HttpRequest {
        val boundedTimeout = Duration.ofMillis(timeoutMillis.coerceAtLeast(MIN_TIMEOUT_MILLIS))
        val builder = HttpRequest.newBuilder(URI.create(endpoint.resolvePath("/v1/chat/completions")))
            .timeout(boundedTimeout)
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        endpoint.apiKey?.let { builder.header("authorization", "Bearer $it") }
        return builder.build()
    }

    private suspend fun FlowCollector<StreamChunk>.collectSseLines(input: InputStream) {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        while (true) {
            coroutineContext.ensureActive()
            val line = reader.readLine() ?: break
            when (val frame = SseLineParser.parseLine(line)) {
                is SseFrame.Chunk -> emit(frame.chunk)
                SseFrame.Done -> return
                SseFrame.Ignore -> Unit
                is SseFrame.Malformed -> Unit
            }
        }
    }

    private fun isJsonContentType(contentType: String): Boolean {
        val lower = contentType.lowercase()
        return "application/json" in lower && "text/event-stream" !in lower
    }

    private fun readPreview(input: InputStream): String =
        input.readNBytes(ERROR_PREVIEW_BYTES).toString(StandardCharsets.UTF_8).take(ERROR_PREVIEW_CHARS)

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 10L * 60L * 1_000L
        private const val MIN_TIMEOUT_MILLIS: Long = 5_000L
        private const val ERROR_PREVIEW_BYTES: Int = 2_048
        private const val ERROR_PREVIEW_CHARS: Int = 500
        private val SharedHttp: HttpClient by lazy {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
        }
    }
}

internal suspend fun <T> CompletableFuture<T>.awaitCancellable(): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel(true) }
        whenComplete { value, error ->
            if (error == null) {
                continuation.resume(value)
            } else {
                continuation.resumeWithException(error.cause ?: error)
            }
        }
    }
