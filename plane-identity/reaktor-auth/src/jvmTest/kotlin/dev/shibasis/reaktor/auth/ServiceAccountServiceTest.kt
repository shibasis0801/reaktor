package dev.shibasis.reaktor.auth

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import dev.shibasis.reaktor.auth.jwt.JwtMinter
import dev.shibasis.reaktor.auth.jwt.JwtVerifier
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.kernel.AuthDefaults
import dev.shibasis.reaktor.auth.services.CLIENT_ASSERTION_TYPE_JWT_BEARER
import dev.shibasis.reaktor.auth.services.ServiceAccountService
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.sql.Connection
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.core.eq

/**
 * Flow-B server-to-server auth against in-memory H2: client_credentials with a shared secret and with
 * RFC 7523 `private_key_jwt`, plus audience-binding and scope down-scoping.
 */
class ServiceAccountServiceTest {
    private val signingKeys = SigningKeys.ephemeralForTesting()
    private val minter = JwtMinter(signingKeys)
    private val verifier = JwtVerifier(emptyList(), signingKeys)
    private val service = ServiceAccountService(minter)

    @BeforeTest
    fun setup() = AuthDbFixture.ensure()

    private fun sha256(value: String): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    private fun ecKey(kid: String): ECKey =
        ECKeyGenerator(Curve.P_256).keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()

