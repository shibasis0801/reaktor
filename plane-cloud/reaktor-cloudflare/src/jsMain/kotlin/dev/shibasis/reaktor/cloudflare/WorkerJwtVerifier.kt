package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.runtime.promiseOf
import dev.shibasis.reaktor.cloudflare.runtime.toPlainJsObject
import dev.shibasis.reaktor.cloudflare.security.JwtAudienceGuard
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.await
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.Promise

sealed interface JwtVerification {
    data class Valid(val token: VerifiedToken) : JwtVerification
    data object Invalid : JwtVerification
    data object KeysUnavailable : JwtVerification
}

/**
 * Flow C (edge leg): verify a Reaktor-issued ES256 access token *inside a Cloudflare Worker*, with no
 * round-trip to the auth server and no shared secret. This mirrors the server's
 * `JwtVerifier.verifyReaktorSignature` / `verifyReaktorToken`:
 *
 *   1. split the compact JWT, pin `alg=ES256` (RFC 8725 — never trust the header's alg blindly),
 *   2. resolve the issuer's JWKS (isolate memory, then trust-domain-scoped colo Cache API and KV, then
 *      a single-flight network fetch per trust domain; a `kid` miss bypasses caches so rotation is picked
 *      up without a redeploy, and malformed keysets never replace a valid cached set),
 *   3. import the EC P-256 public key and verify the signature via Web Crypto (`crypto.subtle`),
 *   4. revalidate the verified keyset's hard expiry and authoritative membership after async signature
 *      verification so a key removed mid-verification or expired past TTL/grace fails closed,
 *   5. check `iss` / `exp` / `nbf`, and `aud` when audiences are supplied.
 *
 * Authentication only. Fine-grained authorization (scope/resource/delegation) is the kernel
 * `LocalAuthorizer`'s job, here or on the server. See auth-analysis §19.0 (flow C).
 */
