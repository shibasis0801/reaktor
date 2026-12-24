package dev.shibasis.reaktor.cloud.database.infra

import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.Delegation
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.kernel.RoleRef
import dev.shibasis.reaktor.cloud.database.Bind
import dev.shibasis.reaktor.cloud.database.SqlReadStatement
import dev.shibasis.reaktor.cloud.database.TypedStatement
import dev.shibasis.reaktor.cloud.database.TypedWrite
import dev.shibasis.reaktor.cloud.database.heimdall.AuditEntry
import dev.shibasis.reaktor.cloud.database.heimdall.AuditRow
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWriteAuthority
import dev.shibasis.reaktor.cloud.database.heimdall.AuthWriteBatch
import dev.shibasis.reaktor.cloud.database.heimdall.CatalogWrites
import dev.shibasis.reaktor.cloud.database.heimdall.CredentialWrites
import dev.shibasis.reaktor.cloud.database.heimdall.GrantWrites
import dev.shibasis.reaktor.cloud.database.safety.AdmissionVerification
import dev.shibasis.reaktor.cloud.database.safety.ApplyGuardDecision
import dev.shibasis.reaktor.cloud.database.safety.BeforeImageDigest
import dev.shibasis.reaktor.cloud.database.safety.ConnectionBroker
import dev.shibasis.reaktor.cloud.database.safety.CopyOnWriteBranchScope
import dev.shibasis.reaktor.cloud.database.safety.DryRunEvidence
import dev.shibasis.reaktor.cloud.database.safety.EngineSafetyRegistry
import dev.shibasis.reaktor.cloud.database.safety.FailureEvidence
import dev.shibasis.reaktor.cloud.database.safety.ImpactEstimate
import dev.shibasis.reaktor.cloud.database.safety.LeaseOutcome
import dev.shibasis.reaktor.cloud.database.safety.LockSeverity
import dev.shibasis.reaktor.cloud.database.safety.PlanVerification
import dev.shibasis.reaktor.cloud.database.safety.RecoveryPoint
import dev.shibasis.reaktor.cloud.database.safety.SessionSettingGuard
import dev.shibasis.reaktor.cloud.database.safety.StatementClass
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.StoreRef
import dev.shibasis.reaktor.cloud.database.safety.Use
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionDecision
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionRequest
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissions
import dev.shibasis.reaktor.cloud.database.safety.WriteAuthority
import dev.shibasis.reaktor.cloud.database.safety.WriteEnvironment
import dev.shibasis.reaktor.cloud.database.safety.WriteFailure
import dev.shibasis.reaktor.cloud.database.safety.WriteIdentity
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcome
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcomes
import dev.shibasis.reaktor.cloud.database.safety.WritePhase
import dev.shibasis.reaktor.cloud.database.safety.WritePlan
import dev.shibasis.reaktor.cloud.database.safety.WritePolicy
import dev.shibasis.reaktor.cloud.database.safety.WriteTarget
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Multiplatform infrastructure verification matrix (`q-infra`): covers every [StoreEngine] safety contract,
 * pooled PostgreSQL session-setting guards, write admission/denial, CoW branch isolation, authority ceilings,
 * and typed parameter-bound auth writes without JVM-only fallbacks.
 */
class DatabaseInfraSafetyMatrixTest {
    private val now = 1_800_000_000_000L
    private val appId = "10000000-0000-4000-8000-000000000001"
    private val roleId = "10000000-0000-4000-8000-000000000002"
    private val principalId = "10000000-0000-4000-8000-000000000003"
    private val grantId = "10000000-0000-4000-8000-000000000004"
    private val tokenId = "10000000-0000-4000-8000-000000000005"
    private val auditId = "10000000-0000-4000-8000-000000000006"

    private fun ceilingClaim(vararg scopes: String) = buildJsonObject {
        put(
            CredentialCeiling.Claim,
            buildJsonObject {
                put("version", CredentialCeiling.Version)
                putJsonArray("scopes") { scopes.forEach { add(it) } }
            },
        )
    }

    private fun authContext(
        id: String = "operator-1",
        kind: PrincipalKind = PrincipalKind.USER,
        permissions: Set<String> = emptySet(),
        roles: Set<String> = emptySet(),
        ceilingScopes: List<String>? = null,
        delegated: Boolean = false,
    ): AuthContext {
        val principal = PrincipalRef(id, kind)
        val actor = PrincipalRef("service-proxy", PrincipalKind.SERVICE)
        return AuthContext(
            principal = principal,
            appId = appId,
            tenantId = "tenant-1",
            audience = "databases",
            permissions = permissions.map { PermissionRef(name = it) }.toSet(),
            roles = roles.map { RoleRef(name = it) }.toSet(),
            method = AuthMethod.ACCESS_TOKEN,
            actor = if (delegated) actor else null,
            delegation = if (delegated) Delegation(actor, principal, chain = listOf(actor)) else null,
            claims = ceilingScopes?.let { ceilingClaim(*it.toTypedArray()) } ?: buildJsonObject {},
        )
    }

