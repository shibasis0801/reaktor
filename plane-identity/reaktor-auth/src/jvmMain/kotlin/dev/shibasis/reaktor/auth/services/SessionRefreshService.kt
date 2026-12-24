package dev.shibasis.reaktor.auth.services

import dev.shibasis.reaktor.auth.AuthIdentities
import dev.shibasis.reaktor.auth.AuthPrincipals
import dev.shibasis.reaktor.auth.Memberships
import dev.shibasis.reaktor.auth.RefreshToken
import dev.shibasis.reaktor.auth.RefreshTokens
import dev.shibasis.reaktor.auth.Session
import dev.shibasis.reaktor.auth.Sessions
import dev.shibasis.reaktor.auth.kernel.IdentityStatus
import dev.shibasis.reaktor.auth.kernel.MembershipStatus
import dev.shibasis.reaktor.auth.kernel.PrincipalStatus
import dev.shibasis.reaktor.core.framework.EMPTY_JSON
import dev.shibasis.reaktor.db.service.jdbcTransaction
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull

data class NewSession(val sessionId: String, val rawRefreshToken: String) {
    override fun toString(): String = "NewSession(rawRefreshToken=[redacted])"
}

data class RotatedSession(val session: Session, val rawRefreshToken: String) {
    override fun toString(): String = "RotatedSession(rawRefreshToken=[redacted])"
}

enum class RefreshDecision(val signal: String) {
    Rotated("rotated"), Missing("missing"), Unknown("unknown"), Revoked("revoked"),
    Expired("expired"), Reused("reused"), SessionMissing("session_missing"), AccessEnded("access_ended"),
}

sealed interface RefreshRotation {
    data class Success(val value: RotatedSession) : RefreshRotation
    data class Refused(val decision: RefreshDecision) : RefreshRotation
}

private class SessionLockQuery(source: Query) : Query(source.set, source.where) {
    init {
        source.copyTo(this)
        forUpdate = ForUpdateOption.ForUpdate
    }
}

private fun Query.lockSessionRows(): Query {
    val dialect = currentDialect
    if (!dialect.supportsSelectForUpdate && (dialect is PostgreSQLDialect || dialect is H2Dialect)) {
        return SessionLockQuery(this)
    }
    return forUpdate()
}

/**
 * Real session lifecycle + one-time-use refresh-token rotation with family reuse-detection (RFC 9700),
 * replacing the throwaway `UUID.randomUUID()` refresh. Refresh tokens are high-entropy, hashed at rest
 * (SHA-256), single-use; every refresh rotates to a new token in the same family. Replaying an
 * already-rotated token is treated as theft → the whole family is revoked, forcing re-auth, except
 * inside the brief [reuseGrace] window that makes concurrent refresh (two tabs, one page's assets)
 * safe.
 *
 * Anchored on principal sessions: user, service, agent, and actor sessions all use the same lifecycle.
 */