class WorkerJwtVerifier(
    private val issuer: String,
    private val jwksUrl: String,
    private val jwksJson: String? = null,
    private val kv: KvNamespace? = null,
    private val cacheKey: String = "reaktor:jwks",
    private val cacheTtlSeconds: Int = 3600,
    private val executionContext: WorkerExecutionContext? = null,
    private val staleGraceSeconds: Int = DEFAULT_STALE_GRACE_SECONDS,
) {
    private val scopeKey = JwksScopeKey(issuer, jwksUrl, cacheKey)
    private val persistentCacheUrl = persistentCacheUrl(jwksUrl, issuer, cacheKey)
    private val persistentKvKey = "$cacheKey::$issuer::$jwksUrl"

    /**
     * Returns the verified token on success, or null if the token is malformed, mis-signed, expired,
     * from the wrong issuer, not bound to one of [audiences], or if JWKS could not be resolved.
     * Empty or blank-only [audiences] lists are rejected fail-closed.
     */
    suspend fun verify(token: String, audiences: List<String> = emptyList()): VerifiedToken? =
        (verifyResult(token, audiences) as? JwtVerification.Valid)?.token

    /**
     * Verifies [token] and distinguishes cryptographic/claim rejections ([JwtVerification.Invalid])
     * from temporary JWKS resolution unavailability ([JwtVerification.KeysUnavailable]).
     */
    suspend fun verifyResult(token: String, audiences: List<String> = emptyList()): JwtVerification {
        val parsed = parseEs256Token(token, audiences) ?: return JwtVerification.Invalid
        val resolved = when (val lookup = resolveVerificationKey(parsed.kid)) {
            is KeyResolution.Found -> lookup
            KeyResolution.MissingKey -> return JwtVerification.Invalid
            KeyResolution.Unavailable -> return JwtVerification.KeysUnavailable
        }
        val (held, key, refreshed) = resolved
        if (jwksJson.isNullOrBlank() && !held.withinGrace(nowMillis(), cacheTtlSeconds, staleGraceSeconds)) {
            evictJwksIfSameGeneration(scopeKey, held)
            return JwtVerification.KeysUnavailable
        }

        val verified = when (val check = verifyWithRetry(parsed.parts, held, key, parsed.kid, refreshed)) {
            is SignatureCheck.Verified -> check
            SignatureCheck.Invalid -> return JwtVerification.Invalid
            SignatureCheck.KeysUnavailable -> return JwtVerification.KeysUnavailable
        }

        revalidateAfterSignature(verified.held, verified.keyFingerprint)?.let { return it }
        return verifyClaims(parsed.parts[1], parsed.expectedAudiences)
    }

    private fun revalidateAfterSignature(verifiedHeld: HeldJwks, keyFingerprint: String): JwtVerification? {
        if (!jwksJson.isNullOrBlank()) return null
        val now = nowMillis()
        if (!verifiedHeld.withinGrace(now, cacheTtlSeconds, staleGraceSeconds)) {
            evictJwksIfSameGeneration(scopeKey, verifiedHeld)
            return JwtVerification.KeysUnavailable
        }
        val authoritative = jwksMemory[scopeKey] ?: return null
        if (authoritative.generation == verifiedHeld.generation) return null
        if (!authoritative.withinGrace(now, cacheTtlSeconds, staleGraceSeconds)) {
            evictJwksIfSameGeneration(scopeKey, authoritative)
            return JwtVerification.KeysUnavailable
        }
        if (!containsKeyFingerprint(authoritative.parsed, keyFingerprint)) {
            return JwtVerification.Invalid
        }
        return null
    }

    private suspend fun resolveVerificationKey(kid: String?): KeyResolution {
        val initial = loadJwks(forceRefresh = kid == null)
        var held = when (initial) {
            is JwksLoadResult.Loaded -> initial.held
            JwksLoadResult.Unavailable -> return KeyResolution.Unavailable
        }
        var refreshed = kid == null
        var key = selectKey(held.parsed, kid, allowSingle = refreshed, es256Only = true)
        if (key == null && !refreshed) {
            val reloaded = loadJwks(forceRefresh = true)
            held = when (reloaded) {
                is JwksLoadResult.Loaded -> reloaded.held
                JwksLoadResult.Unavailable -> return KeyResolution.Unavailable
            }
            refreshed = true
            key = selectKey(held.parsed, kid, allowSingle = true, es256Only = true)
        }
        return if (key != null) KeyResolution.Found(held, key, refreshed) else KeyResolution.MissingKey
    }

    private suspend fun verifyWithRetry(
        parts: List<String>,
        initialHeld: HeldJwks,
        initialKey: dynamic,
        kid: String?,
        refreshed: Boolean,
    ): SignatureCheck {
        val signingInput = parts[0] + "." + parts[1]
        val initialFp = keyFingerprintOf(initialKey)
        if (initialFp != null && verifySignature(initialKey, parts[2], signingInput)) {
            return SignatureCheck.Verified(initialHeld, initialFp)
        }
        val canRetry = !refreshed && jwksJson.isNullOrBlank() && nowMillis() - initialHeld.fetchedAtMillis >= 60_000
        if (!canRetry) return SignatureCheck.Invalid
        val reloaded = when (val loaded = loadJwks(forceRefresh = true)) {
            is JwksLoadResult.Loaded -> loaded.held
            JwksLoadResult.Unavailable -> return SignatureCheck.KeysUnavailable
        }
        val retryKey = selectKey(reloaded.parsed, kid, allowSingle = true, es256Only = true) ?: return SignatureCheck.Invalid
        val retryFp = keyFingerprintOf(retryKey) ?: return SignatureCheck.Invalid
        return if (verifySignature(retryKey, parts[2], signingInput)) {
            SignatureCheck.Verified(reloaded, retryFp)
        } else {
            SignatureCheck.Invalid
        }
    }

    private fun verifyClaims(payloadSegment: String, expectedAudiences: List<String>): JwtVerification {
        val payload = runCatching { decodeJwtSegment(payloadSegment) }.getOrNull() ?: return JwtVerification.Invalid
        val now = nowSeconds()
        val exp = dynNumber(payload.exp) ?: return JwtVerification.Invalid
        if (now >= exp) return JwtVerification.Invalid
        val nbf = dynNumber(payload.nbf)
        if (nbf != null && now < nbf) return JwtVerification.Invalid
        if (dynString(payload.iss) != issuer) return JwtVerification.Invalid
        val tokenAudiences = dynStringList(payload.aud)
        if (!JwtAudienceGuard.matches(tokenAudiences, expectedAudiences)) return JwtVerification.Invalid
        return JwtVerification.Valid(VerifiedToken(payload))
    }

    private suspend fun loadJwks(forceRefresh: Boolean): JwksLoadResult {
        val pinned = jwksJson?.takeIf { it.isNotBlank() }
        if (pinned != null) {
            val existing = pinnedJwks[pinned]
            if (existing != null) return JwksLoadResult.Loaded(existing)
            val parsed = parseValidJwks(pinned) ?: return JwksLoadResult.Unavailable
            val created = HeldJwks(parsed, nowMillis(), nextJwksGeneration())
            pinnedJwks.remember(pinned, created, PINNED_JWKS_LIMIT)
            return JwksLoadResult.Loaded(created)
        }
        if (!forceRefresh) {
            readCachedJwks()?.let { return JwksLoadResult.Loaded(it) }
        }
        return refreshJwksSingleFlight(forceRefresh)
    }

    private suspend fun readCachedJwks(): HeldJwks? {
        jwksMemory[scopeKey]?.takeIf { it.freshAt(nowMillis(), cacheTtlSeconds) }?.let { return it }
        cacheApiRead(persistentCacheUrl)?.let { acceptPersistentJwks(it) }?.let { return it }
        kv?.getString(persistentKvKey)?.let { acceptPersistentJwks(it) }?.let { return it }
        return jwksMemory[scopeKey]?.takeIf { it.freshAt(nowMillis(), cacheTtlSeconds) }
    }

    private suspend fun acceptPersistentJwks(text: String): HeldJwks? {
        val parsed = parseValidJwks(text) ?: return null
        if (!matchesTrustDomain(parsed, issuer, jwksUrl, cacheKey)) return null
        val fetchedAt = dynNumber(parsed._reaktorFetchedAt) ?: 0.0
        val held = HeldJwks(parsed, fetchedAt, nextJwksGeneration())
        if (!held.freshAt(nowMillis(), cacheTtlSeconds)) return null
        if (!hasImportableEs256Key(parsed)) return null
        val nowAfterImport = nowMillis()
        if (!held.freshAt(nowAfterImport, cacheTtlSeconds)) return null
        rememberNewerJwks(scopeKey, held, nowAfterImport)
        return jwksMemory[scopeKey] ?: held
    }

    private suspend fun refreshJwksSingleFlight(forceRefresh: Boolean): JwksLoadResult {
        while (true) {
            val inFlight = inFlightJwksFetches[scopeKey]
            if (inFlight != null) {
                resolveInFlightOutcome(inFlight.await(), forceRefresh)?.let { return it }
                continue
            }
            val now = nowMillis()
            val stale = jwksMemory[scopeKey]
            val throttle = jwksRefreshes[scopeKey]
            if (throttle?.blocksAt(now, hasStale = stale != null) == true) {
                return throttledResult(throttle, forceRefresh, now)
            }
            return executeJwksRefresh(forceRefresh, stale)
        }
    }

    private fun resolveInFlightOutcome(
        outcome: JwksFetchOutcome,
        forceRefresh: Boolean,
    ): JwksLoadResult? = when (outcome) {
        is JwksFetchOutcome.Loaded -> {
            val valid = outcome.held.takeIf { it.withinGrace(nowMillis(), cacheTtlSeconds, staleGraceSeconds) }
            if (valid != null) JwksLoadResult.Loaded(valid) else JwksLoadResult.Unavailable
        }

        JwksFetchOutcome.Failed -> fallbackAfterFailure(forceRefresh, nowMillis())

        JwksFetchOutcome.Cancelled -> null
    }

    private fun throttledResult(throttle: RefreshThrottle, forceRefresh: Boolean, now: Double): JwksLoadResult {
        if (throttle.isFailure) return fallbackAfterFailure(forceRefresh, now)
        val valid = usableStale(now)
        return if (valid != null) JwksLoadResult.Loaded(valid) else JwksLoadResult.Unavailable
    }

    private fun fallbackAfterFailure(forceRefresh: Boolean, now: Double): JwksLoadResult {
        if (forceRefresh) return JwksLoadResult.Unavailable
        val valid = usableStale(now)
        return if (valid != null) JwksLoadResult.Loaded(valid) else JwksLoadResult.Unavailable
    }

    private suspend fun executeJwksRefresh(forceRefresh: Boolean, stale: HeldJwks?): JwksLoadResult {
        val deferred = CompletableDeferred<JwksFetchOutcome>()
        inFlightJwksFetches[scopeKey] = deferred
        try {
            val text = runCatchingCancellable { fetchJwksText(jwksUrl) }.getOrNull()
            val candidate = text?.let(::parseValidJwks)
            val parsed = if (candidate != null && hasImportableEs256Key(candidate)) candidate else null
            val completedAt = nowMillis()
            if (parsed == null) {
                jwksRefreshes[scopeKey] = RefreshThrottle(completedAt, FAILURE_THROTTLE_MILLIS, isFailure = true)
                finishInFlightJwks(scopeKey, deferred, JwksFetchOutcome.Failed)
                return fallbackAfterFailure(forceRefresh, completedAt)
            }
            parsed._reaktorFetchedAt = completedAt
            parsed._reaktorIssuer = issuer
            parsed._reaktorJwksUrl = jwksUrl
            parsed._reaktorCacheKey = cacheKey
            val dated = js("JSON.stringify(parsed)").unsafeCast<String>()
            val held = HeldJwks(parsed, completedAt, nextJwksGeneration())
            rememberNewerJwks(scopeKey, held, completedAt)
            if (forceRefresh || stale != null) {
                jwksRefreshes[scopeKey] = RefreshThrottle(completedAt, SUCCESS_THROTTLE_MILLIS, isFailure = false)
            }
            persistJwks(dated)
            val published = jwksMemory[scopeKey] ?: held
            finishInFlightJwks(scopeKey, deferred, JwksFetchOutcome.Loaded(published))
            return JwksLoadResult.Loaded(published)
        } catch (cancelled: CancellationException) {
            finishInFlightJwks(scopeKey, deferred, JwksFetchOutcome.Cancelled)
            throw cancelled
        } catch (_: Throwable) {
            val failedAt = nowMillis()
            jwksRefreshes[scopeKey] = RefreshThrottle(failedAt, FAILURE_THROTTLE_MILLIS, isFailure = true)
            finishInFlightJwks(scopeKey, deferred, JwksFetchOutcome.Failed)
            return fallbackAfterFailure(forceRefresh, failedAt)
        }
    }

    private fun usableStale(now: Double): HeldJwks? {
        val stale = jwksMemory[scopeKey] ?: return null
        if (stale.withinGrace(now, cacheTtlSeconds, staleGraceSeconds)) return stale
        jwksMemory.remove(scopeKey)
        return null
    }

    private suspend fun persistJwks(dated: String) {
        val ctx = executionContext
        if (ctx != null) {
            ctx.waitUntil(
                cachePut(persistentCacheUrl, dated, cacheTtlSeconds).catch { null }.unsafeCast<Promise<Any?>>(),
            )
            val store = kv
            if (store != null) {
                ctx.waitUntil(
                    promiseOf {
                        runCatchingCancellable { store.putString(persistentKvKey, dated, cacheTtlSeconds) }
                        null
                    }.catch { null }.unsafeCast<Promise<Any?>>(),
                )
            }
            return
        }
        cacheApiWrite(persistentCacheUrl, dated, cacheTtlSeconds)
        val store = kv
        if (store != null) runCatchingCancellable { store.putString(persistentKvKey, dated, cacheTtlSeconds) }
    }
}

