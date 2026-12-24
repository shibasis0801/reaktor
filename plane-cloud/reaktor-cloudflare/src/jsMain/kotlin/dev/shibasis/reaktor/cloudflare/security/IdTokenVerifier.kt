package dev.shibasis.reaktor.cloudflare.security

import dev.shibasis.reaktor.cloudflare.WorkerExecutionContext
import dev.shibasis.reaktor.cloudflare.WorkerJwtVerifier
import dev.shibasis.reaktor.cloudflare.abortSignalTimeout
import dev.shibasis.reaktor.cloudflare.base64UrlToBytes
import dev.shibasis.reaktor.cloudflare.cacheApiRead
import dev.shibasis.reaktor.cloudflare.cacheApiWrite
import dev.shibasis.reaktor.cloudflare.cachePut
import dev.shibasis.reaktor.cloudflare.decodeJwtSegment
import dev.shibasis.reaktor.cloudflare.dynNumber
import dev.shibasis.reaktor.cloudflare.dynString
import dev.shibasis.reaktor.cloudflare.dynStringList
import dev.shibasis.reaktor.cloudflare.encodeUtf8
import dev.shibasis.reaktor.cloudflare.nowSeconds
import dev.shibasis.reaktor.cloudflare.parseJson
import dev.shibasis.reaktor.cloudflare.selectKey
import dev.shibasis.reaktor.cloudflare.waitUntil
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.await
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.Promise

/**
 * Who signed in, as a sign-in provider vouches for it: the provider's OpenID Connect ID token,
 * verified inside a Worker with nothing but the provider's published keys.
 *
 * [WorkerJwtVerifier] checks tokens a Reaktor auth server issued (ES256). This checks the token the
 * app got from Google or Apple *before* any server of ours was involved (RS256), which is what lets
 * a Worker on its own be the whole account system: verify this once at sign-in, then hand the
 * device a credential of the Worker's own.
 *
 *   1. pin `alg=RS256` — the header does not get to choose,
 *   2. find the key by `kid` in the provider's JWKS, fetching it again once on a miss (rotation),
 *   3. verify RSASSA-PKCS1-v1_5 / SHA-256 with Web Crypto,
 *   4. check `iss` against the provider, `aud` against the app's own client ids, `exp`, and that
 *      `iat` is not from the future.
 *
 * The audience check is not optional: a Google ID token for *any* app is signed by the same keys,
 * so without it a token from someone else's app would sign into this one.
 */
