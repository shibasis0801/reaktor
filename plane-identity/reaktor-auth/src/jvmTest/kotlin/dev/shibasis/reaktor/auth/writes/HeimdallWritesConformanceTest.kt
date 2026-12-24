package dev.shibasis.reaktor.auth.writes

import dev.shibasis.reaktor.auth.Apps
import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.AuthAuditEventType.ROLE_CHANGE
import dev.shibasis.reaktor.auth.AuthAuditEventType.ROLE_REVOKE
import dev.shibasis.reaktor.auth.AuthAuditEventType.TOKEN_MINT
import dev.shibasis.reaktor.auth.AuthAuditEventType.TOKEN_REVOKE
import dev.shibasis.reaktor.auth.AuthAuditEvents
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.AuthGrantType
import dev.shibasis.reaktor.auth.AuthIdentities
import dev.shibasis.reaktor.auth.AuthPrincipals
import dev.shibasis.reaktor.auth.Contexts
import dev.shibasis.reaktor.auth.Permissions
import dev.shibasis.reaktor.auth.PersonalAccessTokens
import dev.shibasis.reaktor.auth.PrincipalRoles
import dev.shibasis.reaktor.auth.RefreshTokens
import dev.shibasis.reaktor.auth.RolePermissions
import dev.shibasis.reaktor.auth.Roles
import dev.shibasis.reaktor.auth.ServiceAccounts
import dev.shibasis.reaktor.auth.Sessions
import dev.shibasis.reaktor.auth.Tenants
import dev.shibasis.reaktor.cloud.database.executeOn
import dev.shibasis.reaktor.cloud.database.heimdall.AuditEntry
import dev.shibasis.reaktor.cloud.database.heimdall.AuditRow
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWrite
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWriteBatch
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWriteKind
import dev.shibasis.reaktor.cloud.database.heimdall.CatalogWrites
import dev.shibasis.reaktor.cloud.database.heimdall.CredentialWrites
import dev.shibasis.reaktor.cloud.database.heimdall.GrantWrites
import dev.shibasis.reaktor.cloud.database.heimdall.TokenRecord
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Runs every typed heimdall write Reaktor tooling produces against heimdall as this module defines it, so a renamed
 * column, a new constraint or a value the schema cannot hold fails here before any write reaches a live database.
 */
class HeimdallWritesConformanceTest {
    private val app = id()
    private val principal = id()
    private val tenant = id()
    private val session = id()
    private val laterSession = id()
    private val service = id()
    private val role = id()
    private val permission = id()
    private val link = id()
    private val grant = id()
    private val token = id()
    private val covered = mutableSetOf<AuthWriteKind>()

    private fun id() = UUID.randomUUID().toString()

    private fun audit(type: AuthAuditEventType) =
        AuditRow.of(
            AuditEntry(
                id(), type, app, "Reaktor auth plan", reason = "conformance", subject = principal, tenant = tenant,
                session = session, credential = AuthCredentialType.REFRESH_TOKEN, grant = AuthGrantType.LOGOUT,
                scopes = listOf("notes:write"), request = "plan-1",
            ),
        )

    private fun Connection.apply(writes: List<AuthWrite>, type: AuthAuditEventType = ROLE_CHANGE): Long {
        covered += writes.map { it.kind }
        val change = AuthWriteBatch("conformance", writes, listOf(audit(type)))
        val effect = change.typed.executeOn(this, maxRows = 10, timeoutSeconds = 5)
        commit()
        return effect.affected
    }

    private fun Connection.apply(write: AuthWrite, type: AuthAuditEventType = ROLE_CHANGE): Long =
        apply(listOf(write), type)

    private fun Connection.count(table: String, where: String, vararg ids: String): Int =
        prepareStatement("SELECT COUNT(*) FROM heimdall.$table WHERE $where").use { statement ->
            ids.forEachIndexed { index, value -> statement.setObject(index + 1, UUID.fromString(value)) }
            statement.executeQuery().use { rows -> rows.next().let { rows.getInt(1) } }
        }