@JsName("verifyWorkerJwt")
@JsExport
fun verifyWorkerJwt(
    token: String,
    issuer: String,
    jwksUrl: String,
    audiences: Array<String> = emptyArray(),
    kv: Any? = null,
    cacheKey: String = "reaktor:jwks",
    cacheTtlSeconds: Int = 3600,
    jwksJson: String? = null,
    executionContext: Any? = null,
): Promise<Any?> =
    promiseOf {
        WorkerJwtVerifier(
            issuer = issuer,
            jwksUrl = jwksUrl,
            jwksJson = jwksJson,
            kv = kv?.unsafeCast<KvNamespace>(),
            cacheKey = cacheKey,
            cacheTtlSeconds = cacheTtlSeconds,
            executionContext = executionContext?.unsafeCast<WorkerExecutionContext>(),
        ).verify(token, audiences.toList())?.toPlainJsObject()
    }

/** Typed, lazy view over the verified JWT claim set. `claims` exposes the raw payload for anything else. */
class VerifiedToken internal constructor(private val payload: dynamic) {
    val subject: String? get() = dynString(payload.sub)
    val issuer: String? get() = dynString(payload.iss)
    val expiresAt: Double? get() = dynNumber(payload.exp)
    val principalType: String? get() = dynString(payload["principal_type"])
    val credentialType: String? get() = dynString(payload["credential_type"])
    val appId: String? get() = dynString(payload["app_id"]) ?: dynString(payload["appId"])
    val contextId: String? get() = dynString(payload.ctx)
    val audiences: List<String> get() = dynStringList(payload.aud)
    val scopes: List<String>
        get() = dynStringList(payload.scopes).ifEmpty { dynStringList(payload.scp) }
    val claims: dynamic get() = payload
}