class IdTokenVerifier(
    private val providers: List<IdentityProvider>,
    private val executionContext: WorkerExecutionContext? = null,
) {

    suspend fun verify(token: String): VerifiedIdentity? {
        val parts = token.split(".")
        if (parts.size != 3) return null
        val header = runCatching { decodeJwtSegment(parts[0]) }.getOrNull() ?: return null
        if (dynString(header.alg) != "RS256") return null
        val payload = runCatching { decodeJwtSegment(parts[1]) }.getOrNull() ?: return null

        val issuer = dynString(payload.iss) ?: return null
        val provider = providers.firstOrNull { issuer in it.issuers } ?: return null
        val kid = dynString(header.kid)

        var key = selectKey(keys(provider, refresh = false), kid)
        if (key == null || (kid != null && dynString(key.kid) != kid)) {
            key = selectKey(keys(provider, refresh = true), kid) ?: return null
        }
        val valid = try {
            verifyRs256(key, base64UrlToBytes(parts[2]), encodeUtf8(parts[0] + "." + parts[1]))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
        if (!valid) return null

        val now = nowSeconds()
        val expires = dynNumber(payload.exp) ?: return null
        if (now >= expires) return null
        val issuedAt = dynNumber(payload.iat)
        if (issuedAt != null && issuedAt > now + CLOCK_SKEW_SECONDS) return null
        if (dynStringList(payload.aud).none { it in provider.audiences }) return null
        val subject = dynString(payload.sub)?.takeIf { it.isNotBlank() } ?: return null

        return VerifiedIdentity(
            provider = provider.id,
            subject = subject,
            email = dynString(payload.email),
            nonce = dynString(payload.nonce),
        )
    }

    private suspend fun keys(provider: IdentityProvider, refresh: Boolean): dynamic {
        provider.jwksJson?.let { return parseJson(it) }
        val url = provider.jwksUrl
        val cached = cache[url]
        val now = nowSeconds()
        if (!refresh) {
            if (cached != null && now >= cached.fetchedAt && now - cached.fetchedAt < CACHE_SECONDS) {
                return cached.jwks
            }
            readCachedJwks(url, now)?.let { fromColo ->
                cache[url] = fromColo
                return fromColo.jwks
            }
        }
        val lastRefresh = refreshes[url]
        if (cached != null && lastRefresh != null && now - lastRefresh in 0.0..REFRESH_COOLDOWN_SECONDS) {
            return cached.jwks
        }
        if (cached != null) refreshes[url] = now
        val text = fetchText(url) ?: return cached?.jwks
        val jwks = runCatching { parseJson(text) }.getOrNull() ?: return cached?.jwks
        val keyList = jwks.keys
        if (!isArray(keyList)) return cached?.jwks
        if (refresh && cached == null) refreshes[url] = now
        jwks._reaktorFetchedAt = now
        val dated = stringifyObject(jwks)
        cache[url] = Cached(jwks, now)
        persistJwks(url, dated)
        return jwks
    }

    private suspend fun readCachedJwks(url: String, now: Double): Cached? {
        val text = cacheApiRead(url) ?: return null
        val parsed = runCatchingCancellable { parseJson(text) }.getOrNull() ?: return null
        val fetchedAt = dynNumber(parsed._reaktorFetchedAt) ?: 0.0
        if (now < fetchedAt || now - fetchedAt >= CACHE_SECONDS) return null
        return Cached(parsed, fetchedAt)
    }

    private suspend fun persistJwks(url: String, dated: String) {
        val ttl = CACHE_SECONDS.toInt()
        val ctx = executionContext
        if (ctx != null) {
            ctx.waitUntil(cachePut(url, dated, ttl).catch { null }.unsafeCast<Promise<Any?>>())
        } else {
            cacheApiWrite(url, dated, ttl)
        }
    }

    private class Cached(val jwks: dynamic, val fetchedAt: Double)

    private companion object {
        const val CACHE_SECONDS = 3600.0
        const val CLOCK_SKEW_SECONDS = 300.0
        const val REFRESH_COOLDOWN_SECONDS = 30.0

        val cache = mutableMapOf<String, Cached>()
        val refreshes = mutableMapOf<String, Double>()
    }
}

/**
 * A sign-in provider this Worker accepts, and the client ids of the app it accepts them for.
 *
 * [jwksJson] pins the keys instead of fetching them — for tests, never for a deployed Worker.
 */
class IdentityProvider(
    val id: String,
    val issuers: Set<String>,
    val jwksUrl: String,
    val audiences: Set<String>,
    val jwksJson: String? = null,
) {
    init {
        require(audiences.isNotEmpty()) { "$id: at least one audience (the app's client id) is required" }
    }

    companion object {
        /** [audiences]: the OAuth client ids the app signs in with (Android's server id, iOS's id). */
        fun google(audiences: Set<String>) = IdentityProvider(
            id = "google",
            issuers = setOf("https://accounts.google.com", "accounts.google.com"),
            jwksUrl = "https://www.googleapis.com/oauth2/v3/certs",
            audiences = audiences,
        )

        /** [audiences]: the iOS bundle id, and the Services ID used off Apple platforms. */
        fun apple(audiences: Set<String>) = IdentityProvider(
            id = "apple",
            issuers = setOf("https://appleid.apple.com"),
            jwksUrl = "https://appleid.apple.com/auth/keys",
            audiences = audiences,
        )
    }
}

/**
 * [subject] is stable per provider and per app developer — the account key. [email] is what the
 * provider said at sign-in and may be a relay address (Apple) or missing; never key anything on it.
 */
data class VerifiedIdentity(
    val provider: String,
    val subject: String,
    val email: String?,
    val nonce: String?,
)

private const val ID_TOKEN_JWKS_TIMEOUT_MILLIS = 5_000.0
private const val IMPORTED_RS256_KEY_LIMIT = 64

private data class Rs256KeyIdentity(
    val kid: String?,
    val n: String,
    val e: String,
    val importOptions: String,
)

private val importedRs256Keys = LinkedHashMap<Rs256KeyIdentity, Any>()

private suspend fun fetchText(url: String): String? {
    val init = js("({})")
    val signal: Any? = abortSignalTimeout(ID_TOKEN_JWKS_TIMEOUT_MILLIS)
    if (signal != null) init.signal = signal
    val response = runCatchingCancellable {
        fetchDynamic(url, init).await()
    }.getOrNull()
    if (response == null || !(response.ok as Boolean)) return null
    return runCatchingCancellable { response.text().unsafeCast<Promise<String>>().await() }.getOrNull()
}

private fun fetchDynamic(url: String, init: dynamic): Promise<dynamic> =
    js("fetch(url, init)").unsafeCast<Promise<dynamic>>()

private fun isArray(value: dynamic): Boolean = js("Array.isArray(value)") as Boolean

private fun stringifyObject(value: dynamic): String = js("JSON.stringify(value)").unsafeCast<String>()

private fun rs256ImportOptions(jwk: dynamic): String =
    js("JSON.stringify({kty:jwk.kty,alg:jwk.alg,use:jwk.use,key_ops:jwk.key_ops,ext:jwk.ext})")
        .unsafeCast<String>()

private suspend fun verifyRs256(jwk: dynamic, signature: dynamic, data: dynamic): Boolean {
    val identity = Rs256KeyIdentity(
        kid = dynString(jwk.kid),
        n = dynString(jwk.n) ?: return false,
        e = dynString(jwk.e) ?: return false,
        importOptions = rs256ImportOptions(jwk),
    )
    val key = cachedRs256Key(identity, jwk) ?: return false
    return verifyRs256Key(key, signature, data).await()
}

private suspend fun cachedRs256Key(identity: Rs256KeyIdentity, jwk: dynamic): Any? {
    importedRs256Keys[identity]?.let { return it }
    val key = runCatchingCancellable { importRs256(jwk).await() }.getOrNull() ?: return null
    if (importedRs256Keys.size >= IMPORTED_RS256_KEY_LIMIT && identity !in importedRs256Keys) {
        importedRs256Keys.remove(importedRs256Keys.keys.first())
    }
    importedRs256Keys[identity] = key
    return key
}

private fun importRs256(jwk: dynamic): Promise<Any> =
    js("crypto.subtle.importKey('jwk',jwk,{name:'RSASSA-PKCS1-v1_5',hash:{name:'SHA-256'}},false,['verify'])")
        .unsafeCast<Promise<Any>>()

private fun verifyRs256Key(key: Any, signature: dynamic, data: dynamic): Promise<Boolean> =
    js("crypto.subtle.verify({name:'RSASSA-PKCS1-v1_5'},key,signature,data)").unsafeCast<Promise<Boolean>>()
