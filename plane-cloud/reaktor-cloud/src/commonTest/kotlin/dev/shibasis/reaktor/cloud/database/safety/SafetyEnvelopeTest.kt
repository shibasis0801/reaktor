package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.kernel.RoleRef
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SafetyEnvelopeTest {
    private val prodPg = StoreRef("prod", "pg-main", StoreEngine.Postgres)
    private val prodCh = StoreRef("prod", "ch-events", StoreEngine.ClickHouse)
    private val prodD1 = StoreRef("prod", "d1-edge", StoreEngine.D1)
    private val localSqlite = StoreRef("dev", "sqlite-local", StoreEngine.SQLite)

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
        id: String = "op-1",
        kind: PrincipalKind = PrincipalKind.USER,
        permissions: Set<String> = emptySet(),
        roles: Set<String> = emptySet(),
        ceilingScopes: List<String>? = null,
    ) = AuthContext(
        principal = PrincipalRef(id, kind),
        appId = "app-1",
        tenantId = "tenant-1",
        audience = "databases",
        permissions = permissions.map { PermissionRef(name = it) }.toSet(),
        roles = roles.map { RoleRef(name = it) }.toSet(),
        method = AuthMethod.ACCESS_TOKEN,
        claims = ceilingScopes?.let { ceilingClaim(*it.toTypedArray()) } ?: buildJsonObject {},
    )

    @Test
    fun connectionBrokerEnforcesPathCapabilitiesCeilingAndAuditLedger() {
        val now = 10_000L
        val broker = ConnectionBroker(clockMillis = { now })

        val reader = authContext(permissions = setOf("data:read@env:prod/store:pg-main"))
        val readGranted = assertIs<LeaseOutcome.Granted>(broker.lease(reader, prodPg, Use.Read, 60_000L))
        assertEquals("data:read@env:prod/store:pg-main", readGranted.lease.requiredCapability)
        assertTrue(readGranted.lease.readOnlyEnforced)
        assertEquals("on", readGranted.lease.sessionSettings["default_transaction_read_only"])

        val applyDenied = assertIs<LeaseOutcome.Denied>(broker.lease(reader, prodPg, Use.Apply, 60_000L))
        assertEquals(403, applyDenied.statusCode)
        assertEquals("missing_permission", applyDenied.reason)

        val superadminCapped = authContext(
            roles = setOf("superadmin"),
            ceilingScopes = listOf("data:read@env:prod/store:pg-main"),
        )
        assertIs<LeaseOutcome.Granted>(broker.lease(superadminCapped, prodPg, Use.Read, 60_000L))
        val ceilingDenied = assertIs<LeaseOutcome.Denied>(broker.lease(superadminCapped, prodPg, Use.Apply, 60_000L))
        assertEquals("credential_ceiling", ceilingDenied.reason)

        val badTtl = assertIs<LeaseOutcome.Denied>(broker.lease(reader, prodPg, Use.Read, 60L * 60L * 1000L))
        assertEquals(400, badTtl.statusCode)
        assertEquals("ttl_out_of_bounds", badTtl.reason)

        assertEquals(5, broker.ledger.entries().size)
        assertEquals(2, broker.ledger.entries().count { it.allowed })
        assertEquals(3, broker.ledger.entries().count { !it.allowed })
    }

    @Test
    fun writePlanEnforcesBranchTtlPlanExpiryAndBeforeImageCaps() {
        val now = 1_000_000L
        val branchScope = CopyOnWriteBranchScope.maskedAgentBranch("agent-42", createdAtEpochMillis = now)
        assertEquals(DataMaskingMode.Masked, branchScope.masking)
        assertEquals("branch:agent-42", branchScope.branchId)
        assertFailsWith<IllegalArgumentException> {
            CopyOnWriteBranchScope.maskedAgentBranch(
                "agent-42",
                createdAtEpochMillis = now,
                ttlMillis = CopyOnWriteBranchScope.MAX_TTL_MILLIS + 1L,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WritePlan.seal(
                planId = "p-bad-ttl",
                engine = StoreEngine.Postgres,
                targetStore = prodPg,
                normalizedStatement = "UPDATE items SET count = 2 WHERE id = 1",
                statementClass = StatementClass.BoundedBatchDml,
                engineClassification = "postgres.dml.update",
                impactEstimate = ImpactEstimate(1, LockSeverity.RowLevel, 10),
                beforeImage = BeforeImageDigest.capture(listOf("id=1,count=1")),
                recoveryPoint = RecoveryPoint("savepoint_and_pitr", "lsn:0/100", supportsTransactionalRollback = true),
                dryRunEvidence = DryRunEvidence("sha256:explain", now, true, "1 row"),
                createdAtEpochMillis = now,
                expiryMillis = WritePlan.MAX_EXPIRY_MILLIS + 1L,
            )
        }

        val cappedBeforeImage = BeforeImageDigest.capture(List(200) { "row-$it" }, maxRows = 50, maxBytes = 1_024)
        assertTrue(cappedBeforeImage.truncated)
        assertEquals(50, cappedBeforeImage.capturedRows)
        assertEquals(64, cappedBeforeImage.sha256Hex.length)
    }

    @Test
    fun writePlanRejectsBranchReplayOnLiveExpiryDigestTamperingAndStatementDrift() {
        val now = 1_000_000L
        val branchStore = prodPg.copy(branchId = "branch:agent-42")
        val branchScope = CopyOnWriteBranchScope.maskedAgentBranch("agent-42", createdAtEpochMillis = now)
        val statement = "UPDATE items SET status = 'archived' WHERE id = 42"
        val branchPlan = WritePlan.seal(
            planId = "plan-branch-1",
            engine = StoreEngine.Postgres,
            targetStore = branchStore,
            normalizedStatement = statement,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "postgres.dml.update",
            impactEstimate = ImpactEstimate(1, LockSeverity.RowLevel, 15),
            beforeImage = BeforeImageDigest.capture(listOf("id=42,status=open")),
            recoveryPoint = RecoveryPoint("savepoint_and_pitr", "branch-snap-1", supportsTransactionalRollback = true),
            dryRunEvidence = DryRunEvidence("sha256:explain-1", now, true, "1 row"),
            createdAtEpochMillis = now,
            branchScope = branchScope,
        )

        assertIs<PlanVerification.Valid>(branchPlan.verifyForApply(statement, branchStore, now + 60_000L))

        val replayedOnProd = assertIs<PlanVerification.Rejected>(
            branchPlan.verifyForApply(statement, prodPg, now + 60_000L),
        )
        assertEquals("branch_plan_replay_forbidden", replayedOnProd.code)

        val expired = assertIs<PlanVerification.Rejected>(
            branchPlan.verifyForApply(statement, branchStore, now + WritePlan.MAX_EXPIRY_MILLIS + 1L),
        )
        assertEquals("plan_expired", expired.code)

        val tamperedDigest = assertIs<PlanVerification.Rejected>(
            branchPlan.copy(impactEstimate = ImpactEstimate(99_999, LockSeverity.RowLevel, 15))
                .verifyForApply(statement, branchStore, now + 1_000L),
        )
        assertEquals("digest_drift", tamperedDigest.code)

        val driftedStatement = assertIs<PlanVerification.Rejected>(
            branchPlan.verifyForApply("DELETE FROM items", branchStore, now + 1_000L),
        )
        assertEquals("statement_drift", driftedStatement.code)
    }

    @Test
    fun postgresAndMemgraphClassifiersEnforceLockAndAdminGates() {
        val concurrentIndex = PostgresSafetyContract.classify("CREATE INDEX CONCURRENTLY idx_a ON t(a)")
        assertEquals(LockSeverity.TableShare, concurrentIndex.defaultLockSeverity)
        val blockingIndex = PostgresSafetyContract.classify("CREATE INDEX idx_a ON t(a)")
        assertEquals(LockSeverity.TableExclusive, blockingIndex.defaultLockSeverity)
        assertEquals(Use.Admin, PostgresSafetyContract.classify("DELETE FROM users").requiredUse)

        val cypherWrite = MemgraphSafetyContract.classify("MATCH (u:User {id: 1}) SET u.active = false")
        assertEquals(StatementClass.GraphWrite, cypherWrite.statementClass)
        val unboundedDetach = MemgraphSafetyContract.classify("MATCH (n) DETACH DELETE n")
        assertEquals(StatementClass.UnboundedDml, unboundedDetach.statementClass)
        assertEquals(Use.Admin, MemgraphSafetyContract.classify("DROP GRAPH").requiredUse)
        assertEquals(EngineSafetyRegistry.forEngine(StoreEngine.Memgraph), MemgraphSafetyContract)
    }

    @Test
    fun d1SafetyContractRequiresTimeTravelBookmarkAndGuardsAdminStatements() {
        val now = 2_000_000L
        val broker = ConnectionBroker(clockMillis = { now })
        val pragmaClass = D1SafetyContract.classify("PRAGMA foreign_keys = OFF").statementClass
        assertEquals(StatementClass.Administrative, pragmaClass)
        val d1Admin = authContext(permissions = setOf("data:apply@env:prod/store:d1-edge"))
        val d1Lease = assertIs<LeaseOutcome.Granted>(broker.lease(d1Admin, prodD1, Use.Apply, 60_000L)).lease
        val d1Stmt = "UPDATE notes SET archived = 1 WHERE id = 'n1'"
        val d1BadPlan = WritePlan.seal(
            planId = "d1-1",
            engine = StoreEngine.D1,
            targetStore = prodD1,
            normalizedStatement = d1Stmt,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "d1.dml.update",
            impactEstimate = ImpactEstimate(1, LockSeverity.DatabaseExclusive, 20),
            beforeImage = BeforeImageDigest.capture(listOf("n1")),
            recoveryPoint = RecoveryPoint("savepoint", "sp-1", supportsTransactionalRollback = false),
            dryRunEvidence = DryRunEvidence("sha256:d1", now, false, "explain"),
            createdAtEpochMillis = now,
        )
        val blocked = assertIs<ApplyGuardDecision.Blocked>(
            D1SafetyContract.guardApply(d1Lease, d1BadPlan, d1Stmt, now + 100L),
        )
        assertEquals("missing_d1_bookmark", blocked.code)
        val d1GoodPlan = WritePlan.seal(
            planId = "d1-2",
            engine = StoreEngine.D1,
            targetStore = prodD1,
            normalizedStatement = d1Stmt,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "d1.dml.update",
            impactEstimate = ImpactEstimate(1, LockSeverity.DatabaseExclusive, 20),
            beforeImage = BeforeImageDigest.capture(listOf("n1")),
            recoveryPoint = RecoveryPoint("time_travel_bookmark", "bm-99", supportsTransactionalRollback = false),
            dryRunEvidence = DryRunEvidence("sha256:d1", now, false, "explain"),
            createdAtEpochMillis = now,
        )
        assertIs<ApplyGuardDecision.Approved>(D1SafetyContract.guardApply(d1Lease, d1GoodPlan, d1Stmt, now + 100L))
    }

    @Test
    fun clickHouseRestrictsAgentsToReadOnlyAndNeverClaimsRolledBack() {
        val now = 2_000_000L
        val broker = ConnectionBroker(clockMillis = { now })
        val chAgent = authContext(
            id = "agent-analytics",
            kind = PrincipalKind.AGENT,
            permissions = setOf("data:admin@env:prod/store:ch-events"),
        )
        val chAgentRead = assertIs<LeaseOutcome.Granted>(broker.lease(chAgent, prodCh, Use.Read, 60_000L))
        assertEquals("1", chAgentRead.lease.sessionSettings["readonly"])
        val chAgentWriteDenied = assertIs<LeaseOutcome.Denied>(broker.lease(chAgent, prodCh, Use.Apply, 60_000L))
        assertEquals("clickhouse_agent_readonly_only", chAgentWriteDenied.reason)
        val mutation = ClickHouseSafetyContract.classify("ALTER TABLE events DELETE WHERE ts < 100")
        assertEquals(StatementClass.ClickHouseMutation, mutation.statementClass)

        val chHuman = authContext(
            id = "sre-1",
            kind = PrincipalKind.USER,
            permissions = setOf("data:apply@env:prod/store:ch-events"),
        )
        val chLease = assertIs<LeaseOutcome.Granted>(broker.lease(chHuman, prodCh, Use.Apply, 60_000L)).lease
        val chStmt = "INSERT INTO events VALUES (1, 'ok')"
        val chPlan = WritePlan.seal(
            planId = "ch-1",
            engine = StoreEngine.ClickHouse,
            targetStore = prodCh,
            normalizedStatement = chStmt,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "clickhouse.append_insert",
            impactEstimate = ImpactEstimate(1, LockSeverity.NonTransactional, 5),
            beforeImage = BeforeImageDigest.capture(emptyList()),
            recoveryPoint = RecoveryPoint(
                "immutable_part_backup",
                "backup-2026",
                supportsTransactionalRollback = false,
            ),
            dryRunEvidence = DryRunEvidence("sha256:ch", now, false, "insert"),
            createdAtEpochMillis = now,
        )
        assertIs<ApplyGuardDecision.Approved>(ClickHouseSafetyContract.guardApply(chLease, chPlan, chStmt, now + 100L))
        val chFailureText = EngineFailureReports.report(
            chPlan,
            WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "http_500", "part merge aborted"),
        ).line
        assertFalse(
            chFailureText.contains("rolled back", ignoreCase = true),
            "ClickHouse must never claim 'Rolled back': $chFailureText",
        )
    }

    @Test
    fun sqliteEnforcesQueryOnlyReadLeaseAndApprovesWalSavepointApply() {
        val now = 2_000_000L
        val broker = ConnectionBroker(clockMillis = { now })
        val sqliteUser = authContext(permissions = setOf("data:admin@env:dev/store:sqlite-local"))
        val sqliteReadLease = assertIs<LeaseOutcome.Granted>(
            broker.lease(sqliteUser, localSqlite, Use.Read, 60_000L),
        ).lease
        val sqliteApplyLease = assertIs<LeaseOutcome.Granted>(
            broker.lease(sqliteUser, localSqlite, Use.Apply, 60_000L),
        ).lease
        val sqliteStmt = "UPDATE cache SET hits = 2 WHERE key = 'k1'"
        val sqlitePlan = WritePlan.seal(
            planId = "sq-1",
            engine = StoreEngine.SQLite,
            targetStore = localSqlite,
            normalizedStatement = sqliteStmt,
            statementClass = StatementClass.BoundedBatchDml,
            engineClassification = "sqlite.dml.update",
            impactEstimate = ImpactEstimate(1, LockSeverity.DatabaseExclusive, 4),
            beforeImage = BeforeImageDigest.capture(listOf("k1=1")),
            recoveryPoint = RecoveryPoint("wal_savepoint", "sp-wal-1", supportsTransactionalRollback = true),
            dryRunEvidence = DryRunEvidence("sha256:sq", now, true, "1 row"),
            createdAtEpochMillis = now,
        )
        val blocked = SqliteSafetyContract.guardApply(sqliteReadLease, sqlitePlan, sqliteStmt, now + 100L)
        assertIs<ApplyGuardDecision.Blocked>(blocked)
        val approved = SqliteSafetyContract.guardApply(sqliteApplyLease, sqlitePlan, sqliteStmt, now + 100L)
        assertIs<ApplyGuardDecision.Approved>(approved)
    }
}
