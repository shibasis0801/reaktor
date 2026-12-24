package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.runtime.promiseOf
import dev.shibasis.reaktor.cloudflare.security.ServiceTokenTransport
import dev.shibasis.reaktor.cloudflare.storage.CloudflareResponse
import dev.shibasis.reaktor.cloudflare.storage.requestInit
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.Promise
import dev.shibasis.reaktor.auth.kernel.BearerHeaders.authorization as bearerAuthorization

class ServiceAccountAuthBinding internal constructor(
    internal val clientId: SecretBinding,
    internal val clientSecret: SecretBinding,
    internal val audience: String,
    internal val scopes: List<String>,
    internal val tokenEndpoint: String,
    internal val ttlSeconds: Int,
    internal val environment: String,
)

@JsName("serviceAccountAuth")
fun serviceAccountAuth(
    clientId: SecretBinding,
    clientSecret: SecretBinding,
    audience: String,
    scopes: List<String>,
    tokenEndpoint: String,
    ttlSeconds: Int = 5 * 60,
    environment: String = "STAGE",
): ServiceAccountAuthBinding =
    ServiceAccountAuthBinding(
        clientId = clientId,
        clientSecret = clientSecret,
        audience = audience,
        scopes = scopes,
        tokenEndpoint = tokenEndpoint,
        ttlSeconds = ttlSeconds,
        environment = environment,
    )

@Serializable
private data class ServiceAccountTokenResponse(
    val accessToken: String,
    val expiresInSeconds: Int = 0,
)

@Serializable
private data class CachedServiceToken(
    val bearer: String,
    val expiresAtMillis: Double,
)

@Serializable
data class DelegatedServiceToken(
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresInSeconds: Int = 0,
    val audience: String? = null,
    val contextId: String? = null,
    val scopes: List<String> = emptyList(),
)

private const val MAX_SERVICE_TOKEN_CACHE_ENTRIES = 256

private val serviceTokenCache = LinkedHashMap<String, CachedServiceToken>()

private fun pruneServiceTokenCache(now: Double) {
    val iter = serviceTokenCache.entries.iterator()
    while (iter.hasNext()) {
        if (iter.next().value.expiresAtMillis <= now) iter.remove()
    }
    while (serviceTokenCache.size > MAX_SERVICE_TOKEN_CACHE_ENTRIES) {
        val oldest = serviceTokenCache.entries.iterator()
        if (!oldest.hasNext()) break
        oldest.next()
        oldest.remove()
    }
}

private fun secretFingerprint(secret: String): String {
    // 64-bit FNV-1a mix split across two 32-bit halves to keep cache keys decoupled from rotated secrets
    // without storing raw secrets.
    var h1 = 0x811c9dc5u
    var h2 = 0x01000193u
    for (i in secret.indices) {
        val c = secret[i].code.toUInt()
        h1 = (h1 xor c) * 0x01000193u
        h2 = (h2 xor (c + i.toUInt())) * 0x85ebca6bu
    }
    return "${h1.toString(16)}:${h2.toString(16)}:${secret.length}"
}

@JsName("serviceAccountBearer")
suspend fun CloudflareContext.serviceAccountBearer(binding: ServiceAccountAuthBinding): String {
    val clientId = requireSecret(binding.clientId.name)
    val clientSecret = requireSecret(binding.clientSecret.name)
    val cacheKey = listOf(
        binding.tokenEndpoint,
        clientId,
        secretFingerprint(clientSecret),
        binding.audience,
        binding.scopes.joinToString(" "),
        binding.environment,
    ).joinToString("|")

    val now = nowMillis()
    pruneServiceTokenCache(now)
    serviceTokenCache[cacheKey]?.takeIf { now < it.expiresAtMillis }?.let { return it.bearer }
    val cacheUrl = serviceTokenCacheUrl(cacheKey)
    readCachedServiceToken(cacheUrl)?.let { cached ->
        serviceTokenCache[cacheKey] = cached
        pruneServiceTokenCache(nowMillis())
        return cached.bearer
    }
    return issueServiceToken(binding, clientId, clientSecret, cacheKey, cacheUrl).bearer
}

private suspend fun CloudflareContext.issueServiceToken(
    binding: ServiceAccountAuthBinding,
    clientId: String,
    clientSecret: String,
    cacheKey: String,
    cacheUrl: String,
): CachedServiceToken {
    val body = buildJsonObject {
        put("grant_type", "client_credentials")
        put("clientId", clientId)
        put("clientSecret", clientSecret)
        put("audience", binding.audience)
        put("scopes", JsonArray(binding.scopes.map(::JsonPrimitive)))
        put("ttlSeconds", binding.ttlSeconds)
        put("environment", binding.environment)
    }.toString()
    val requested = nowMillis()
    val token = json.decodeFromString<ServiceAccountTokenResponse>(
        fetchServiceTokenText(binding.tokenEndpoint, body, binding.environment),
    )
    val cacheTtlSeconds = (token.expiresInSeconds.takeIf { it > 0 } ?: binding.ttlSeconds)
        .coerceAtLeast(MIN_CACHE_TTL_SECONDS)
    val remainingSeconds = (cacheTtlSeconds - CACHE_SKEW_SECONDS).coerceAtLeast(1)
    val cached = CachedServiceToken(
        bearer = bearerAuthorization(token.accessToken),
        expiresAtMillis = requested + (remainingSeconds * 1000.0),
    )
    serviceTokenCache[cacheKey] = cached
    pruneServiceTokenCache(requested)
    writeCachedServiceToken(cacheUrl, cached, remainingSeconds)
    return cached
}