private fun VerifiedToken.toPlainJsObject(): Any {
    val out = js("({})")
    out["subject"] = subject
    out["issuer"] = issuer
    out["expiresAt"] = expiresAt
    out["principalType"] = principalType
    out["credentialType"] = credentialType
    out["appId"] = appId
    out["contextId"] = contextId
    out["audiences"] = audiences.toTypedArray()
    out["scopes"] = scopes.toTypedArray()
    return out.unsafeCast<Any>()
}

private data class ParsedEs256Token(val parts: List<String>, val kid: String?, val expectedAudiences: List<String>)

private data class JwksScopeKey(val issuer: String, val jwksUrl: String, val cacheKey: String)

private sealed interface JwksLoadResult {
    data class Loaded(val held: HeldJwks) : JwksLoadResult
    data object Unavailable : JwksLoadResult
}

private sealed interface KeyResolution {
    data class Found(val held: HeldJwks, val key: dynamic, val refreshed: Boolean) : KeyResolution
    data object MissingKey : KeyResolution
    data object Unavailable : KeyResolution
}

private sealed interface SignatureCheck {
    data class Verified(val held: HeldJwks, val keyFingerprint: String) : SignatureCheck
    data object Invalid : SignatureCheck
    data object KeysUnavailable : SignatureCheck
}

