package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.api.AuthService
import dev.shibasis.reaktor.auth.api.MintPatRequest
import dev.shibasis.reaktor.auth.api.TokenRequest
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.jwt.authActorChain
import dev.shibasis.reaktor.auth.jwt.authPrincipalKind
import dev.shibasis.reaktor.auth.jwt.toAuthContext
import dev.shibasis.reaktor.auth.kernel.ActorClaim
import dev.shibasis.reaktor.auth.kernel.AuthDefaults
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.MayActConstraint
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.ceiling
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeConfig
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeGraph
import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.service.Environment
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Adversarial integration tests proving Traps 3, 4, and 5 are closed across token exchange,
 * nested delegation chains, may_act enforcement, expiry caps, and production signing-key hygiene.
 */
class TokenExchangeSecurityTrapsTest {
    @BeforeTest
    fun setup() = AuthDbFixture.ensure()

    private fun seedActor(
        appId: String,
        scopes: String = "data:read data:write",
        allowedAudiences: String = """["reaktor-mcp"]""",
    ): Triple<String, String, String> {
        val clientId = "svc-${UUID.randomUUID()}"
        val secret = "secret-${UUID.randomUUID()}"
        val principalId = AuthDbFixture.seedServiceAccount(
            clientId = clientId,
            appId = appId,
            authMethod = "SECRET",
            secretHash = sha256(secret),
            scopes = scopes,
            allowedAudiences = allowedAudiences,
        )
        return Triple(clientId, secret, principalId)
    }

    @Test
    fun trap3NestedActChainCapsAtDepth4AndPreservesHonestSubjectKindAndMonotoneCeiling() = runBlocking {
        val runtime = AuthRuntimeGraph.create(AuthDbFixture.adapter())
        val server = AuthService() over LocalLink(runtime.service)
        val (appId, agentPrincipal) = AuthDbFixture.seedUser()
        val actors = (1..5).map {
            seedActor(appId, scopes = "data:read data:write", allowedAudiences = """["$appId","reaktor-mcp"]""")
        }

        var currentToken = runtime.jwt.minter.mintAccessToken(
            principalId = agentPrincipal,
            appId = appId,
            scopes = listOf("data:read"),
            principalKind = PrincipalKind.AGENT,
            ceiling = CredentialCeiling(scopes = setOf("*:read")),
        )

        for (hop in 0 until ActorClaim.MAX_DELEGATION_DEPTH) {
            val (clientId, secret, _) = actors[hop]
            val response = server.token(
                TokenRequest(
                    grantType = TOKEN_EXCHANGE_GRANT,
                    clientId = clientId,
                    clientSecret = secret,
                    subjectToken = currentToken,
                    audience = "reaktor-mcp",
                    scopes = listOf("data:read", "data:write"),
                    environment = Environment.STAGE,
                ),
            )
            assertEquals(StatusCode.OK, response.statusCode, "hop ${hop + 1} should succeed")
            assertEquals(listOf("data:read"), response.scopes, "ceiling *:read must never grant data:write")
            val claims = assertNotNull(
                runtime.jwt.verifier.verifyReaktorToken(response.accessToken, listOf("reaktor-mcp")).getOrNull(),
            )
            assertEquals(
                PrincipalKind.AGENT,
                claims.authPrincipalKind(),
                "subject kind must remain AGENT, never laundered to USER",
            )
            assertEquals(hop + 1, claims.authActorChain()?.depth())
            val context = claims.toAuthContext()
            assertEquals(hop + 1, context.delegation?.depth)
            assertEquals(CredentialCeiling(scopes = setOf("data:read")), context.ceiling)
            currentToken = response.accessToken
        }

        val (fifthClient, fifthSecret, _) = actors[4]
        val fifthHop = server.token(
            TokenRequest(
                grantType = TOKEN_EXCHANGE_GRANT,
                clientId = fifthClient,
                clientSecret = fifthSecret,
                subjectToken = currentToken,
                audience = "reaktor-mcp",
                scopes = listOf("data:read"),
                environment = Environment.STAGE,
            ),
        )
        assertEquals(StatusCode.FORBIDDEN, fifthHop.statusCode)
        assertTrue(AuthDbFixture.auditEvents().any { it.reason == "delegation_depth_exceeded" })
    }