private suspend fun readCachedServiceToken(cacheUrl: String): CachedServiceToken? {
    val text = cacheApiRead(cacheUrl) ?: return null
    val cached = runCatchingCancellable {
        json.decodeFromString<CachedServiceToken>(text)
    }.getOrNull() ?: return null
    return cached.takeIf { nowMillis() < it.expiresAtMillis }
}

private suspend fun CloudflareContext.writeCachedServiceToken(
    cacheUrl: String,
    cached: CachedServiceToken,
    ttlSeconds: Int,
) {
    val encoded = json.encodeToString(CachedServiceToken.serializer(), cached)
    val write = cachePut(cacheUrl, encoded, ttlSeconds).catch { null }.unsafeCast<Promise<Any?>>()
    val execution = executionContextOrNull
    if (execution != null) {
        execution.waitUntil(write)
    } else {
        runCatchingCancellable { write.await() }
    }
}

private suspend fun serviceTokenCacheUrl(cacheKey: String): String =
    "https://service-token.reaktor.invalid/${sha256Hex(cacheKey)}"

private suspend fun sha256Hex(value: String): String =
    bufferToHex(digestSha256(value).await())

private fun digestSha256(value: String): Promise<dynamic> =
    js("crypto.subtle.digest('SHA-256', new TextEncoder().encode(value))").unsafeCast<Promise<dynamic>>()

private fun bufferToHex(buffer: dynamic): String =
    js("Array.from(new Uint8Array(buffer),function(b){return b.toString(16).padStart(2,'0')}).join('')")
        .unsafeCast<String>()

@JsName("cloudflareServiceAccountBearer")
@JsExport
fun cloudflareServiceAccountBearer(
    env: Any,
    clientIdSecretName: String,
    clientSecretName: String,
    audience: String,
    scopes: Array<String>,
    tokenEndpoint: String,
    ttlSeconds: Int = 5 * 60,
    environment: String = "STAGE",
    executionContext: Any? = null,
): Promise<String> =
    promiseOf {
        cloudflareContext(env, executionContext)
            .serviceAccountBearer(
                serviceAccountAuth(
                    clientId = secret(clientIdSecretName),
                    clientSecret = secret(clientSecretName),
                    audience = audience,
                    scopes = scopes.toList(),
                    tokenEndpoint = tokenEndpoint,
                    ttlSeconds = ttlSeconds,
                    environment = environment,
                ),
            )
    }

suspend fun CloudflareContext.exchangeDelegatedServiceToken(
    binding: ServiceAccountAuthBinding,
    subjectToken: String,
    audience: String,
    scopes: List<String>,
    contextId: String? = null,
    ttlSeconds: Int,
): DelegatedServiceToken {
    val body = buildJsonObject {
        put("grant_type", TOKEN_EXCHANGE_GRANT)
        put("clientId", requireSecret(binding.clientId.name))
        put("clientSecret", requireSecret(binding.clientSecret.name))
        put("subjectToken", subjectToken)
        put("audience", audience)
        put("scopes", JsonArray(scopes.map(::JsonPrimitive)))
        put("ttlSeconds", ttlSeconds)
        put("environment", binding.environment)
        contextId?.let { put("contextId", it) }
    }.toString()

    val text = fetchServiceTokenText(binding.tokenEndpoint, body, binding.environment)

    return json.decodeFromString<DelegatedServiceToken>(text)
}

private suspend fun fetchServiceTokenText(url: String, body: String, environment: String): String {
    currentCoroutineContext()[ServiceTokenTransport]?.let { return it.exchange(url, body, environment) }
    val response = fetchServiceToken(url, body, environment)
    val text = response.text()
    check(response.ok) { "Reaktor token authority HTTP ${response.status}: ${text.take(ERROR_PREVIEW)}" }
    return text
}

private suspend fun fetchServiceToken(
    url: String,
    body: String,
    environment: String,
): CloudflareResponse {
    // The tier must travel as a header: Request.environment is @Transient, so the body field is
    // dropped on deserialization and the server falls back to PROD.
    val init = requestInit(
        method = "POST",
        body = body,
        headers = mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "X-Environment" to environment,
        ),
    )
    val signal: Any? = abortSignalTimeout(SERVICE_TOKEN_TIMEOUT_MILLIS)
    if (signal != null) init.signal = signal
    val raw = fetchServiceRaw(url, init).await()
    return CloudflareResponse(raw)
}

private fun fetchServiceRaw(url: String, init: dynamic): Promise<RawWorkerResponse> =
    js("fetch(url, init)").unsafeCast<Promise<RawWorkerResponse>>()

private fun nowMillis(): Double = js("Date.now()") as Double

private const val ERROR_PREVIEW = 500
private const val CACHE_SKEW_SECONDS = 30
private const val MIN_CACHE_TTL_SECONDS = 31
private const val SERVICE_TOKEN_TIMEOUT_MILLIS = 8_000.0
private const val TOKEN_EXCHANGE_GRANT = "urn:ietf:params:oauth:grant-type:token-exchange"
