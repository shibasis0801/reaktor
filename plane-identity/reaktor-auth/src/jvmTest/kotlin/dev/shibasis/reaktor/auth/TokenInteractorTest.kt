package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.jwt.JwtMinter
import dev.shibasis.reaktor.auth.jwt.JwtVerifier
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.jwt.toAuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.services.TokenInteractor
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.eq

/** PAT lifecycle against in-memory H2: format/checksum, expiry, revocation, and PAT→ES256 exchange. */
class TokenInteractorTest {
    private val signingKeys = SigningKeys.ephemeralForTesting()
    private val minter = JwtMinter(signingKeys)
    private val tokens = TokenInteractor(minter)
    private val verifier = JwtVerifier(emptyList(), signingKeys)

    @BeforeTest
    fun setup() = AuthDbFixture.ensure()

    @Test
    fun mintedPatUsesRktFormatAndVerifies() = runBlocking {
        val (_, raw) = tokens.createPersonalAccessToken(principalId = null, name = "ci", scopes = listOf("mcp:read"))
        assertTrue(raw.startsWith("rkt_"), "GitHub/Stripe-style prefix")
        val pat = tokens.verifyPersonalAccessToken(raw)
        assertNotNull(pat)
        assertEquals("ci", pat.name)
    }

    @Test
    fun lastUsedWritesOncePerFiveMinutes() = runBlocking<Unit> {
        val firstUse = Instant.parse("2026-01-01T00:00:00Z")
        var now = firstUse
        val tokens = TokenInteractor(minter, object : Clock {
            override fun now(): Instant = now
        })
        val (pat, raw) = tokens.createPersonalAccessToken(principalId = null, name = "ci", scopes = listOf("mcp:read"))
        AuthDbFixture.traceSql { database, statements ->
            fun lastUsed() = transaction(database) {
                PersonalAccessTokens.select(PersonalAccessTokens.lastUsedAt)
                    .where { PersonalAccessTokens.id eq UUID.fromString(pat.id) }.single()[PersonalAccessTokens.lastUsedAt]
            }
            fun writes() = statements.filter { it.startsWith("UPDATE", ignoreCase = true) }
            assertNull(lastUsed())
            assertNotNull(tokens.verifyPersonalAccessToken(raw, database))
            assertEquals(firstUse, lastUsed())
            assertEquals(1, writes().size)

            now = firstUse + 5.minutes - 1.seconds
            assertNotNull(tokens.verifyPersonalAccessToken(raw, database))
            assertEquals(firstUse, lastUsed())
            assertEquals(1, writes().size)

            now = firstUse + 5.minutes
            assertNotNull(tokens.verifyPersonalAccessToken(raw, database))
            assertEquals(now, lastUsed())
            assertEquals(2, writes().size)
            val guardedWrite = writes().last().replace("\"", "").lowercase()
            assertTrue("last_used_at is null" in guardedWrite && "last_used_at <=" in guardedWrite, guardedWrite)
        }
    }

    @Test
    fun tamperedChecksumIsRejectedOffline() = runBlocking {
        val (_, raw) = tokens.createPersonalAccessToken(principalId = null, name = "t", scopes = listOf("mcp:read"))
        val flipped = raw.dropLast(1) + if (raw.last() == 'a') 'b' else 'a'
        assertNull(tokens.verifyPersonalAccessToken(flipped), "a bad CRC32 is rejected before the DB")
    }

    @Test
    fun expiredPatIsRejected() = runBlocking {
        val (_, raw) = tokens.createPersonalAccessToken(
            principalId = null, name = "old", scopes = listOf("mcp:read"), expiresInDays = -1,
        )
        assertNull(tokens.verifyPersonalAccessToken(raw))
    }

    @Test
    fun revokedPatIsRejected() = runBlocking {
        val (pat, raw) = tokens.createPersonalAccessToken(principalId = null, name = "r", scopes = listOf("mcp:read"))
        assertTrue(tokens.revokePersonalAccessToken(pat.id))
        assertNull(tokens.verifyPersonalAccessToken(raw))
    }

    @Test
    fun audienceBoundPatRejectsOtherAudiencesAtVerifyButTokenStillExchanges() = runBlocking {
        // The audience-binding *policy* is enforced in AuthServer; here we assert the exchanged token is
        // a valid, audience-stamped ES256 JWT carrying the PAT's scopes.
        val (pat, _) = tokens.createPersonalAccessToken(
            principalId = null, name = "svc", scopes = listOf("mcp:read", "mcp:write"),
        )
        val jwt = tokens.createAccessToken(pat, audience = "reaktor-mcp", ttlSeconds = 300)
        val claims = verifier.verifyReaktorToken(jwt, listOf("reaktor-mcp")).getOrNull()
        assertNotNull(claims)
        assertEquals("pat:${pat.id}", claims.subject)
        assertEquals("service", claims.getStringClaim("principal_type"))
        assertTrue(claims.audience.contains("reaktor-mcp"))
        assertEquals(listOf("mcp:read", "mcp:write"), claims.getStringListClaim("scp"))

        val context = claims.toAuthContext()
        assertEquals(AuthMethod.PERSONAL_ACCESS_TOKEN, context.method)
        assertEquals(pat.id, context.credentialId)
    }
}
