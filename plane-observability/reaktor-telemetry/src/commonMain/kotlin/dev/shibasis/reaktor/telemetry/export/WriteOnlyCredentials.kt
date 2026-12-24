package dev.shibasis.reaktor.telemetry.export

import dev.shibasis.reaktor.telemetry.spool.BatchDigest
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

enum class AuthScheme {
    None,
    Bearer,
    Basic,
    CustomHeaders,
}

/**
 * Write-only credential container for OTLP transports. Callers can write, rotate, or wipe credentials
 * and inspect only non-sensitive metadata ([configured], [scheme], [headerNames], [fingerprint]).
 * Secret values are never exposed through public getters or [toString], and internal buffers are
 * overwritten with zeroes on rotation or [clear].
 */
class WriteOnlyOtlpCredentials {
    private val lock = SynchronizedObject()
    private var authorization: CharArray? = null
    private var rawSecrets: MutableList<CharArray> = mutableListOf()
    private val customHeaders: MutableMap<String, CharArray> = linkedMapOf()
    private var currentScheme: AuthScheme = AuthScheme.None
    private var currentFingerprint: String? = null

    val configured: Boolean
        get() = synchronized(lock) { authorization != null || customHeaders.isNotEmpty() }

    val scheme: AuthScheme
        get() = synchronized(lock) { currentScheme }

    val headerNames: Set<String>
        get() = synchronized(lock) {
            buildSet {
                if (authorization != null && customHeaders.keys.none { it.equals(HttpHeaders.Authorization, true) }) {
                    add(HttpHeaders.Authorization)
                }
                addAll(customHeaders.keys)
            }
        }

    val fingerprint: String?
        get() = synchronized(lock) { currentFingerprint }