class SessionRefreshService(
    /**
     * How long after a refresh token is first used a second presentation of it is still
     * treated as the same refresh rather than as theft.
     *
     * Concurrent refresh is ordinary on the web: two tabs share one stored token, and a
     * page whose assets all notice the expiry at once fires several refreshes within
     * milliseconds. Revoking the family for that logged people out mid-session — the
     * session died in minutes rather than lasting its 30 days. Replay outside this
     * window is still theft and still revokes the family (RFC 9700 §4.14.2).
     */
    private val reuseGrace: Duration = 60.seconds,
) {
    private val refreshTtl = 30.days

    private fun hash(raw: String): String =
        Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        )

    private fun randomRefreshToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return "rkr_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Create a session at login and issue the first (rotating) refresh token. Returns the session id + raw token. */
    suspend fun createSession(
        principalId: String,
        appId: String,
        tenantId: String? = null,
        contextId: String? = null,
        database: Database? = null,
    ): NewSession = jdbcTransaction(database) {
        val now = Clock.System.now()
        val sessionId = UUID.randomUUID()
        val expiresAt = now + refreshTtl
        Sessions.insert {
            it[Sessions.id] = Sessions.entityId(sessionId)
            it.fields(
                Session(
                    id = sessionId.toString(),
                    principalId = principalId,
                    appId = appId,
                    tenantId = tenantId,
                    contextId = contextId,
                    expiresAt = expiresAt,
                    data = EMPTY_JSON,
                )
            )
        }
        val raw = randomRefreshToken()
        RefreshTokens.insert {
            it.fields(
                RefreshToken(
                    id = UUID.randomUUID().toString(), sessionId = sessionId.toString(),
                    tokenHash = hash(raw), familyId = UUID.randomUUID().toString(),
                    principalId = principalId, expiresAt = expiresAt, data = EMPTY_JSON
                )
            )
        }
        NewSession(sessionId.toString(), raw)
    }

    /**
     * Rotate a refresh token. Returns the (session, new raw token) on success; null when invalid/expired.
     * If the presented token was already used (reuse/replay), the entire family is revoked and null is returned.
     */
    suspend fun rotate(rawRefresh: String, database: Database? = null): RotatedSession? =
        (rotateWithDecision(rawRefresh, database) as? RefreshRotation.Success)?.value

    suspend fun rotateWithDecision(rawRefresh: String, database: Database? = null): RefreshRotation = jdbcTransaction(database) {
        if (rawRefresh.isBlank()) return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Missing)
        val tokenHash = hash(rawRefresh)
        val matchingSessionId = RefreshTokens.select(RefreshTokens.sessionId).where { RefreshTokens.tokenHash eq tokenHash }
        val session = Sessions.selectAll()
            .where { Sessions.id inSubQuery matchingSessionId }
            .lockSessionRows()
            .firstOrNull()?.let(Sessions::toDto)
        if (session == null) {
            val decision = if (matchingSessionId.limit(1).any()) RefreshDecision.SessionMissing else RefreshDecision.Unknown
            return@jdbcTransaction RefreshRotation.Refused(decision)
        }
        val token = RefreshTokens.selectAll()
            .where { (RefreshTokens.tokenHash eq tokenHash) and (RefreshTokens.sessionId eq UUID.fromString(session.id)) }
            .firstOrNull()?.let(RefreshTokens::toDto)
            ?: return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Unknown)

        val now = Clock.System.now()
        if (token.revokedAt != null) return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Revoked)
        if (now > token.expiresAt) return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Expired)

        val firstUse = token.usedAt
        if (firstUse != null && now > firstUse + reuseGrace) {
            // Replay long after rotation → theft. Revoke the whole family, forcing re-authentication.
            RefreshTokens.update({ RefreshTokens.familyId eq UUID.fromString(token.familyId) }) {
                it[RefreshTokens.revokedAt] = now
            }
            return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Reused)
        }

        if (now > session.expiresAt) return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.Expired)
        if (!session.stillAllowed()) return@jdbcTransaction RefreshRotation.Refused(RefreshDecision.AccessEnded)

        // Anchor the window at the FIRST use, so a burst of concurrent refreshes cannot
        // slide it forward indefinitely.
        if (firstUse == null) {
            RefreshTokens.update({ RefreshTokens.id eq UUID.fromString(token.id) }) {
                it[RefreshTokens.usedAt] = now
                it[RefreshTokens.rotatedAt] = now
            }
        }

        val raw = randomRefreshToken()
        RefreshTokens.insert {
            it.fields(
                RefreshToken(
                    id = UUID.randomUUID().toString(), sessionId = session.id, tokenHash = hash(raw),
                    familyId = token.familyId, principalId = token.principalId, previousTokenId = token.id,
                    expiresAt = session.expiresAt, data = EMPTY_JSON
                )
            )
        }
        RefreshRotation.Success(RotatedSession(session, raw))
    }

    suspend fun activeSession(sessionId: String, database: Database? = null): Session? = jdbcTransaction(database) {
        val id = runCatching { UUID.fromString(sessionId) }.getOrNull() ?: return@jdbcTransaction null
        val session = Sessions.selectAll().where { Sessions.id eq id }
            .map { Sessions.toDto(it) }.firstOrNull() ?: return@jdbcTransaction null
        val now = Clock.System.now()
        if (now >= session.expiresAt || !session.stillAllowed()) return@jdbcTransaction null
        val refreshActive = RefreshTokens.select(RefreshTokens.id).where {
            (RefreshTokens.sessionId eq id) and RefreshTokens.revokedAt.isNull() and (RefreshTokens.expiresAt greater now)
        }.limit(1).any()
        session.takeIf { refreshActive }
    }

    private fun Session.stillAllowed(): Boolean {
        return (AuthPrincipals innerJoin Memberships leftJoin AuthIdentities).select(Memberships.id)
            .where {
                (AuthPrincipals.id eq UUID.fromString(principalId)) and
                    (AuthPrincipals.status eq PrincipalStatus.ACTIVE) and
                    (Memberships.appId eq UUID.fromString(appId)) and
                    (Memberships.status eq MembershipStatus.ACTIVE) and
                    (AuthPrincipals.identityId.isNull() or (AuthIdentities.status eq IdentityStatus.ACTIVE))
            }
            .limit(1).any()
    }

    /** Revoke every session of a principal (logout-all / "sign out everywhere"). Returns the session count revoked. */
    suspend fun revokeAllForPrincipal(principalId: String, database: Database? = null): Int = jdbcTransaction(database) {
        val now = Clock.System.now()
        val sessionIds = Sessions.selectAll()
            .where { (Sessions.principalId eq UUID.fromString(principalId)) and (Sessions.expiresAt greater now) }
            .orderBy(Sessions.id, SortOrder.ASC)
            .lockSessionRows()
            .map { it[Sessions.id].value }
        if (sessionIds.isEmpty()) return@jdbcTransaction 0
        RefreshTokens.update({ RefreshTokens.sessionId inList sessionIds }) {
            it[RefreshTokens.revokedAt] = now
        }
        Sessions.update({ Sessions.id inList sessionIds }) {
            it[Sessions.expiresAt] = now
        }
        sessionIds.size
    }

    /** Revoke a session and its whole refresh-token family (logout). */
    suspend fun revokeByRefreshToken(rawRefresh: String, database: Database? = null): Boolean = jdbcTransaction(database) {
        val token = RefreshTokens.selectAll()
            .where { RefreshTokens.tokenHash eq hash(rawRefresh) }
            .map { RefreshTokens.toDto(it) }
            .firstOrNull() ?: return@jdbcTransaction false
        val now = Clock.System.now()
        Sessions.update({ Sessions.id eq UUID.fromString(token.sessionId) }) {
            it[Sessions.expiresAt] = now
        }
        RefreshTokens.update({ RefreshTokens.familyId eq UUID.fromString(token.familyId) }) {
            it[RefreshTokens.revokedAt] = now
        }
        true
    }
}