private sealed interface JwksFetchOutcome {
    data class Loaded(val held: HeldJwks) : JwksFetchOutcome
    data object Failed : JwksFetchOutcome
    data object Cancelled : JwksFetchOutcome
}

private data class RefreshThrottle(val finishedAtMillis: Double, val cooldownMillis: Double, val isFailure: Boolean) {
    fun blocksAt(now: Double, hasStale: Boolean): Boolean =
        (hasStale || isFailure) && now >= finishedAtMillis && now - finishedAtMillis < cooldownMillis
}

private class HeldJwks(val parsed: dynamic, val fetchedAtMillis: Double, val generation: Long) {
    fun freshAt(now: Double, ttlSeconds: Int): Boolean =
        now >= fetchedAtMillis && now - fetchedAtMillis < ttlSeconds * 1000.0

    fun withinGrace(now: Double, ttlSeconds: Int, graceSeconds: Int): Boolean {
        val maxAgeSeconds = ttlSeconds.toDouble() + graceSeconds.coerceAtLeast(0).toDouble()
        return now >= fetchedAtMillis && now - fetchedAtMillis < maxAgeSeconds * 1000.0
    }
}

private const val PINNED_JWKS_LIMIT = 16
private const val IMPORTED_ES256_KEY_LIMIT = 64
private const val SUCCESS_THROTTLE_MILLIS = 30_000.0
private const val FAILURE_THROTTLE_MILLIS = 3_000.0
private const val DEFAULT_STALE_GRACE_SECONDS = 0
private var jwksGenerationCounter = 0L
private val pinnedJwks = LinkedHashMap<String, HeldJwks>()
private val jwksMemory: MutableMap<JwksScopeKey, HeldJwks> = mutableMapOf()
private val jwksRefreshes: MutableMap<JwksScopeKey, RefreshThrottle> = mutableMapOf()
private val inFlightJwksFetches: MutableMap<JwksScopeKey, CompletableDeferred<JwksFetchOutcome>> = mutableMapOf()

