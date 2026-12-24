package dev.shibasis.reaktor.telemetry.export

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.util.encodeBase64
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class OtlpEndpoint(
    val tracesUrl: String,
    val instanceId: String = "",
    val token: String = "",
    val headers: Map<String, String> = emptyMap(),
    val credentials: WriteOnlyOtlpCredentials? = null,
) {
    init {
        require(isAllowedOtlpUrl(tracesUrl)) {
            "An OTLP endpoint must use https, or plain http with an exact loopback host, with no URL credentials"
        }
    }

    internal val authorization: String?
        get() = when {
            credentials != null -> null
            headers.keys.any { it.equals(HttpHeaders.Authorization, ignoreCase = true) } -> null
            instanceId.isNotBlank() -> "Basic " + "$instanceId:$token".encodeToByteArray().encodeBase64()
            token.isNotBlank() -> "Bearer $token"
            else -> null
        }

    internal val hasAuthMaterial: Boolean
        get() = credentials?.configured == true || authorization != null || headers.isNotEmpty()

    internal fun applyHeaders(builder: HeadersBuilder) {
        credentials?.applyTo(builder)
        authorization?.let { builder.append(HttpHeaders.Authorization, it) }
        headers.forEach { (key, value) -> builder.append(key, value) }
    }

    internal fun redactFrom(text: String): String {
        var scrubbed = credentials?.redactFrom(text) ?: text
        val secrets = buildList {
            authorization?.let(::add)
            if (token.length >= 4) add(token)
            headers.values.filter { it.length >= 4 }.forEach(::add)
        }.sortedByDescending { it.length }
        for (secret in secrets) {
            if (secret in scrubbed) scrubbed = scrubbed.replace(secret, "[REDACTED]")
        }
        return redactCredentialPatterns(scrubbed)
    }

    override fun toString() = "OtlpEndpoint($tracesUrl, instance=$instanceId, token=redacted, headers=${headers.size})"

    companion object {
        fun writeOnly(
            tracesUrl: String,
            credentials: WriteOnlyOtlpCredentials,
        ): OtlpEndpoint = OtlpEndpoint(tracesUrl = tracesUrl, credentials = credentials)
    }
}

/**
 * Ships OTLP/JSON batches over HTTP with bounded retries and write-only credential hygiene.
 */
class HttpOtlpTransport(
    private val endpoint: OtlpEndpoint,
    private val client: HttpClient,
    private val maxAttempts: Int = 3,
    private val requestTimeout: Duration = 15.seconds,
    private val delayMs: suspend (Long) -> Unit = ::delay,
    private val requireCredentials: Boolean = false,
) : SpanBatchTransport, ReadinessReporting {

    constructor(
        tracesUrl: String,
        credentials: WriteOnlyOtlpCredentials,
        client: HttpClient,
        requireCredentials: Boolean = true,
        maxAttempts: Int = 3,
        requestTimeout: Duration = 15.seconds,
        delayMs: suspend (Long) -> Unit = ::delay,
    ) : this(
        endpoint = OtlpEndpoint.writeOnly(tracesUrl, credentials),
        client = client,
        maxAttempts = maxAttempts,
        requestTimeout = requestTimeout,
        delayMs = delayMs,
        requireCredentials = requireCredentials,
    )

    private val sent = atomic(0L)
    private val rejected = atomic(0L)
    private var lastStatus: Int = 0
    private var lastError: String? = null

    override val readiness: ExportReadiness
        get() = if (requireCredentials && !endpoint.hasAuthMaterial) {
            ExportReadiness.NotConfigured("OTLP credentials not configured")
        } else {
            ExportReadiness.Ready
        }

    override val unavailableReason: String?
        get() = (readiness as? ExportReadiness.NotConfigured)?.reason ?: lastError

    /** What the last exchange did, for the Pipelines pane and for `telemetry/sources`. */
    val status: TransportStatus
        get() = TransportStatus(endpoint.tracesUrl, sent.value, rejected.value, lastStatus, lastError)

    override suspend fun send(body: String): Boolean {
        if (readiness is ExportReadiness.NotConfigured) return false
        var backoffMs = 250L
        for (attempt in 1..maxAttempts) {
            val response = try {
                withTimeoutOrNull(requestTimeout) { post(body) }.also {
                    if (it == null) lastError = "Request timed out"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val raw = failure.message ?: failure::class.simpleName.orEmpty()
                lastError = endpoint.redactFrom(raw).ifBlank { failure::class.simpleName }
                null
            }
            lastStatus = response?.status?.value ?: 0
            if (response != null) {
                if (response.status.isSuccess()) {
                    lastError = null
                    sent.incrementAndGet()
                    return true
                }
                lastError = "HTTP ${response.status.value}"
                if (response.status.value != 429 && response.status.value < 500) {
                    lastError = "HTTP ${response.status.value} — payload refused, not retried"
                    rejected.incrementAndGet()
                    return false
                }
            }
            if (attempt < maxAttempts) {
                delayMs(retryAfterMs(response?.headers?.get(HttpHeaders.RetryAfter)) ?: backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(2_000L)
            }
        }
        rejected.incrementAndGet()
        return false
    }

    private fun retryAfterMs(value: String?): Long? {
        val seconds = value?.trim()?.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } } ?: return null
        return (seconds.toLongOrNull() ?: 5L).coerceAtMost(5L) * 1_000
    }

    private suspend fun post(body: String): HttpResponse = client.post(endpoint.tracesUrl) {
        expectSuccess = false
        contentType(ContentType.Application.Json)
        headers {
            endpoint.applyHeaders(this)
        }
        setBody(body)
    }
}

data class TransportStatus(
    val url: String,
    val batchesSent: Long,
    val batchesRejected: Long,
    val lastHttpStatus: Int,
    val lastError: String?,
) {
    val healthy: Boolean get() = batchesRejected == 0L && lastError == null
}

private val LoopbackHosts = setOf("localhost", "127.0.0.1", "::1", "[::1]")
private val CredentialQueryKeys = setOf("token", "api_key", "apikey", "key", "secret", "password", "auth", "access_token")

internal fun isAllowedOtlpUrl(rawUrl: String): Boolean {
    if (!hasValidUrlCharacters(rawUrl) || !hasCleanAuthority(rawUrl)) return false
    val parsed = runCatching { Url(rawUrl) }.getOrNull() ?: return false
    if (!hasNoCredentialQueryParams(parsed)) return false
    val host = parsed.host.trim().lowercase()
    if (host.isEmpty()) return false
    return when (parsed.protocol) {
        URLProtocol.HTTPS -> true
        URLProtocol.HTTP -> isCleanLoopback(parsed, host)
        else -> false
    }
}

private fun hasNoCredentialQueryParams(parsed: Url): Boolean =
    parsed.parameters.names().none { it.lowercase() in CredentialQueryKeys }

private fun hasValidUrlCharacters(rawUrl: String): Boolean =
    rawUrl.isNotBlank() && rawUrl.none { it.isWhitespace() || it.code < 0x20 }

private fun hasCleanAuthority(rawUrl: String): Boolean {
    val schemeEnd = rawUrl.indexOf("://")
    if (schemeEnd <= 0) return false
    val authorityStart = schemeEnd + 3
    val slashIndex = rawUrl.indexOf('/', authorityStart)
    val authorityEnd = if (slashIndex < 0) rawUrl.length else slashIndex
    val authority = rawUrl.substring(authorityStart, authorityEnd)
    return authority.isNotBlank() && '@' !in authority
}

private fun isCleanLoopback(parsed: Url, host: String): Boolean =
    parsed.user == null && parsed.password == null && host in LoopbackHosts
