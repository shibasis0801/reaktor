package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.kernel.MembershipStatus
import dev.shibasis.reaktor.auth.kernel.PrincipalStatus
import dev.shibasis.reaktor.auth.services.SessionRefreshService
import dev.shibasis.reaktor.auth.services.RefreshDecision
import dev.shibasis.reaktor.auth.services.RefreshRotation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.v1.core.eq

/**
 * Integration tests for the flow-A session lifecycle against in-memory H2 (no production DB touched).
 * The crown jewel is RFC 9700 refresh-token reuse-detection: replaying a rotated token must revoke the
 * whole family — outside the short grace window that keeps concurrent refresh from reading as theft.
 */
class SessionRefreshServiceTest {
    private val sessions = SessionRefreshService()

    @BeforeTest
    fun setup() = AuthDbFixture.ensure()

    @Test
    fun loginIssuesRotatingRefreshAndRotatesForward() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = sessions.createSession(principalId, appId)
        assertTrue(created.rawRefreshToken.startsWith("rkr_"), "refresh tokens are prefixed")

        val rotated = sessions.rotate(created.rawRefreshToken)
        assertNotNull(rotated, "a fresh token rotates")
        assertNotEquals(created.rawRefreshToken, rotated.rawRefreshToken, "rotation issues a NEW token")
        assertEquals(created.sessionId, rotated.session.id, "rotation stays within the session")