    private fun writeRequest(
        engine: StoreEngine,
        statement: String,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
        environmentName: String = if (environment == WriteEnvironment.Production) "production" else "dev",
        kind: PrincipalKind = PrincipalKind.USER,
        presenceVerified: Boolean = environment == WriteEnvironment.Production,
        sharesProduction: Boolean = false,
        recovery: RecoveryPoint? = null,
        typed: TypedWrite? = null,
    ): WriteAdmissionRequest = WriteAdmissionRequest(
        engine = engine,
        target = WriteTarget(
            "${engine.name.lowercase()}/$environmentName",
            WriteTarget.connectionDigest(engine.name),
            sharesProduction,
        ),
        identity = WriteIdentity("op-1", kind, "${kind.name.lowercase()}:op-1"),
        policy = WritePolicy("kernel-floor", "DataWrite", presenceVerified, "sha256:plan"),
        environment = environment,
        environmentName = environmentName,
        statement = statement,
        receipt = "receipt-${engine.name.lowercase()}",
        recovery = recovery,
        typed = typed,
    )

    @Test
    fun allStoreEnginesPublishConsistentSafetyContractsRecoveryAndWriteDenialMatrix() {
        val sampleWrite = mapOf(
            StoreEngine.Postgres to "UPDATE records SET seen = true WHERE id = 1",
            StoreEngine.Memgraph to "MATCH (n:Item {id: 1}) SET n.seen = true",
            StoreEngine.D1 to "UPDATE records SET seen = 1 WHERE id = 1",
            StoreEngine.ClickHouse to "INSERT INTO events VALUES (1, 'ok')",
            StoreEngine.SQLite to "UPDATE records SET seen = 1 WHERE id = 1",
        )

        StoreEngine.entries.forEach { engine ->
            val contract = EngineSafetyRegistry.forEngine(engine)
            assertEquals(engine, contract.engine)
            val recovery = WriteAdmissions.recoveryFor(engine, now)
            assertEquals(contract.supportsTransactionalRollback, recovery.supportsTransactionalRollback)

            val decision = WriteAdmissions.admit(writeRequest(engine, sampleWrite.getValue(engine)), now)
            if (engine in WriteAdmissions.writableEngines) {
                val admission = assertIs<WriteAdmissionDecision.Admitted>(decision).admission
                assertEquals(recovery, admission.recovery)
                val rejected = WriteOutcomes.settle(
                    admission,
                    WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "ERR", "engine rejected"),
                )
                if (contract.supportsTransactionalRollback) {
                    assertIs<WriteOutcome.RolledBack>(rejected)
                } else {
                    val unknown = assertIs<WriteOutcome.OutcomeUnknown>(rejected)
                    assertFalse(WriteOutcomes.line(unknown).contains("rolled back", ignoreCase = true))
                }
            } else {
                val refused = assertIs<WriteAdmissionDecision.Refused>(decision)
                assertEquals("no_write_adapter", refused.code)
            }
        }

        // ClickHouse denies agent writes at both ConnectionBroker and WriteAdmissions, and rejects CoW branches
        val chAgentRefused = assertIs<WriteAdmissionDecision.Refused>(
            WriteAdmissions.admit(
                writeRequest(StoreEngine.ClickHouse, "INSERT INTO events VALUES (1)", kind = PrincipalKind.AGENT),
                now,
            ),
        )
        assertEquals("agent_view_only", chAgentRefused.code)
        assertFalse(EngineSafetyRegistry.forEngine(StoreEngine.ClickHouse).supportsCopyOnWriteBranch)