    fun setBearer(token: String) {
        val cleaned = requireCleanHeaderValue(token, "Bearer token")
        require(cleaned.isNotEmpty()) { "Bearer token must not be blank" }
        synchronized(lock) {
            wipeAuthorizationLocked()
            authorization = "Bearer $cleaned".toCharArray()
            rawSecrets += cleaned.toCharArray()
            refreshMetadataLocked(AuthScheme.Bearer)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun setBasic(instanceId: String, token: String) {
        val cleanedId = requireCleanHeaderValue(instanceId, "Instance ID")
        val cleanedToken = requireCleanHeaderValue(token, "Basic token")
        require(cleanedId.isNotEmpty()) { "Instance ID must not be blank" }
        val encoded = Base64.Default.encode("$cleanedId:$cleanedToken".encodeToByteArray())
        synchronized(lock) {
            wipeAuthorizationLocked()
            authorization = "Basic $encoded".toCharArray()
            if (cleanedToken.isNotEmpty()) rawSecrets += cleanedToken.toCharArray()
            rawSecrets += encoded.toCharArray()
            refreshMetadataLocked(AuthScheme.Basic)
        }
    }

    fun setHeader(name: String, value: String) {
        val cleanName = requireCleanHeaderValue(name, "Header name")
        val cleanValue = requireCleanHeaderValue(value, "Header value")
        require(cleanName.isNotEmpty()) { "Header name must not be blank" }
        synchronized(lock) {
            val existingKey = customHeaders.keys.firstOrNull { it.equals(cleanName, ignoreCase = true) }
            if (existingKey != null) {
                customHeaders.remove(existingKey)?.fill('\u0000')
            }
            customHeaders[cleanName] = cleanValue.toCharArray()
            if (cleanValue.isNotEmpty()) rawSecrets += cleanValue.toCharArray()
            val nextScheme = if (authorization == null) AuthScheme.CustomHeaders else currentScheme
            refreshMetadataLocked(nextScheme)
        }
    }

    fun removeHeader(name: String) {
        synchronized(lock) {
            val existingKey = customHeaders.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return
            customHeaders.remove(existingKey)?.fill('\u0000')
            val nextScheme = when {
                authorization != null -> currentScheme
                customHeaders.isNotEmpty() -> AuthScheme.CustomHeaders
                else -> AuthScheme.None
            }
            refreshMetadataLocked(nextScheme)
        }
    }

    fun clear() {
        synchronized(lock) {
            wipeAuthorizationLocked()
            customHeaders.values.forEach { it.fill('\u0000') }
            customHeaders.clear()
            rawSecrets.forEach { it.fill('\u0000') }
            rawSecrets.clear()
            currentScheme = AuthScheme.None
            currentFingerprint = null
        }
    }

    internal fun applyTo(builder: HeadersBuilder) {
        synchronized(lock) {
            val hasExplicitAuth = customHeaders.keys.any { it.equals(HttpHeaders.Authorization, ignoreCase = true) }
            if (!hasExplicitAuth) {
                authorization?.let { builder.append(HttpHeaders.Authorization, it.concatToString()) }
            }
            customHeaders.forEach { (key, value) ->
                builder.append(key, value.concatToString())
            }
        }
    }

    internal fun redactFrom(text: String): String {
        val secrets = synchronized(lock) {
            buildList {
                authorization?.let { add(it.concatToString()) }
                customHeaders.values.forEach { add(it.concatToString()) }
                rawSecrets.forEach { add(it.concatToString()) }
            }.filter { it.length >= MIN_REDACT_LENGTH }.sortedByDescending { it.length }
        }
        var scrubbed = text
        for (secret in secrets) {
            if (secret in scrubbed) {
                scrubbed = scrubbed.replace(secret, REDACTED)
            }
        }
        return redactCredentialPatterns(scrubbed)
    }

    override fun toString(): String = synchronized(lock) {
        "WriteOnlyOtlpCredentials(configured=${authorization != null || customHeaders.isNotEmpty()}, " +
            "scheme=$currentScheme, headers=${customHeaders.size})"
    }

    private fun wipeAuthorizationLocked() {
        authorization?.fill('\u0000')
        authorization = null
    }

    private fun refreshMetadataLocked(scheme: AuthScheme) {
        currentScheme = if (authorization == null && customHeaders.isEmpty()) AuthScheme.None else scheme
        if (currentScheme == AuthScheme.None) {
            currentFingerprint = null
            return
        }
        val material = buildString {
            append(currentScheme.name)
            append('\n')
            authorization?.let { append(it.concatToString()).append('\n') }
            customHeaders.entries.sortedBy { it.key.lowercase() }.forEach { (k, v) ->
                append(k.lowercase()).append('=').append(v.concatToString()).append('\n')
            }
        }
        currentFingerprint = BatchDigest.of(material).take(12)
    }

    companion object {
        private const val MIN_REDACT_LENGTH = 4
        private const val REDACTED = "[REDACTED]"

        fun empty(): WriteOnlyOtlpCredentials = WriteOnlyOtlpCredentials()

        fun bearer(token: String): WriteOnlyOtlpCredentials =
            WriteOnlyOtlpCredentials().apply { setBearer(token) }

        fun basic(instanceId: String, token: String): WriteOnlyOtlpCredentials =
            WriteOnlyOtlpCredentials().apply { setBasic(instanceId, token) }

        fun headers(values: Map<String, String>): WriteOnlyOtlpCredentials =
            WriteOnlyOtlpCredentials().apply {
                values.forEach { (name, value) -> setHeader(name, value) }
            }
    }
}

private val AuthHeaderPattern = Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]{4,}")
private val SecretParamPattern = Regex("(?i)([?&](?:token|api_key|apikey|key|secret|password|auth|access_token)=)[^&\\s]+")

internal fun redactCredentialPatterns(text: String): String = text
    .replace(AuthHeaderPattern) { "${it.groupValues[1]} [REDACTED]" }
    .replace(SecretParamPattern) { "${it.groupValues[1]}[REDACTED]" }

private fun requireCleanHeaderValue(raw: String, label: String): String {
    val trimmed = raw.trim()
    require(trimmed.none { it == '\r' || it == '\n' || it.code < 0x20 }) {
        "$label contains illegal control characters"
    }
    return trimmed
}