        // The successor rotates again (the chain continues).
        assertNotNull(sessions.rotate(rotated.rawRefreshToken))
    }

    @Test
    fun replayingARotatedTokenRevokesTheWholeFamily() = runBlocking<Unit> {
        // No grace: every replay is theft, which is the property the window relaxes.
        val strict = SessionRefreshService(reuseGrace = Duration.ZERO)
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = strict.createSession(principalId, appId)

        val successor = strict.rotate(created.rawRefreshToken)
        assertNotNull(successor)

        // Replay the already-used ORIGINAL token → theft signal → family revoked.
        assertEquals(RefreshRotation.Refused(RefreshDecision.Reused), strict.rotateWithDecision(created.rawRefreshToken))
        // The legitimately-issued successor is now dead too (the whole family was revoked).
        assertEquals(RefreshRotation.Refused(RefreshDecision.Revoked), strict.rotateWithDecision(successor.rawRefreshToken))
    }

    @Test
    fun concurrentRefreshInsideTheGraceWindowKeepsTheSessionAlive() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = sessions.createSession(principalId, appId)

        // Two tabs (or one page's assets) present the same stored token at once.
        val firstRequest = async(start = CoroutineStart.UNDISPATCHED) { sessions.rotate(created.rawRefreshToken) }
        val secondRequest = async(start = CoroutineStart.UNDISPATCHED) { sessions.rotate(created.rawRefreshToken) }
        val first = assertNotNull(firstRequest.await(), "the first refresh rotates")
        val second = assertNotNull(secondRequest.await(), "a refresh racing it is not theft")
        assertNotEquals(first.rawRefreshToken, second.rawRefreshToken, "each gets its own successor")
        assertEquals(first.session.id, second.session.id, "both stay in the same session")

        // Crucially, the family survives: whichever token the browser kept still works.
        assertNotNull(sessions.rotate(second.rawRefreshToken), "the session is still alive")
    }

    @Test
    fun logoutRevokesTheRefreshToken() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = sessions.createSession(principalId, appId)
        assertTrue(sessions.revokeByRefreshToken(created.rawRefreshToken))
        assertNull(sessions.rotate(created.rawRefreshToken))
    }

    @Test
    fun logoutAllRevokesEverySessionOfThePrincipal() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val s1 = sessions.createSession(principalId, appId)
        val s2 = sessions.createSession(principalId, appId)

        AuthDbFixture.traceSql { database, statements ->
            assertEquals(2, sessions.revokeAllForPrincipal(principalId, database), "both sessions revoked")
            val sql = statements.map { it.replace("\"", "").lowercase() }
            assertContains(sql[0], "from session where")
            assertContains(sql[0], "order by session.id asc for update")
            assertTrue(sql[1].startsWith("update refresh_token"), sql[1])
        }
        assertNull(sessions.rotate(s1.rawRefreshToken))
        assertNull(sessions.rotate(s2.rawRefreshToken))
    }

    @Test
    fun unknownRefreshTokenIsRejected() = runBlocking<Unit> {
        AuthDbFixture.seedUser() // ensure schema/seed path is exercised
        assertEquals(RefreshRotation.Refused(RefreshDecision.Unknown),
            sessions.rotateWithDecision("rkr_this-token-was-never-issued"))
        assertEquals(RefreshRotation.Refused(RefreshDecision.Missing), sessions.rotateWithDecision(""))
    }

    @Test
    fun activeSessionChecksOneLiveRefreshInSql() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = sessions.createSession(principalId, appId)
        val original = AuthDbFixture.refreshTokensForSession(created.sessionId).single()
        val originalId = UUID.fromString(original.id)
        val now = Clock.System.now()
        transaction {
            RefreshTokens.update({ RefreshTokens.id eq originalId }) { it[revokedAt] = now }
            RefreshTokens.insert {
                val id = UUID.randomUUID()
                it[RefreshTokens.id] = RefreshTokens.entityId(id)
                it.fields(original.copy(id = id.toString(), tokenHash = id.toString(), expiresAt = now - 1.seconds))
            }
        }
        AuthDbFixture.traceSql { database, statements ->
            assertNull(sessions.activeSession(created.sessionId, database))
            val sql = statements.map { it.replace("\"", "").lowercase() }
            val refresh = sql.single { " from refresh_token " in it }
            assertContains(refresh, "refresh_token.session_id")
            assertContains(refresh, "refresh_token.revoked_at is null")
            assertContains(refresh, "refresh_token.expires_at >")
            assertTrue("limit 1" in refresh || "fetch first 1" in refresh, refresh)
            val membership = sql.single { "inner join membership" in it }
            assertContains(membership, "principal.status")
            assertContains(membership, "membership.app_id")
            assertContains(membership, "membership.status")
            assertEquals(3, sql.count { it.startsWith("select") })

            transaction(database) {
                RefreshTokens.update({ RefreshTokens.id eq originalId }) { it[revokedAt] = null }
            }
            assertNotNull(sessions.activeSession(created.sessionId, database))
        }
    }

    @Test
    fun rotationLocksTheParentBeforeFetchingTokenState() = runBlocking<Unit> {
        val (appId, principalId) = AuthDbFixture.seedUser()
        val created = sessions.createSession(principalId, appId)
        AuthDbFixture.traceSql { database, statements ->
            assertIs<RefreshRotation.Success>(sessions.rotateWithDecision(created.rawRefreshToken, database))
            val sql = statements.map { it.replace("\"", "").lowercase() }
            assertContains(sql[0], "from session where")
            assertContains(sql[0], "in (select refresh_token.session_id")
            assertTrue(sql[0].endsWith("for update"), sql[0])
            assertContains(sql[1], "from refresh_token where")
            assertContains(sql[2], "inner join membership")
            assertTrue(sql[3].startsWith("update refresh_token"), sql[3])
            assertEquals(3, sql.count { it.startsWith("select") })
        }
    }

    @Test
    fun refreshRefusesASuspendedAccount() = runBlocking<Unit> {
        val appId = AuthDbFixture.seedApp()
        val principalId = AuthDbFixture.seedUser(appId = appId, membershipStatus = MembershipStatus.SUSPENDED)
        val created = sessions.createSession(principalId, appId)
        assertNull(sessions.rotate(created.rawRefreshToken))
        val token = AuthDbFixture.refreshTokensForSession(created.sessionId).single()
        assertNull(token.usedAt, "refused rotation must not stamp usedAt")
        assertNull(token.rotatedAt, "refused rotation must not stamp rotatedAt")
    }

    @Test
    fun refreshRefusesADisabledPrincipal() = runBlocking<Unit> {
        val appId = AuthDbFixture.seedApp()
        val principalId = AuthDbFixture.seedUser(appId = appId, principalStatus = PrincipalStatus.SOFT_DELETED)
        val created = sessions.createSession(principalId, appId)
        assertNull(sessions.rotate(created.rawRefreshToken))
    }
}