    private fun clientAssertion(clientId: String, key: ECKey, audience: String = AuthDefaults.ISSUER): String {
        val now = Date()
        val claims = JWTClaimsSet.Builder()
            .issuer(clientId).subject(clientId).audience(audience)
            .jwtID(UUID.randomUUID().toString())
            .issueTime(now).expirationTime(Date(now.time + 60_000))
            .build()
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("JWT")).build()
        return SignedJWT(header, claims).apply { sign(ECDSASigner(key)) }.serialize()
    }

    @Test
    fun clientCredentialsWithSecretMintsAudienceBoundScopeIntersectedToken() = runBlocking<Unit> {
        val (appId, _) = AuthDbFixture.seedUser()
        val clientId = "svc-${UUID.randomUUID()}"
        val secret = "s3cr3t-value"
        AuthDbFixture.seedServiceAccount(
            clientId, appId, authMethod = "SECRET", secretHash = sha256(secret),
            scopes = "telemetry:write telemetry:read", allowedAudiences = """["telemetry"]""",
        )

        val result = service.issueClientCredentialsToken(
            clientId = clientId, clientSecret = secret, clientAssertion = null, clientAssertionType = null,
            audience = "telemetry", requestedScopes = listOf("telemetry:write"), ttlSeconds = 300,
        )
        assertNotNull(result)
        assertEquals(listOf("telemetry:write"), result.scopes, "requested ∩ granted")

        val claims = verifier.verifyReaktorToken(result.accessToken, listOf("telemetry")).getOrNull()
        assertNotNull(claims)
        assertEquals("service", claims.getStringClaim("principal_type"))
    }

    @Test
    fun wrongSecretIsRejected() = runBlocking<Unit> {
        val (appId, _) = AuthDbFixture.seedUser()
        val clientId = "svc-${UUID.randomUUID()}"
        AuthDbFixture.seedServiceAccount(clientId, appId, authMethod = "SECRET", secretHash = sha256("right"))
        assertNull(
            service.issueClientCredentialsToken(clientId, "wrong", null, null, "reaktor-mcp", emptyList(), 300)
        )
    }

    @Test
    fun missingMalformedAndWrongLengthDigestsAreRejected() = runBlocking {
        val appId = AuthDbFixture.seedApp()
        for (digest in listOf(null, "invalid!", "AA==")) {
            val clientId = "svc-${UUID.randomUUID()}"
            AuthDbFixture.seedServiceAccount(clientId, appId, authMethod = "SECRET", secretHash = digest)
            assertNull(service.authenticateClient(clientId, "test-secret", null, null))
        }
    }

    @Test
    fun disallowedAudienceIsRejected() = runBlocking<Unit> {
        val (appId, _) = AuthDbFixture.seedUser()
        val clientId = "svc-${UUID.randomUUID()}"
        AuthDbFixture.seedServiceAccount(
            clientId, appId, authMethod = "SECRET", secretHash = sha256("s"),
            allowedAudiences = """["allowed-aud"]""",
        )
        assertNull(
            service.issueClientCredentialsToken(clientId, "s", null, null, "other-aud", emptyList(), 300)
        )
    }

    @Test
    fun privateKeyJwtAuthenticatesAgainstStoredJwks() = runBlocking<Unit> {
        val (appId, _) = AuthDbFixture.seedUser()
        val clientId = "svc-${UUID.randomUUID()}"
        val key = ecKey("client-1")
        AuthDbFixture.seedServiceAccount(
            clientId, appId, authMethod = "PRIVATE_KEY_JWT",
            publicJwks = JWKSet(key.toPublicJWK()).toString(), scopes = "a b",
        )

        val result = service.issueClientCredentialsToken(
            clientId = null, clientSecret = null,
            clientAssertion = clientAssertion(clientId, key),
            clientAssertionType = CLIENT_ASSERTION_TYPE_JWT_BEARER,
            audience = "reaktor-mcp", requestedScopes = listOf("a"), ttlSeconds = 300,
        )
        assertNotNull(result, "a valid client assertion authenticates")
        assertEquals(listOf("a"), result.scopes)
    }

    @Test
    fun assertionProcessorsAreReusedAndRotatedAfterTheLookupConnectionIsClosed() = runBlocking<Unit> {
        val appId = AuthDbFixture.seedApp()
        val clientId = "svc-${UUID.randomUUID()}"
        val key = ecKey("same-key-id")
        val replacement = ecKey("same-key-id")
        val primaryDatabase = AuthDbFixture.adapter().stageDb
        AuthDbFixture.seedServiceAccount(clientId, appId, "PRIVATE_KEY_JWT", publicJwks = JWKSet(key.toPublicJWK()).toString())

        val connections = CopyOnWriteArrayList<Connection>()
        fun assertLookupClosed() {
            assertNull(TransactionManager.currentOrNull())
            assertTrue(connections.last().isClosed)
        }
        var builds = 0
        var verifications = 0
        var mints = 0
        val observed = ServiceAccountService(
            mintServiceToken = { subject, audience, scopes, app, ttl ->
                assertLookupClosed()
                mints++
                minter.mintServiceToken(subject, audience, scopes, app, ttl)
            },
            createAssertionProcessor = {
                builds++
                object : DefaultJWTProcessor<SecurityContext>() {
                    override fun process(jwtString: String, context: SecurityContext?): JWTClaimsSet {
                        assertLookupClosed()
                        verifications++
                        return super.process(jwtString, context)
                    }
                }
            },
        )
        AuthDbFixture.traceSql(onStatement = { connections.add(it) }) { database, statements ->
            suspend fun issue(assertion: String) = observed.issueClientCredentialsToken(
                null, null, assertion, CLIENT_ASSERTION_TYPE_JWT_BEARER, "telemetry", emptyList(), 300, database,
            )
            val assertion = clientAssertion(clientId, key)
            assertNotNull(issue(assertion))
            assertNotNull(issue(assertion))
            assertEquals(1, builds)

            transaction(primaryDatabase) {
                ServiceAccounts.update({ ServiceAccounts.clientId eq clientId }) {
                    it[publicJwks] = JWKSet(replacement.toPublicJWK()).toString()
                }
            }
            assertNull(issue(assertion))
            assertNotNull(issue(clientAssertion(clientId, replacement)))
            assertEquals(2, builds)
            assertEquals(4, verifications)
            assertEquals(3, mints)
            assertEquals(4, statements.size)
            assertTrue(statements.all { it.startsWith("SELECT", ignoreCase = true) && "service_account" in it.lowercase() })
        }
    }

    @Test
    fun privateKeyJwtWithAForgedKeyIsRejected() = runBlocking<Unit> {
        val (appId, _) = AuthDbFixture.seedUser()
        val clientId = "svc-${UUID.randomUUID()}"
        val storedKey = ecKey("kid-shared")
        AuthDbFixture.seedServiceAccount(
            clientId, appId, authMethod = "PRIVATE_KEY_JWT",
            publicJwks = JWKSet(storedKey.toPublicJWK()).toString(),
        )
        // Same kid, different private key → signature must not verify against the stored public key.
        val forgedKey = ecKey("kid-shared")
        assertNull(
            service.issueClientCredentialsToken(
                clientId = null, clientSecret = null,
                clientAssertion = clientAssertion(clientId, forgedKey),
                clientAssertionType = CLIENT_ASSERTION_TYPE_JWT_BEARER,
                audience = "reaktor-mcp", requestedScopes = emptyList(), ttlSeconds = 300,
            )
        )
    }
}