private fun nextJwksGeneration(): Long {
    jwksGenerationCounter += 1L
    return jwksGenerationCounter
}

private fun parseEs256Token(token: String, audiences: List<String>): ParsedEs256Token? {
    val expectedAudiences = audiences.map(String::trim).filter(String::isNotEmpty)
    if (expectedAudiences.isEmpty()) return null
    val parts = token.split(".")
    if (parts.size != 3) return null
    val header = runCatching { decodeJwtSegment(parts[0]) }.getOrNull() ?: return null
    if (dynString(header.alg) != "ES256") return null
    return ParsedEs256Token(parts, dynString(header.kid), expectedAudiences)
}

private fun evictJwksIfSameGeneration(scopeKey: JwksScopeKey, held: HeldJwks) {
    if (jwksMemory[scopeKey]?.generation == held.generation) {
        jwksMemory.remove(scopeKey)
    }
}

private fun finishInFlightJwks(
    scopeKey: JwksScopeKey,
    deferred: CompletableDeferred<JwksFetchOutcome>,
    outcome: JwksFetchOutcome,
) {
    if (inFlightJwksFetches[scopeKey] === deferred) inFlightJwksFetches.remove(scopeKey)
    deferred.complete(outcome)
}

private suspend fun verifySignature(candidate: dynamic, rawSignature: String, signingInput: String): Boolean = try {
    verifyEs256(candidate, base64UrlToBytes(rawSignature), encodeUtf8(signingInput))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    false
}

private suspend fun fetchJwksText(url: String): String? {
    if (url.isBlank()) return null
    val response = (js("fetch(url, { signal: AbortSignal.timeout(5000) })").unsafeCast<Promise<dynamic>>()).await()
    if (response == null || !(response.ok as Boolean)) return null
    return response.text().unsafeCast<Promise<String>>().await()
}

private fun persistentCacheUrl(jwksUrl: String, issuer: String, cacheKey: String): String {
    if (jwksUrl.startsWith(issuer) && cacheKey == "reaktor:jwks") return jwksUrl
    val sep = if ("?" in jwksUrl) "&" else "?"
    val encodedIss = js("encodeURIComponent(issuer)").unsafeCast<String>()
    val encodedKey = js("encodeURIComponent(cacheKey)").unsafeCast<String>()
    return "$jwksUrl${sep}_r_iss=$encodedIss&_r_ck=$encodedKey"
}

private fun matchesTrustDomain(parsed: dynamic, issuer: String, jwksUrl: String, cacheKey: String): Boolean =
    dynString(parsed._reaktorIssuer) == issuer &&
        dynString(parsed._reaktorJwksUrl) == jwksUrl &&
        dynString(parsed._reaktorCacheKey) == cacheKey

internal fun clearJwksMemoryForTest() {
    jwksMemory.clear()
    jwksRefreshes.clear()
}

private suspend fun hasImportableEs256Key(parsed: dynamic): Boolean {
    val keys = parsed.keys
    if (!(js("Array.isArray(keys)") as Boolean)) return false
    val length = keys.length as Int
    var importedCount = 0
    for (index in 0 until length) {
        val candidate = keys[index]
        if (!isUsableEs256Jwk(candidate)) continue
        val identity = es256KeyIdentityOf(candidate) ?: return false
        if (cachedEs256Key(identity, candidate) == null) return false
        importedCount += 1
    }
    return importedCount > 0
}

private fun es256KeyIdentityOf(jwk: dynamic): Es256KeyIdentity? = Es256KeyIdentity(
    kid = dynString(jwk.kid),
    curve = dynString(jwk.crv) ?: return null,
    x = dynString(jwk.x) ?: return null,
    y = dynString(jwk.y) ?: return null,
    importOptions = js(
        "JSON.stringify({kty:jwk.kty,alg:jwk.alg,use:jwk.use,key_ops:jwk.key_ops,ext:jwk.ext,d:jwk.d})",
    ).unsafeCast<String>(),
)