    @Test
    fun trap4EnforcesMayActAudienceMatchingAndParentExpiryCap() = runBlocking {
        val runtime = AuthRuntimeGraph.create(AuthDbFixture.adapter())
        val server = AuthService() over LocalLink(runtime.service)
        val (appId, devicePrincipal) = AuthDbFixture.seedUser()
        val (allowedClient, allowedSecret, allowedPrincipal) = seedActor(appId)
        val (deniedClient, deniedSecret, _) = seedActor(appId)

        val restrictedSubject = runtime.jwt.minter.mintAccessToken(
            principalId = devicePrincipal,
            appId = appId,
            scopes = listOf("data:read"),
            principalKind = PrincipalKind.DEVICE,
            ttlSeconds = 90,
            mayAct = MayActConstraint(subjects = setOf(allowedPrincipal), clientIds = setOf(allowedClient)),
        )

        val wrongActor = server.token(
            TokenRequest(
                grantType = TOKEN_EXCHANGE_GRANT,
                clientId = deniedClient,
                clientSecret = deniedSecret,
                subjectToken = restrictedSubject,
                audience = "reaktor-mcp",
                scopes = listOf("data:read"),
                ttlSeconds = 3600,
                environment = Environment.STAGE,
            ),
        )
        assertEquals(StatusCode.FORBIDDEN, wrongActor.statusCode)
        assertTrue(AuthDbFixture.auditEvents().any { it.reason == "may_act_denied" })

        val rightActor = server.token(
            TokenRequest(
                grantType = TOKEN_EXCHANGE_GRANT,
                clientId = allowedClient,
                clientSecret = allowedSecret,
                subjectToken = restrictedSubject,
                audience = "reaktor-mcp",
                scopes = listOf("data:read"),
                ttlSeconds = 3600,
                environment = Environment.STAGE,
            ),
        )
        assertEquals(StatusCode.OK, rightActor.statusCode)
        assertTrue(
            rightActor.expiresInSeconds <= 90,
            "delegated token must never outlive parent expiry (got ${rightActor.expiresInSeconds}s)",
        )
        val delegatedClaims = assertNotNull(
            runtime.jwt.verifier.verifyReaktorToken(rightActor.accessToken, listOf("reaktor-mcp")).getOrNull(),
        )
        assertEquals(PrincipalKind.DEVICE, delegatedClaims.authPrincipalKind())

        val isolatedAudienceToken = runtime.jwt.minter.mintAccessToken(
            principalId = devicePrincipal,
            appId = appId,
            audience = "isolated-billing-only",
            scopes = listOf("data:read"),
        )
        val confusedAudience = server.token(
            TokenRequest(
                grantType = TOKEN_EXCHANGE_GRANT,
                clientId = allowedClient,
                clientSecret = allowedSecret,
                subjectToken = isolatedAudienceToken,
                audience = "reaktor-mcp",
                scopes = listOf("data:read"),
                environment = Environment.STAGE,
            ),
        )
        assertEquals(StatusCode.FORBIDDEN, confusedAudience.statusCode)
        assertTrue(AuthDbFixture.auditEvents().any { it.reason == "subject_audience_mismatch" })
    }

    @Test
    fun trap5RejectsEphemeralSigningKeysInProductionAndEliminatesPrivateProductDefaults() {
        assertFails("SigningKeys default constructor must refuse blank JWK") { SigningKeys("", "") }
        assertFails("productionMode=true must refuse ephemeral key even if allowEphemeralSigningKey=true") {
            AuthRuntimeGraph.create(
                adapter = AuthDbFixture.adapter(),
                config = AuthRuntimeConfig(
                    ecJwkJson = "",
                    allowEphemeralSigningKey = true,
                    productionMode = true,
                ),
            )
        }
        assertEquals("reaktor-mcp", AuthDefaults.DEFAULT_AUDIENCE)
        assertEquals(AuthDefaults.DEFAULT_AUDIENCE, TokenRequest().audience)
        assertEquals(listOf(AuthDefaults.DEFAULT_AUDIENCE), MintPatRequest(name = "ci").allowedAudiences)
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    private companion object {
        const val TOKEN_EXCHANGE_GRANT = "urn:ietf:params:oauth:grant-type:token-exchange"
    }
}
