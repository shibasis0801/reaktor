package dev.shibasis.reaktor.cloudflare.security

import dev.shibasis.reaktor.cloudflare.JwtVerification
import dev.shibasis.reaktor.cloudflare.KvNamespace
import dev.shibasis.reaktor.cloudflare.RawKvNamespace
import dev.shibasis.reaktor.cloudflare.WorkerJwtVerifier
import dev.shibasis.reaktor.cloudflare.clearJwksMemoryForTest
import dev.shibasis.reaktor.cloudflare.fixture
import dev.shibasis.reaktor.cloudflare.token
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.promise
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class WorkerJwtVerifierResilienceTest {
    private val aud = listOf("fixture-api")

    @Test fun hardExpiryEnforcesExact300SecondBoundaryDuringOutage() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        var failNetwork = false
        val guardedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
            if (failNetwork) {
                Promise.resolve<dynamic>(js("new Response('outage', {status: 503})"))
            } else {
                originalFetch(url, init).unsafeCast<Promise<dynamic>>()
            }
        }
        js("globalThis.fetch = guardedFetch")
        try {
            val verifier = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/hard-expiry-300s",
                cacheTtlSeconds = 300,
                staleGraceSeconds = 0,
            )
            val jwt = token(f, "old")
            assertEquals("reader", verifier.verify(jwt, aud)?.subject)
            failNetwork = true
            f.age(299_999)
            assertEquals("reader", verifier.verify(jwt, aud)?.subject, "Key at 299,999ms must remain valid")
            f.age(1)
            assertEquals(
                JwtVerification.KeysUnavailable,
                verifier.verifyResult(jwt, aud),
                "Key at exact 300,000ms must fail closed with KeysUnavailable",
            )
            f.age(1)
            assertEquals(
                JwtVerification.KeysUnavailable,
                verifier.verifyResult(jwt, aud),
                "Key at 300,001ms must fail closed with KeysUnavailable",
            )
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun keyRemovedWhileSignatureVerificationSuspendedIsRejected() = GlobalScope.promise {
        val f = fixture()
        val originalVerify: dynamic = js("crypto.subtle.verify")
        try {
            val verifier = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/suspended-rotation",
                cacheTtlSeconds = 300,
                staleGraceSeconds = 0,
            )
            val oldToken = token(f, "old")
            assertEquals("reader", verifier.verify(oldToken, aud)?.subject)
            f.rotate()
            val newToken = token(f, "new")
            var releaseOldVerify: (() -> Unit)? = null
            var pausedOld = false
            val interceptedVerify: (dynamic, dynamic, dynamic, dynamic) -> Promise<dynamic> =
                { alg, key, sig, data ->
                    val actual = originalVerify.call(js("crypto.subtle"), alg, key, sig, data)
                        .unsafeCast<Promise<dynamic>>()
                    if (!pausedOld) {
                        pausedOld = true
                        js("new Promise(function(resolve) { releaseOldVerify = function() { resolve(actual); }; })")
                            .unsafeCast<Promise<dynamic>>()
                    } else {
                        actual
                    }
                }
            js("crypto.subtle.verify = interceptedVerify")
            coroutineScope {
                val slowOld = async { verifier.verifyResult(oldToken, aud) }
                js("new Promise(function(r) { setTimeout(r, 10); })").unsafeCast<Promise<Unit>>().await()
                assertEquals("reader", verifier.verify(newToken, aud)?.subject)
                releaseOldVerify?.invoke()
                assertEquals(JwtVerification.Invalid, slowOld.await())
            }
        } finally {
            js("crypto.subtle.verify = originalVerify")
            f.restore()
        }
    }

    @Test fun malformedReplacementJwksDoesNotOverwriteValidCacheAndPreservesKeysUnavailable() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        var returnMalformed = false
        val badBody = """{"keys":[{"kty":"RSA","kid":"bad"}]}"""
        val guardedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
            if (returnMalformed) {
                Promise.resolve<dynamic>(js("new Response(badBody, {status: 200})"))
            } else {
                originalFetch(url, init).unsafeCast<Promise<dynamic>>()
            }
        }
        js("globalThis.fetch = guardedFetch")
        try {
            val verifier = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/malformed-replace",
                cacheTtlSeconds = 300,
                staleGraceSeconds = 0,
            )
            val oldToken = token(f, "old")
            assertEquals("reader", verifier.verify(oldToken, aud)?.subject)
            returnMalformed = true
            val missingKidToken = token(f, "unknown-during-outage")
            assertEquals(JwtVerification.KeysUnavailable, verifier.verifyResult(missingKidToken, aud))
            assertEquals("reader", verifier.verify(oldToken, aud)?.subject)
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun persistentCachesAreIsolatedByTrustDomainIssuer() = GlobalScope.promise {
        val f = fixture()
        try {
            val kv = KvNamespace(f.kv.unsafeCast<RawKvNamespace>())
            val sharedUrl = "https://shared-jwks.invalid/jwks.json"
            val verifierA = WorkerJwtVerifier("https://fixture.invalid", sharedUrl, kv = kv)
            val verifierB = WorkerJwtVerifier("https://other-issuer.invalid", sharedUrl, kv = kv)
            assertEquals("reader", verifierA.verify(token(f, "old"), aud)?.subject)
            val readsAfterA = f.reads as Int
            assertNull(verifierB.verify(token(f, "old"), aud))
            assertTrue((f.reads as Int) > readsAfterA)
        } finally {
            f.restore()
        }
    }

    @Test fun cancelledLeaderDoesNotPoisonWaitingCallersDuringRefresh() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/cancel-leader")
            assertNotNull(verifier.verify(token(f, "old"), aud))
            f.rotate()
            val rotatedToken = token(f, "new")
            val delayedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
                js("new Promise(function(resolve){setTimeout(resolve, 40)})").unsafeCast<Promise<Unit>>()
                    .then { originalFetch(url, init).unsafeCast<Promise<dynamic>>() }
            }
            js("globalThis.fetch = delayedFetch")

            coroutineScope {
                val leader = async { verifier.verify(rotatedToken, aud)?.subject }
                val follower = async { verifier.verify(rotatedToken, aud)?.subject }
                leader.cancel()
                assertEquals("reader", follower.await())
            }
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun threeKeyRotationImmediatelyRejectsRemovedKeyAfterRefresh() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val extraPair: dynamic =
                js("crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},true,['sign','verify'])")
                    .unsafeCast<Promise<dynamic>>().await()
            val extraJwk: dynamic = js("crypto.subtle.exportKey('jwk',extraPair.publicKey)")
                .unsafeCast<Promise<dynamic>>().await()
            extraJwk.kid = "third"
            extraJwk.alg = "ES256"
            val oldSet = js("JSON.parse(f.pinned)")
            val oldJwk = oldSet.keys[0]
            var removedOld = false
            val customFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
                originalFetch(url, init).unsafeCast<Promise<dynamic>>().then { response: dynamic ->
                    response.json().unsafeCast<Promise<dynamic>>().then { body: dynamic ->
                        val activeKey = body.keys[0]
                        val keys = if (removedOld) js("[activeKey, extraJwk]") else js("[oldJwk, activeKey, extraJwk]")
                        js("Response.json({keys: keys})")
                    }
                }
            }
            js("globalThis.fetch = customFetch")
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/three-keys")
            val oldToken = token(f, "old")
            assertEquals("reader", verifier.verify(oldToken, aud)?.subject)
            f.rotate()
            removedOld = true
            val newToken = token(f, "new")
            assertEquals("reader", verifier.verify(newToken, aud)?.subject)
            assertNull(verifier.verify(oldToken, aud), "Removed key must be rejected immediately after refresh")
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun clockStepBackReplacesFutureCachedJwksInsteadOfFailing() = GlobalScope.promise {
        val f = fixture()
        val realDateNow: dynamic = js("Date.now")
        val baseNow = (js("Date.now()") as Double)
        var currentNow = baseNow + 3_600_000.0
        val mockNow: () -> Double = { currentNow }
        js("Date.now = mockNow")
        try {
            val verifier = WorkerJwtVerifier("https://fixture.invalid", "https://fixture.invalid/clock-step-back")
            assertEquals("reader", verifier.verify(token(f, "old"), aud)?.subject)
            currentNow = baseNow
            assertEquals("reader", verifier.verify(token(f, "old"), aud)?.subject)
        } finally {
            js("Date.now = realDateNow")
            f.restore()
        }
    }

    @Test fun persistentKvIsIsolatedByJwksUrlAndRejectsUntaggedPayloads() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val kv = KvNamespace(f.kv.unsafeCast<RawKvNamespace>())
            val verifierA = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/url-alpha",
                kv = kv,
                cacheKey = "shared-key",
            )
            val verifierB = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/url-beta",
                kv = kv,
                cacheKey = "shared-key",
            )
            assertEquals("reader", verifierA.verify(token(f, "old"), aud)?.subject)
            val readsAfterA = f.reads as Int
            clearJwksMemoryForTest()
            f.held.clear()
            assertEquals("reader", verifierB.verify(token(f, "old"), aud)?.subject)
            assertTrue(
                (f.reads as Int) > readsAfterA,
                "Different jwksUrl under the same issuer and cacheKey must not reuse another URL's KV entry",
            )

            // Raw untagged KV entry must be rejected fail-closed rather than trusted.
            val untaggedUrl = "https://fixture.invalid/url-untagged"
            f.kv.put("shared-key::https://fixture.invalid::$untaggedUrl", f.pinned).unsafeCast<Promise<Unit>>().await()
            val failFetch: (dynamic, dynamic) -> Promise<dynamic> = { _, _ ->
                Promise.resolve<dynamic>(js("new Response('down', {status: 503})"))
            }
            js("globalThis.fetch = failFetch")
            val untaggedVerifier = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = untaggedUrl,
                kv = kv,
                cacheKey = "shared-key",
            )
            assertEquals(
                JwtVerification.KeysUnavailable,
                untaggedVerifier.verifyResult(token(f, "old"), aud),
                "Untagged persistent KV JWKS payload must be rejected fail-closed",
            )
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun unimportableEcKeyInReplacementJwksDoesNotPoisonValidCache() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        var returnUnimportable = false
        val badCurveBody =
            """{"keys":[{"kty":"EC","crv":"P-256","kid":"bad-curve",""" +
                """"x":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",""" +
                """"y":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}]}"""
        val guardedFetch: (dynamic, dynamic) -> Promise<dynamic> = { url, init ->
            if (returnUnimportable) {
                Promise.resolve<dynamic>(js("new Response(badCurveBody, {status: 200})"))
            } else {
                originalFetch(url, init).unsafeCast<Promise<dynamic>>()
            }
        }
        js("globalThis.fetch = guardedFetch")
        try {
            val verifier = WorkerJwtVerifier(
                issuer = "https://fixture.invalid",
                jwksUrl = "https://fixture.invalid/unimportable-ec",
                cacheTtlSeconds = 300,
                staleGraceSeconds = 0,
            )
            val oldToken = token(f, "old")
            assertEquals("reader", verifier.verify(oldToken, aud)?.subject)

            returnUnimportable = true
            val missingKidToken = token(f, "bad-curve")
            assertEquals(
                JwtVerification.KeysUnavailable,
                verifier.verifyResult(missingKidToken, aud),
                "Replacement JWKS whose EC P-256 keys fail crypto.subtle.importKey must fail closed",
            )
            assertEquals(
                "reader",
                verifier.verify(oldToken, aud)?.subject,
                "Valid cached keyset must not be replaced by an unimportable EC keyset",
            )
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }

    @Test fun unimportablePersistentCacheAndKvJwksAreRejectedFailClosedDuringOutage() = GlobalScope.promise {
        val f = fixture()
        val originalFetch: dynamic = js("globalThis.fetch")
        try {
            val kv = KvNamespace(f.kv.unsafeCast<RawKvNamespace>())
            val issuer = "https://fixture.invalid"
            val cacheKey = "persist-import-check"
            val urlCache = "https://fixture.invalid/corrupt-cache-api"
            val urlKv = "https://fixture.invalid/corrupt-kv"
            val oldToken = token(f, "old")

            // Prime Cache API key slot so we can poison that exact persistentCacheUrl with a fresh,
            // trust-domain-tagged, structurally valid, cryptographically UNIMPORTABLE EC P-256 JWK.
            val primingVerifier = WorkerJwtVerifier(issuer, urlCache, cacheKey = cacheKey, cacheTtlSeconds = 300, staleGraceSeconds = 0)
            assertEquals("reader", primingVerifier.verify(oldToken, aud)?.subject)
            val cacheKeyUrl = js("Array.from(f.held.keys())[0]") as String
            val nowMs = js("Date.now()") as Double
            val corruptTaggedCacheJson =
                """{"keys":[{"kty":"EC","crv":"P-256","kid":"old",""" +
                    """"x":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",""" +
                    """"y":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}],""" +
                    """"_reaktorFetchedAt":$nowMs,"_reaktorIssuer":"$issuer",""" +
                    """"_reaktorJwksUrl":"$urlCache","_reaktorCacheKey":"$cacheKey"}"""
            js("f.held.set(cacheKeyUrl, new Response(corruptTaggedCacheJson, {status: 200}))")
            clearJwksMemoryForTest()

            val outageFetch: (dynamic, dynamic) -> Promise<dynamic> = { _, _ ->
                Promise.resolve<dynamic>(js("new Response('outage', {status: 503})"))
            }
            js("globalThis.fetch = outageFetch")

            val cacheVerifier = WorkerJwtVerifier(issuer, urlCache, cacheKey = cacheKey, cacheTtlSeconds = 300, staleGraceSeconds = 0)
            assertEquals(
                JwtVerification.KeysUnavailable,
                cacheVerifier.verifyResult(oldToken, aud),
                "Tagged fresh unimportable Cache API JWKS must be rejected as corrupt cache (KeysUnavailable, never Invalid)",
            )

            // Same check for a fresh, trust-domain-tagged, unimportable KV entry during outage.
            val corruptTaggedKvJson =
                """{"keys":[{"kty":"EC","crv":"P-256","kid":"old",""" +
                    """"x":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",""" +
                    """"y":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}],""" +
                    """"_reaktorFetchedAt":$nowMs,"_reaktorIssuer":"$issuer",""" +
                    """"_reaktorJwksUrl":"$urlKv","_reaktorCacheKey":"$cacheKey"}"""
            f.kv.put("$cacheKey::$issuer::$urlKv", corruptTaggedKvJson).unsafeCast<Promise<Unit>>().await()
            clearJwksMemoryForTest()

            val kvVerifier = WorkerJwtVerifier(issuer, urlKv, kv = kv, cacheKey = cacheKey, cacheTtlSeconds = 300, staleGraceSeconds = 0)
            assertEquals(
                JwtVerification.KeysUnavailable,
                kvVerifier.verifyResult(oldToken, aud),
                "Tagged fresh unimportable KV JWKS must be rejected as corrupt cache (KeysUnavailable, never Invalid)",
            )

            // Once network recovers, rejecting corrupt KV allows falling through to fresh network JWKS.
            js("globalThis.fetch = originalFetch")
            f.age(6_000)
            assertEquals(
                "reader",
                kvVerifier.verify(oldToken, aud)?.subject,
                "Rejecting unimportable KV entry must allow clean fallback to valid network JWKS",
            )
        } finally {
            js("globalThis.fetch = originalFetch")
            f.restore()
        }
    }
}