private fun rememberNewerJwks(scopeKey: JwksScopeKey, candidate: HeldJwks, now: Double) {
    val existing = jwksMemory[scopeKey]
    val existingValidAtNow = existing != null && existing.fetchedAtMillis <= now
    if (!existingValidAtNow || candidate.fetchedAtMillis >= existing.fetchedAtMillis) {
        jwksMemory[scopeKey] = candidate
    }
}

private fun isUsableEs256Jwk(candidate: dynamic): Boolean {
    if (candidate == null || jsTypeOf(candidate) != "object") return false
    if (dynString(candidate.kty) != "EC" || dynString(candidate.crv) != "P-256") return false
    if (dynString(candidate.x).isNullOrBlank() || dynString(candidate.y).isNullOrBlank()) return false
    val alg = dynString(candidate.alg)
    if (alg != null && alg != "ES256") return false
    val use = dynString(candidate.use)
    if (use != null && use != "sig") return false
    return true
}

private fun keyFingerprintOf(candidate: dynamic): String? {
    if (!isUsableEs256Jwk(candidate)) return null
    val kid = dynString(candidate.kid).orEmpty()
    val x = dynString(candidate.x) ?: return null
    val y = dynString(candidate.y) ?: return null
    return "$kid|$x|$y"
}

private fun containsKeyFingerprint(jwks: dynamic, fingerprint: String): Boolean {
    if (jwks == null) return false
    val keys = jwks.keys
    if (!(js("Array.isArray(keys)") as Boolean)) return false
    val length = keys.length as Int
    for (index in 0 until length) {
        if (keyFingerprintOf(keys[index]) == fingerprint) return true
    }
    return false
}

private fun parseValidJwks(text: String): dynamic {
    val parsed = parseOrNull(text) ?: return null
    val keys = parsed.keys
    if (!(js("Array.isArray(keys)") as Boolean)) return null
    val length = keys.length as Int
    if (length <= 0) return null
    var usableCount = 0
    for (index in 0 until length) {
        if (isUsableEs256Jwk(keys[index])) usableCount += 1
    }
    return if (usableCount > 0) parsed else null
}

private fun <K, V> LinkedHashMap<K, V>.remember(key: K, value: V, limit: Int) {
    if (size >= limit && key !in this) remove(keys.first())
    this[key] = value
}

internal suspend fun cacheApiRead(key: String): String? {
    val response = runCatchingCancellable { cacheMatch(key).await() }.getOrNull() ?: return null
    if (response == null || response == undefined) return null
    return runCatchingCancellable { response.text().unsafeCast<Promise<String>>().await() }.getOrNull()
}

internal suspend fun cacheApiWrite(key: String, text: String, ttlSeconds: Int) {
    runCatchingCancellable { cachePut(key, text, ttlSeconds).await() }
}

private fun defaultCache(): dynamic =
    js("(typeof caches === 'undefined' || !caches.default) ? null : caches.default")

internal fun cacheMatch(key: String): Promise<dynamic> {
    val cache = defaultCache() ?: return Promise.resolve(null)
    if (jsTypeOf(cache.match) != "function") return Promise.resolve(null)
    val request: dynamic = js("new Request(key)")
    return cache.match(request).unsafeCast<Promise<dynamic>>()
}

internal fun cachePut(key: String, text: String, ttlSeconds: Int): Promise<dynamic> {
    val cache = defaultCache() ?: return Promise.resolve(null)
    if (jsTypeOf(cache.put) != "function") return Promise.resolve(null)
    val request: dynamic = js("new Request(key)")
    val response: dynamic = js(
        "new Response(text, {headers: {'Content-Type': 'application/json', 'Cache-Control': 'max-age=' + ttlSeconds}})",
    )
    return cache.put(request, response).unsafeCast<Promise<dynamic>>()
}

private fun nowMillis(): Double = js("Date.now()") as Double

private fun parseOrNull(text: String): dynamic = runCatching { parseJson(text) }.getOrNull()

