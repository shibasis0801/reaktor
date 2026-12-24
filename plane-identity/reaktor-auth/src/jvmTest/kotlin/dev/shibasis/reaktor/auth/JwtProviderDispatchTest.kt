package dev.shibasis.reaktor.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.util.DefaultResourceRetriever
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import dev.shibasis.reaktor.auth.api.LoginRequest
import dev.shibasis.reaktor.auth.jwt.JwtVerifier
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.jwt.UserAuthenticationProvider
import dev.shibasis.reaktor.service.Environment
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.URI
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JwtProviderDispatchTest {
    @Test
    fun delayedJwksKeepsCallerResponsiveAndEachProviderCachesAndRefreshesKeys() = runBlocking {
        val google = UserAuthenticationProvider.Google(listOf("google-fixture"))
        val apple = UserAuthenticationProvider.Apple(listOf("apple-fixture"))
        val firstKey = RSAKeyGenerator(2048).keyID("initial").generate()
        val rotatedKey = RSAKeyGenerator(2048).keyID("rotated").generate()
        val currentKey = AtomicReference(firstKey.toPublicJWK())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hits = mapOf(google.jwksUrl to AtomicInteger(), apple.jwksUrl to AtomicInteger())
        val sources = mapOf(google.jwksUrl to AtomicInteger(), apple.jwksUrl to AtomicInteger())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val providers = listOf(google, apple)
        val routes = providers.associate { it.jwksUrl to "/${it.userProvider.name.lowercase()}" }
        for ((providerUrl, path) in routes) {
            server.createContext(path) { exchange ->
                try {
                    if (hits.getValue(providerUrl).incrementAndGet() == 1 && providerUrl == google.jwksUrl) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    val body = JWKSet(currentKey.get()).toString().toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                } finally {
                    exchange.close()
                }
            }
        }
        server.start()
        try {
            val verifier = JwtVerifier(providers, SigningKeys.ephemeralForTesting()) { provider ->
                val url = provider.toExternalForm()
                sources.getValue(url).incrementAndGet()
                JWKSourceBuilder.create<com.nimbusds.jose.proc.SecurityContext>(
                    URI("http://127.0.0.1:${server.address.port}${routes.getValue(url)}").toURL(),
                    DefaultResourceRetriever(3_000, 12_000),
                ).rateLimited(false).build()
            }

            Executors.newSingleThreadExecutor { Thread(it, "jwks-test-event-loop") }.asCoroutineDispatcher().use { caller ->
                val callerThread = withContext(caller) { Thread.currentThread() }
                val googleRequest = request(google, firstKey)
                val initial = async(caller) { verifier(googleRequest).getOrThrow() }
                try {
                    assertTrue(entered.await(6, TimeUnit.SECONDS))
                    val concurrent = async(caller) { verifier(googleRequest).getOrThrow() }
                    val probe = withTimeout(3_000) { withContext(caller) { Thread.currentThread() } }
                    assertSame(callerThread, probe)
                    assertFalse(initial.isCompleted)
                    release.countDown()
                    assertEquals(UserProvider.GOOGLE, initial.await().provider)
                    assertEquals(UserProvider.GOOGLE, concurrent.await().provider)
                } finally {
                    release.countDown()
                }
                val appleRequest = request(apple, firstKey)
                repeat(2) { assertEquals(UserProvider.APPLE, verifier(appleRequest).getOrThrow().provider) }
            }

            for (provider in providers) {
                assertEquals(1, hits.getValue(provider.jwksUrl).get())
                assertEquals(1, sources.getValue(provider.jwksUrl).get())
            }
            val cached = providers.associateWith(verifier::getProcessor)
            currentKey.set(rotatedKey.toPublicJWK())
            for (provider in providers) {
                assertEquals(provider.userProvider, verifier(request(provider, rotatedKey)).getOrThrow().provider)
                assertSame(cached.getValue(provider), verifier.getProcessor(provider))
                assertEquals(2, hits.getValue(provider.jwksUrl).get())
                assertEquals(1, sources.getValue(provider.jwksUrl).get())
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    private fun request(provider: UserAuthenticationProvider.External, key: RSAKey): LoginRequest {
        val claims = JWTClaimsSet.Builder()
            .subject("provider-fixture")
            .issuer(provider.issuer)
            .audience(provider.audiences.single())
            .claim("email", "fixture@example.test")
            .expirationTime(Date(System.currentTimeMillis() + 60_000))
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build()
        val token = SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
        return LoginRequest(token, "provider-fixture", provider.userProvider, environment = Environment.STAGE)
    }

    @Test
    fun externalVerifierEnforcesIssuerPinningExpClaimNonceAndAppScope() = runBlocking {
        val key = RSAKeyGenerator(2048).keyID("sec-key").generate()
        val appA = UserAuthenticationProvider.Google(listOf("client-app-a"), appId = "app-a")
        val appB = UserAuthenticationProvider.Apple(listOf("client-app-b"), appId = "app-b")
        val verifier = JwtVerifier(listOf(appA, appB), SigningKeys.ephemeralForTesting()) {
            com.nimbusds.jose.jwk.source.ImmutableJWKSet(JWKSet(key.toPublicJWK()))
        }

        fun sign(builder: JWTClaimsSet.Builder.() -> Unit): String {
            val claims = JWTClaimsSet.Builder()
                .subject("sub-1")
                .claim("email", "user@example.test")
                .apply(builder)
                .build()
            val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build()
            return SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
        }

        val future = Date(System.currentTimeMillis() + 60_000)
        // Missing exp claim rejected
        val noExp = sign { issuer(appA.issuer).audience("client-app-a") }
        assertTrue(verifier(LoginRequest(noExp, "app-a", UserProvider.GOOGLE, environment = Environment.STAGE)).isFailure)

        // Wrong issuer rejected
        val wrongIss = sign { issuer("https://evil.example").audience("client-app-a").expirationTime(future) }
        assertTrue(verifier(LoginRequest(wrongIss, "app-a", UserProvider.GOOGLE, environment = Environment.STAGE)).isFailure)

        // Cross-app token rejected when providers are app-scoped
        val validForAppA = sign { issuer(appA.issuer).audience("client-app-a").expirationTime(future).claim("nonce", "n-123") }
        assertTrue(verifier(LoginRequest(validForAppA, "other-app", UserProvider.GOOGLE, environment = Environment.STAGE)).isFailure)

        // Wrong nonce rejected, matching nonce accepted
        assertTrue(verifier(LoginRequest(validForAppA, "app-a", UserProvider.GOOGLE, nonce = "wrong", environment = Environment.STAGE)).isFailure)
        assertTrue(verifier(LoginRequest(validForAppA, "app-a", UserProvider.GOOGLE, nonce = "n-123", environment = Environment.STAGE)).isSuccess)
    }
}
