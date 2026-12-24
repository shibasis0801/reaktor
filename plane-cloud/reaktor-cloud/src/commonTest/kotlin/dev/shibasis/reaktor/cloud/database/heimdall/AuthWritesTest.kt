package dev.shibasis.reaktor.cloud.database.heimdall

import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.TypedWrite
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionDecision
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionRequest
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissions
import dev.shibasis.reaktor.cloud.database.safety.WriteEnvironment
import dev.shibasis.reaktor.cloud.database.safety.WriteIdentity
import dev.shibasis.reaktor.cloud.database.safety.WritePolicy
import dev.shibasis.reaktor.cloud.database.safety.WriteTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AuthWritesTest {
    private val app = "11111111-1111-4111-8111-111111111111"
    private val role = "22222222-2222-4222-8222-222222222222"
    private val permission = "33333333-3333-4333-8333-333333333333"
    private val principal = "44444444-4444-4444-8444-444444444444"
    private val session = "55555555-5555-4555-8555-555555555555"
    private val token = "66666666-6666-4666-8666-666666666666"
    private val tenant = "77777777-7777-4777-8777-777777777777"
    private val minted =
        TokenRecord(token, principal, app, "ci", "hash", listOf("b", "a"), listOf("reaktor"), null, "{}")
    private val table = Regex("""heimdall\.([a-z_]+)""")

    private val everyProducer: List<AuthWrite> =
        listOf(
            CatalogWrites.createRole(role, app, "editor", """{"title":"Editor"}"""),
            CatalogWrites.updateRole(role, """{"title":"Editors"}"""),
            CatalogWrites.deleteRole(role),
            CatalogWrites.createPermission(permission, app, "notes:write"),
            CatalogWrites.deletePermission(permission),
            CatalogWrites.linkPermission(token, role, permission),
            CatalogWrites.unlinkPermission(token),
            CatalogWrites.unlinkRole(role),
            CatalogWrites.unlinkPermissionFromEveryRole(permission),
            GrantWrites.assignRole(token, principal, role, tenant = tenant),
            GrantWrites.revokeGrant(token),
            GrantWrites.revokeRoleFromEveryone(role),
            CredentialWrites.mintToken(minted),
            CredentialWrites.revokeToken(token),
            CredentialWrites.rotateSecret(token, "hash", "CLIENT_SECRET"),
        ) + CredentialWrites.endSession(session) + CredentialWrites.endSessions(listOf(principal, principal))

    private fun audit(type: AuthAuditEventType = AuthAuditEventType.ROLE_CHANGE) =
        AuditRow.of(AuditEntry(session, type, app, "Reaktor auth plan", reason = "Created editor"))

    @Test
    fun everyProducerWritesOnlyItsOwnTableAndEveryKindHasAProducer() {
        assertEquals(AuthWriteKind.entries.toSet(), everyProducer.map { it.kind }.toSet())
        everyProducer.forEach { write ->
            val tables = table.findAll(write.statement.sql).map { it.groupValues[1] }.toList()
            assertEquals(listOf(write.kind.table), tables, write.statement.sql)
        }
    }

    @Test
    fun hostileValuesStayParametersAndIdsMustBeCanonical() {
        val hostile = "x'); DROP TABLE heimdall.role; --"
        val created = CatalogWrites.createRole(role, app, hostile, "{}")
        assertFalse("DROP" in created.statement.sql)
        assertEquals(hostile, created.statement.parameters[2].value)
        assertFailsWith<IllegalArgumentException> { CredentialWrites.revokeToken("1' OR '1'='1") }
        assertFailsWith<IllegalArgumentException> { CatalogWrites.updateRole(role, "not json") }
        val sessions = CredentialWrites.endSessions(listOf(principal, principal, session))
        assertTrue(sessions.all { it.statement.parameters.size == 2 })
    }

    @Test
    fun aChangeNeedsAWriteAndAnAuditRowAndNamesEachAuthorityOnce() {
        val delete = listOf(CatalogWrites.deleteRole(role))
        assertFailsWith<IllegalArgumentException> { AuthWriteBatch("Audit only", emptyList(), listOf(audit())) }
        assertFailsWith<IllegalArgumentException> { AuthWriteBatch("Silent", delete, emptyList()) }
        val create = AuthWriteBatch("Create editor", listOf(everyProducer[0], everyProducer[5]), listOf(audit()))
        val revoked = listOf(audit(AuthAuditEventType.TOKEN_REVOKE))
        val end = AuthWriteBatch("End session", CredentialWrites.endSession(session), revoked)
        assertEquals(setOf(AuthWriteAuthority.ROLES), create.authorities)
        val both = setOf(AuthWriteAuthority.ROLES, AuthWriteAuthority.SESSIONS)
        assertEquals(both, AuthWriteBatch.authorities(listOf(create, end)))
        val together = AuthWriteBatch.typed(listOf(create, end))
        assertEquals(create.typed.statements + end.typed.statements, together.statements)
    }

    @Test
    fun auditRowsTrimToTheirColumnsAndRecordScopesAsSortedJson() {
        val entry = AuditEntry(session, AuthAuditEventType.ROLE_GRANT, app, "Hangar", reason = "r".repeat(600))
        val row = AuditRow.of(entry.copy(request = "q".repeat(200), scopes = listOf("b", "a", "b")))
        val values = row.statement.parameters.map { it.value }
        assertTrue("r".repeat(500) in values && "q".repeat(120) in values)
        assertTrue("""["a","b"]""" in values)
    }

    @Test
    fun everyProducerIsAdmittedAsOneBoundedTypedWrite() {
        val typed = TypedWrite(everyProducer.map { it.statement } + audit().statement)
        val request =
            WriteAdmissionRequest(
                engine = StoreEngine.Postgres,
                target = WriteTarget("heimdall/dev", WriteTarget.connectionDigest("dev")),
                identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
                policy = WritePolicy("kernel-floor", "NonProductionWrite", false, "sha256:plan"),
                environment = WriteEnvironment.NonProduction,
                environmentName = "dev",
                statement = typed.text,
                receipt = "auth-apply-1",
                typed = typed,
            )
        val admitted = assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(request, 1_800_000_000_000L))
        assertEquals(typed.parameterDigest, admitted.admission.parameterDigest)
    }
}