    private fun Connection.seed(table: String, columns: String, values: String, vararg arguments: Any) {
        prepareStatement("INSERT INTO heimdall.$table ($columns, data) VALUES ($values, JSON '{}')").use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    private fun heimdall(): Connection {
        transaction(Database.connect(URL, driver = "org.h2.Driver")) {
            exec("CREATE SCHEMA IF NOT EXISTS heimdall")
            exec("SET SCHEMA heimdall")
            SchemaUtils.create(
                Apps, AuthIdentities, AuthPrincipals, Contexts, Tenants, Roles, Permissions, RolePermissions,
                PrincipalRoles, Sessions, RefreshTokens, ServiceAccounts, PersonalAccessTokens, AuthAuditEvents,
            )
        }
        return DriverManager.getConnection(URL).apply { seed() }
    }

    private fun Connection.seed() {
        fun uuid(value: String) = UUID.fromString(value)
        seed("app", "id, name", "?, ?", uuid(app), "app-$app")
        seed("principal", "id, kind", "?, 'USER'", uuid(principal))
        seed("tenant", "id, app_id, name", "?, ?, 'ops'", uuid(tenant), uuid(app))
        val owner = uuid(principal)
        for (live in listOf(session, laterSession).map(::uuid)) {
            seed("session", "id, principal_id, app_id, expires_at", "?, ?, ?, $TOMORROW", live, owner, uuid(app))
            val refresh = "id, session_id, token_hash, family_id, principal_id, expires_at"
            val family = uuid(id())
            seed("refresh_token", refresh, "?, ?, ?, ?, ?, $TOMORROW", uuid(id()), live, "hash-$live", family, owner)
        }
        val account = "id, app_id, principal_id, client_id, name, auth_method, secret_hash"
        val secret = "?, ?, ?, ?, 'ci', 'CLIENT_SECRET', 'old'"
        seed("service_account", account, secret, uuid(service), uuid(app), owner, "client-$service")
        autoCommit = false
    }

    @Test
    fun everyCatalogWriteLandsOnHeimdallAsThisModuleDefinesIt() {
        heimdall().use { db ->
            val created =
                listOf(
                    CatalogWrites.createPermission(permission, app, "notes:write"),
                    CatalogWrites.createRole(role, app, "editor", """{"title":"Editor"}"""),
                    CatalogWrites.linkPermission(link, role, permission),
                    GrantWrites.assignRole(grant, principal, role, tenant = tenant),
                )
            assertEquals(5, db.apply(created))
            assertEquals(1, db.count("principal_role", "id = ? AND tenant_id = ?", grant, tenant))
            assertEquals(2, db.apply(CatalogWrites.updateRole(role, """{"title":"Editors"}""")))
            assertEquals(3, db.apply(CredentialWrites.endSession(session), TOKEN_REVOKE))
            assertEquals(1, db.count("refresh_token", "session_id = ? AND revoked_at IS NOT NULL", session))
            assertEquals(3, db.apply(CredentialWrites.endSessions(listOf(principal)), TOKEN_REVOKE))
            assertEquals(0, db.count("session", "principal_id = ? AND expires_at > CURRENT_TIMESTAMP", principal))
            val expiry = "2027-01-01T00:00:00Z"
            val minted = TokenRecord(token, principal, app, "ci", "sha256", listOf("a"), listOf("b"), expiry, "{}")
            val revoke = CredentialWrites.revokeToken(token)
            val tokens = listOf(CredentialWrites.mintToken(minted), revoke, revoke)
            assertEquals(3, db.apply(tokens, TOKEN_MINT))
            assertEquals(2, db.apply(CredentialWrites.rotateSecret(service, "new", "CLIENT_SECRET"), TOKEN_MINT))
            assertEquals(1, db.apply(CredentialWrites.rotateSecret(service, "x", "PRIVATE_KEY_JWT"), TOKEN_MINT))
            val removed =
                listOf(
                    GrantWrites.revokeGrant(grant),
                    CatalogWrites.unlinkPermission(link),
                    GrantWrites.revokeRoleFromEveryone(role),
                    CatalogWrites.unlinkRole(role),
                    CatalogWrites.unlinkPermissionFromEveryRole(permission),
                    CatalogWrites.deleteRole(role),
                    CatalogWrites.deletePermission(permission),
                )
            assertEquals(5, db.apply(removed, ROLE_REVOKE))
            assertEquals(0, db.count("role", "app_id = ?", app))
            assertEquals(8, db.count("auth_audit_event", "app_id = ?", app))
        }
        assertEquals(AuthWriteKind.entries.toSet(), covered)
    }

    private companion object {
        const val URL = "jdbc:h2:mem:heimdall_writes;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        const val TOMORROW = "CURRENT_TIMESTAMP + INTERVAL '1' DAY"
    }
}