        // D1 rejects non-bookmark recovery points
        val badD1Recovery = RecoveryPoint("savepoint", "sp-1", supportsTransactionalRollback = false)
        val d1Refused = assertIs<WriteAdmissionDecision.Refused>(
            WriteAdmissions.admit(
                writeRequest(StoreEngine.D1, "INSERT INTO records VALUES (1)", recovery = badD1Recovery),
                now,
            ),
        )
        assertEquals("missing_d1_bookmark", d1Refused.code)
    }

    @Test
    fun pooledPostgresSessionSettingsAndReadEscapesAreDeniedAtEveryGuard() {
        val forbiddenPoolerStatements = listOf(
            "SET default_transaction_read_only = on",
            "SET search_path = tenant_a, public",
            "SET ROLE admin",
            "SET SESSION AUTHORIZATION superuser",
            "RESET ALL",
            "DISCARD ALL",
            "PREPARE q AS SELECT 1",
            "LISTEN events",
            "SELECT set_config('default_transaction_read_only', 'on', false)",
            "DO \$\$ BEGIN SET statement_timeout = 0; END \$\$",
        )
        forbiddenPoolerStatements.forEach { sql ->
            assertNotNull(SessionSettingGuard.violation(sql), "SessionSettingGuard must catch: $sql")
            val refused = assertIs<WriteAdmissionDecision.Refused>(
                WriteAdmissions.admit(writeRequest(StoreEngine.Postgres, sql), now),
            )
            assertEquals("session_setting", refused.code, sql)
            assertTrue("6543" in refused.detail && "SET LOCAL" in refused.detail, refused.detail)
        }

        val safeTransactionSettings = listOf(
            "SET LOCAL lock_timeout = '5s'",
            "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ",
            "SET CONSTRAINTS ALL DEFERRED",
            "SELECT set_config('app.tenant', 't1', true)",
        )
        safeTransactionSettings.forEach { sql ->
            assertNull(SessionSettingGuard.violation(sql), "Transaction-scoped setting must pass: $sql")
            assertIs<WriteAdmissionDecision.Admitted>(
                WriteAdmissions.admit(writeRequest(StoreEngine.Postgres, sql), now),
            )
        }

        // Read normalizer rejects writes, multi-statement smuggling, locking clauses, and quoted dangerous functions
        val forbiddenReads = listOf(
            "DELETE FROM records WHERE id = 1",
            "SELECT 1; DROP TABLE records",
            "SELECT * FROM records FOR SHARE",
            "SELECT * FROM records FOR KEY SHARE",
            "SELECT \"set_config\"('search_path', 'public', false)",
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT 'a\u0000b'",
        )
        forbiddenReads.forEach { sql ->
            assertFailsWith<IllegalArgumentException>("SqlReadStatement must refuse: $sql") {
                SqlReadStatement.normalize(sql, readOnlyTransaction = true)
            }
        }
        assertEquals(
            "SELECT id FROM records WHERE id = 1",
            SqlReadStatement.normalize("  SELECT id FROM records WHERE id = 1;  ", true),
        )
    }

    @Test
    fun connectionBrokerWriteAuthorityAndCowBranchIsolationEnforceLeastPrivilegeAndReceipts() {
        val broker = ConnectionBroker(clockMillis = { now })
        val prodPg = StoreRef("prod", "main-pg", StoreEngine.Postgres)
        val branchPg = prodPg.copy(branchId = "branch:agent-7")
        val branchScope = CopyOnWriteBranchScope.maskedAgentBranch("agent-7", createdAtEpochMillis = now)

        // Missing auth context & missing permission denied and audited
        val noAuth = assertIs<LeaseOutcome.Denied>(broker.lease(null, prodPg, Use.Read, 60_000L))
        assertEquals(401, noAuth.statusCode)
        assertEquals("missing_auth_context", noAuth.reason)

        // Agent granted CoW branch write lease; plan sealed to branch MUST NEVER replay onto live prodPg
        val branchAgent = authContext(
            id = "agent-7",
            kind = PrincipalKind.AGENT,
            permissions = setOf(branchPg.requiredCapability(Use.Apply)),
        )
        val branchLease = assertIs<LeaseOutcome.Granted>(broker.lease(branchAgent, branchPg, Use.Apply, 60_000L)).lease
        val stmt = "UPDATE items SET archived = true WHERE id = 9"
        val branchPlan = WritePlan.seal(
            planId = "plan-cow-1",
            engine = StoreEngine.Postgres,
            targetStore = branchPg,
            normalizedStatement = stmt,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "postgres.dml.update",
            impactEstimate = ImpactEstimate(1, LockSeverity.RowLevel, 10),
            beforeImage = BeforeImageDigest.capture(listOf("id=9,archived=false")),
            recoveryPoint = RecoveryPoint("savepoint_and_pitr", "lsn:0/55", supportsTransactionalRollback = true),
            dryRunEvidence = DryRunEvidence("sha256:explain", now, true, "1 row"),
            createdAtEpochMillis = now,
            branchScope = branchScope,
        )
        val approved = EngineSafetyRegistry.forEngine(StoreEngine.Postgres)
            .guardApply(branchLease, branchPlan, stmt, now + 500L)
        assertIs<ApplyGuardDecision.Approved>(approved)

        // Attempting to replay branch plan on live production store fails with branch_plan_replay_forbidden
        val replayVerdict = assertIs<PlanVerification.Rejected>(branchPlan.verifyForApply(stmt, prodPg, now + 500L))
        assertEquals("branch_plan_replay_forbidden", replayVerdict.code)

        // WriteAuthority enforces explicit production authorities, credential ceilings, and non-delegation
        val prodAuths = setOf(AuthWriteAuthority.ROLES, AuthWriteAuthority.GRANTS)
        assertNull(WriteAuthority.refusal(null, emptySet(), WriteEnvironment.NonProduction))
        assertNotNull(WriteAuthority.refusal(null, prodAuths, WriteEnvironment.Production))
        assertNotNull(WriteAuthority.refusal(authContext(), emptySet(), WriteEnvironment.Production))
        assertNotNull(
            WriteAuthority.refusal(
                authContext(permissions = setOf(AuthWriteAuthority.ROLES)),
                prodAuths,
                WriteEnvironment.Production,
            ),
        )
        assertNull(
            WriteAuthority.refusal(
                authContext(permissions = prodAuths),
                prodAuths,
                WriteEnvironment.Production,
            ),
        )
        assertNotNull(
            WriteAuthority.refusal(
                authContext(permissions = prodAuths, delegated = true),
                prodAuths,
                WriteEnvironment.Production,
            ),
        )
        assertNotNull(
            WriteAuthority.refusal(
                authContext(roles = setOf("superadmin"), ceilingScopes = listOf(AuthWriteAuthority.ROLES)),
                prodAuths,
                WriteEnvironment.Production,
            ),
        )
        assertNull(
            WriteAuthority.refusal(
                authContext(roles = setOf("superadmin"), ceilingScopes = prodAuths.toList()),
                prodAuths,
                WriteEnvironment.Production,
            ),
        )

        // Audit trail sequences monotonically across every grant and refusal
        val auditEntries = broker.ledger.entries()
        assertEquals((1L..auditEntries.size.toLong()).toList(), auditEntries.map { it.sequence })
    }

    @Test
    fun typedAuthWriteBatchesBindParametersAndAuthoritiesAndRefuseDriftOrRawLiterals() {
        val audit = AuditRow.of(
            AuditEntry(auditId, AuthAuditEventType.ROLE_GRANT, appId, "infra-test", reason = "Grant editor"),
        )
        val batch = AuthWriteBatch(
            summary = "Create editor role and assign principal",
            writes = listOf(
                CatalogWrites.createRole(roleId, appId, "editor", """{"title":"Editor"}"""),
                GrantWrites.assignRole(grantId, principalId, roleId),
                CredentialWrites.revokeToken(tokenId),
            ),
            audit = listOf(audit),
        )
        assertEquals(
            setOf(AuthWriteAuthority.ROLES, AuthWriteAuthority.GRANTS, AuthWriteAuthority.TOKENS),
            batch.authorities,
        )
        val typed = batch.typed
        assertTrue("parameters redacted" in typed.toString())
        assertFalse(tokenId in typed.toString())

        val req = writeRequest(
            engine = StoreEngine.Postgres,
            statement = typed.text,
            environment = WriteEnvironment.Production,
            presenceVerified = true,
            typed = typed,
        )
        val admission = assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(req, now)).admission
        assertEquals(typed.parameterDigest, admission.parameterDigest)
        assertIs<AdmissionVerification.Valid>(
            admission.verify(typed, StoreEngine.Postgres, admission.target.connectionDigest, now + 1),
        )

        // Changing a single bound parameter value causes parameter_drift even though SQL text is identical
        val alteredBatch = AuthWriteBatch(
            summary = "Create editor role and assign different principal",
            writes = listOf(
                CatalogWrites.createRole(roleId, appId, "editor", """{"title":"Editor"}"""),
                GrantWrites.assignRole(grantId, auditId, roleId),
                CredentialWrites.revokeToken(tokenId),
            ),
            audit = listOf(audit),
        )
        assertEquals(typed.text, alteredBatch.typed.text)
        assertNotEquals(typed.parameterDigest, alteredBatch.typed.parameterDigest)
        val drifted = assertIs<AdmissionVerification.Refused>(
            admission.verify(alteredBatch.typed, StoreEngine.Postgres, admission.target.connectionDigest, now + 1),
        )
        assertEquals("parameter_drift", drifted.code)

        // Shared production alias under NonProduction environment is refused
        val sharedRefused = assertIs<WriteAdmissionDecision.Refused>(
            WriteAdmissions.admit(
                writeRequest(
                    StoreEngine.Postgres,
                    typed.text,
                    environment = WriteEnvironment.NonProduction,
                    sharesProduction = true,
                    typed = typed,
                ),
                now,
            ),
        )
        assertEquals("shared_production", sharedRefused.code)

        // Raw SQL literals and unbound placeholders are rejected by TypedStatement
        assertFailsWith<IllegalArgumentException> {
            TypedStatement("UPDATE items SET name = 'inline' WHERE id = ?", listOf(Bind.uuid(tokenId)))
        }
        assertFailsWith<IllegalArgumentException> {
            TypedStatement("UPDATE items SET name = ? WHERE id = ?", listOf(Bind.text("only-one")))
        }
    }
}