internal fun selectKey(
    jwks: dynamic,
    kid: String?,
    allowSingle: Boolean = false,
    es256Only: Boolean = false,
): dynamic {
    if (jwks == null) return null
    val keys = jwks.keys
    if (!(js("Array.isArray(keys)") as Boolean)) return null
    val length = keys.length as Int
    var singleUsable: dynamic = null
    var usableCount = 0
    for (index in 0 until length) {
        val candidate = keys[index]
        if (es256Only && !isUsableEs256Jwk(candidate)) continue
        usableCount += 1
        singleUsable = candidate
        if (kid != null && dynString(candidate.kid) == kid) return candidate
    }
    return if (allowSingle && usableCount == 1) singleUsable else null
}

internal fun nowSeconds(): Double = (js("Date.now()") as Double) / 1000.0

internal fun parseJson(text: String): dynamic = js("JSON.parse(text)")

internal fun encodeUtf8(s: String): dynamic = js("new TextEncoder().encode(s)")

internal fun base64UrlToBytes(b64url: String): dynamic =
    js("(function(s){s=s.replace(/-/g,'+').replace(/_/g,'/');while(s.length%4)s+='=';var b=atob(s);var n=b.length;var a=new Uint8Array(n);for(var i=0;i<n;i++)a[i]=b.charCodeAt(i);return a;})(b64url)")

internal fun decodeJwtSegment(seg: String): dynamic =
    js("(function(s){s=s.replace(/-/g,'+').replace(/_/g,'/');while(s.length%4)s+='=';var b=atob(s);var n=b.length;var a=new Uint8Array(n);for(var i=0;i<n;i++)a[i]=b.charCodeAt(i);return JSON.parse(new TextDecoder().decode(a));})(seg)")

private data class Es256KeyIdentity(
    val kid: String?,
    val curve: String,
    val x: String,
    val y: String,
    val importOptions: String,
)

private sealed interface Es256Key {
    class Loading(val promise: Promise<Any>) : Es256Key
    class Ready(val key: Any) : Es256Key
}

private val importedEs256Keys = LinkedHashMap<Es256KeyIdentity, Es256Key>()

private suspend fun verifyEs256(jwk: dynamic, signature: dynamic, data: dynamic): Boolean {
    val identity = es256KeyIdentityOf(jwk) ?: return false
    val key = cachedEs256Key(identity, jwk) ?: return false
    return verifyEs256Key(key, signature, data).await()
}

private suspend fun cachedEs256Key(identity: Es256KeyIdentity, jwk: dynamic): Any? {
    val cached = importedEs256Keys[identity]
    if (cached is Es256Key.Ready) return cached.key
    val loading = (cached as? Es256Key.Loading) ?: Es256Key.Loading(importEs256(jwk)).also {
        importedEs256Keys.remember(identity, it, IMPORTED_ES256_KEY_LIMIT)
    }
    val key = try {
        loading.promise.await()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        if (importedEs256Keys[identity] === loading) importedEs256Keys.remove(identity)
        return null
    }
    if (importedEs256Keys[identity] === loading) importedEs256Keys[identity] = Es256Key.Ready(key)
    return key
}

private fun importEs256(jwk: dynamic): Promise<Any> =
    js("crypto.subtle.importKey('jwk',jwk,{name:'ECDSA',namedCurve:'P-256'},false,['verify'])").unsafeCast<Promise<Any>>()

private fun verifyEs256Key(key: Any, signature: dynamic, data: dynamic): Promise<Boolean> =
    js("crypto.subtle.verify({name:'ECDSA',hash:{name:'SHA-256'}},key,signature,data)").unsafeCast<Promise<Boolean>>()

internal fun dynString(value: dynamic): String? =
    if (jsTypeOf(value) == "string") value.unsafeCast<String>() else null

internal fun dynNumber(value: dynamic): Double? =
    if (jsTypeOf(value) == "number") value.unsafeCast<Double>() else null

internal fun dynStringList(value: dynamic): List<String> {
    if (jsTypeOf(value) == "string") return listOf(value.unsafeCast<String>())
    if (!(js("Array.isArray(value)") as Boolean)) return emptyList()
    val length = value.length as Int
    val out = ArrayList<String>(length)
    for (index in 0 until length) dynString(value[index])?.let { out.add(it) }
    return out
}
