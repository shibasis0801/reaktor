package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngineMatrixTest {
    private val now = 3_000_000L
    private val broker = ConnectionBroker(clockMillis = { now })

    private data class Fixture(
        val store: StoreRef,
        val statement: String,
        val statementClass: StatementClass,
        val label: String,
        val lock: LockSeverity,
        val recovery: RecoveryPoint,
        val rollsBack: Boolean,
    ) {
        val engine: StoreEngine get() = requireNotNull(store.engine)
    }

    private val postgres = Fixture(
        StoreRef("prod", "pg-main", StoreEngine.Postgres),
        "UPDATE accounts SET plan = 'pro' WHERE id = 7",
        StatementClass.BoundedBatchDml,
        "postgres.dml.update",
        LockSeverity.RowLevel,
        RecoveryPoint("savepoint_and_pitr", "lsn:0/10", supportsTransactionalRollback = true),
        rollsBack = true,
    )
    private val memgraph = Fixture(
        StoreRef("prod", "mg-graph", StoreEngine.Memgraph),
        "MATCH (u:User {id: 7}) SET u.plan = 'pro'",
        StatementClass.GraphWrite,
        "memgraph.cypher_write",
        LockSeverity.RowLevel,
        RecoveryPoint("snapshot", "snap-7", supportsTransactionalRollback = true),
        rollsBack = true,
    )
    private val d1 = Fixture(
        StoreRef("prod", "d1-edge", StoreEngine.D1),
        "UPDATE notes SET archived = 1 WHERE id = 'n7'",
        StatementClass.BoundedBatchDml,
        "d1.dml.update",
        LockSeverity.DatabaseExclusive,
        RecoveryPoint("time_travel_bookmark", "bm-7", supportsTransactionalRollback = false),
        rollsBack = false,
    )
    private val clickHouse = Fixture(
        StoreRef("prod", "ch-events", StoreEngine.ClickHouse),
        "INSERT INTO events VALUES (7, 'ok')",
        StatementClass.BoundedBatchDml,
        "clickhouse.append_insert",
        LockSeverity.NonTransactional,
        RecoveryPoint("backup", "backup-7", supportsTransactionalRollback = false),
        rollsBack = false,
    )
    private val sqlite = Fixture(
        StoreRef("dev", "sqlite-local", StoreEngine.SQLite),
        "UPDATE cache SET hits = 2 WHERE key = 'k7'",
        StatementClass.BoundedBatchDml,
        "sqlite.dml.update",
        LockSeverity.DatabaseExclusive,
        RecoveryPoint("wal_savepoint", "sp-7", supportsTransactionalRollback = true),
        rollsBack = true,
    )
    private val matrix = listOf(postgres, memgraph, d1, clickHouse, sqlite)

    private fun lease(fixture: Fixture, use: Use = Use.Apply): ConnectionLease {
        val who = AuthContext(
            principal = PrincipalRef("sre-1", PrincipalKind.USER),
            appId = "app-1",
            tenantId = "tenant-1",
            audience = "databases",
            permissions = setOf(PermissionRef(name = fixture.store.requiredCapability(use))),
            roles = emptySet(),
            method = AuthMethod.ACCESS_TOKEN,
            claims = buildJsonObject {},
        )
        return assertIs<LeaseOutcome.Granted>(broker.lease(who, fixture.store, use, 60_000L)).lease
    }

    private fun ready(fixture: Fixture, statement: String = fixture.statement): EngineDryRun.Ready =
        assertIs<EngineDryRun.Ready>(EngineDryRuns.rehearse(fixture.engine, statement), "${fixture.engine}")

    private fun sealed(
        fixture: Fixture,
        statement: String = fixture.statement,
        statementClass: StatementClass = fixture.statementClass,
        label: String = fixture.label,
        lock: LockSeverity = fixture.lock,
        recovery: RecoveryPoint = fixture.recovery,
        verifiedAt: Long = now,
        rollbackVerified: Boolean = fixture.rollsBack,
    ): WritePlan = WritePlan.seal(
        planId = "plan-${fixture.engine.name.lowercase()}",
        engine = fixture.engine,
        targetStore = fixture.store,
        normalizedStatement = statement,
        statementClass = statementClass,
        engineClassification = label,
        impactEstimate = ImpactEstimate(1, lock, 10),
        beforeImage = BeforeImageDigest.capture(listOf("row-7")),
        recoveryPoint = recovery,
        dryRunEvidence = DryRunEvidence("sha256:explain", verifiedAt, rollbackVerified, "1 row"),
        createdAtEpochMillis = now,
    )

    private fun blocked(fixture: Fixture, plan: WritePlan, statement: String = plan.normalizedStatement): String {
        val contract = EngineSafetyRegistry.forEngine(fixture.engine)
        val decision = contract.guardApply(lease(fixture), plan, statement, now + 100L)
        return assertIs<ApplyGuardDecision.Blocked>(decision, "${fixture.engine}").code
    }

    @Test
    fun eachEngineDryRunSealsATruthfulPlanThatItsGuardApproves() {
        matrix.forEach { fixture ->
            val rehearsal = ready(fixture)
            assertEquals(fixture.statementClass, rehearsal.classified.statementClass)
            assertEquals(fixture.label, rehearsal.classified.engineClassification)
            assertEquals(fixture.rollsBack, rehearsal.rollsBack, "${fixture.engine}")
            assertTrue(fixture.recovery.kind in rehearsal.recoveryKinds)
            val plan = rehearsal.seal(
                planId = "plan-${fixture.engine.name.lowercase()}",
                targetStore = fixture.store,
                impact = ImpactEstimate(1, rehearsal.classified.defaultLockSeverity, 10),
                beforeImage = BeforeImageDigest.capture(listOf("row-7")),
                recovery = fixture.recovery,
                explainDigest = "sha256:explain",
                summary = "1 row",
                rollbackVerified = rehearsal.rollsBack,
                nowMillis = now,
            )
            val decision = EngineSafetyRegistry.forEngine(fixture.engine)
                .guardApply(lease(fixture), plan, fixture.statement, now + 100L)
            assertIs<ApplyGuardDecision.Approved>(decision, "${fixture.engine}: $decision")
        }
    }

    @Test
    fun aDryRunRefusesToSealARecoveryClaimTheEngineCannotKeep() {
        matrix.forEach { fixture ->
            val rehearsal = ready(fixture)
            fun attempt(recovery: RecoveryPoint, verified: Boolean, lock: LockSeverity = fixture.lock) =
                assertFailsWith<IllegalArgumentException>("${fixture.engine}") {
                    rehearsal.seal(
                        "plan-x", fixture.store, ImpactEstimate(1, lock, 1), BeforeImageDigest.capture(emptyList()),
                        recovery, "sha256:x", "x", verified, now,
                    )
                }
            val flipped = !fixture.recovery.supportsTransactionalRollback
            attempt(fixture.recovery.copy(supportsTransactionalRollback = flipped), verified = false)
            attempt(fixture.recovery.copy(kind = "nonexistent_kind"), verified = false)
            attempt(fixture.recovery, verified = fixture.rollsBack, lock = LockSeverity.None)
            if (!fixture.rollsBack) attempt(fixture.recovery, verified = true)
        }
    }

    @Test
    fun eachEngineBlocksDriftBetweenItsPlanAndTheAppliedStatement() {
        matrix.forEach { fixture ->
            val plan = sealed(fixture)
            assertEquals("statement_drift", blocked(fixture, plan, "${fixture.statement} AND 1 = 1"))
            assertEquals("engine_classification_drift", blocked(fixture, sealed(fixture, label = "drifted.label")))
            assertEquals("lock_understated", blocked(fixture, sealed(fixture, lock = LockSeverity.None)))
            assertEquals("dry_run_after_seal", blocked(fixture, sealed(fixture, verifiedAt = now + 1L)))
            val stale = now - WritePlan.MAX_EXPIRY_MILLIS - 1L
            assertEquals("dry_run_stale", blocked(fixture, sealed(fixture, verifiedAt = stale)))
            val elsewhere = fixture.store.copy(storeId = "other-store")
            val moved = plan.verifyForApply(fixture.statement, elsewhere, now + 100L)
            assertEquals("store_drift", assertIs<PlanVerification.Rejected>(moved).code)
        }
        val misclassified = sealed(postgres, statementClass = StatementClass.SchemaDdl)
        assertEquals("classification_drift", blocked(postgres, misclassified))
    }

    @Test
    fun eachEngineRequiresTheRecoveryPointItActuallyOffers() {
        val flipped = mapOf(
            StoreEngine.Postgres to "missing_tx_recovery",
            StoreEngine.Memgraph to "missing_tx_recovery",
            StoreEngine.D1 to "recovery_overclaims_rollback",
            StoreEngine.ClickHouse to "clickhouse_no_tx_rollback",
            StoreEngine.SQLite to "missing_tx_recovery",
        )
        matrix.forEach { fixture ->
            val claim = !fixture.recovery.supportsTransactionalRollback
            val wrongClaim = sealed(
                fixture,
                recovery = fixture.recovery.copy(supportsTransactionalRollback = claim),
                rollbackVerified = false,
            )
            assertEquals(flipped.getValue(fixture.engine), blocked(fixture, wrongClaim))

            val foreignKind = if (fixture.engine == StoreEngine.D1) "snapshot" else "time_travel_bookmark"
            val wrongKind = sealed(fixture, recovery = fixture.recovery.copy(kind = foreignKind))
            val expectedKind = if (fixture.engine == StoreEngine.D1) "missing_d1_bookmark" else "recovery_kind_mismatch"
            assertEquals(expectedKind, blocked(fixture, wrongKind))

            if (!fixture.rollsBack) {
                val overclaim = sealed(fixture, rollbackVerified = true)
                assertEquals("dry_run_overclaims_rollback", blocked(fixture, overclaim))
            }
        }
    }

    @Test
    fun postgresPlansAConcurrentIndexBuildAsNonTransactional() {
        val statement = "CREATE INDEX CONCURRENTLY idx_accounts_plan ON accounts(plan)"
        val rehearsal = ready(postgres, statement)
        assertFalse(rehearsal.rollsBack)
        assertEquals(LockSeverity.TableShare, rehearsal.classified.defaultLockSeverity)

        val overclaim = sealed(
            postgres,
            statement = statement,
            statementClass = StatementClass.SchemaDdl,
            label = "postgres.ddl",
            lock = LockSeverity.TableShare,
        )
        assertEquals("recovery_overclaims_rollback", blocked(postgres, overclaim))

        val pitr = RecoveryPoint("pitr", "wal-g:2026-12-13", supportsTransactionalRollback = false)
        val plan = rehearsal.seal(
            "plan-idx", postgres.store, ImpactEstimate(0, LockSeverity.TableShare, 60_000),
            BeforeImageDigest.capture(emptyList()), pitr, "sha256:idx", "index build", false, now,
        )
        val decision = PostgresSafetyContract.guardApply(lease(postgres), plan, statement, now + 100L)
        assertIs<ApplyGuardDecision.Approved>(decision)

        val rejected = WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "23505", "duplicate key")
        val report = EngineFailureReports.report(plan, rejected)
        assertIs<WriteOutcome.OutcomeUnknown>(report.outcome)
        assertTrue("indisvalid" in report.line, report.line)
        assertFalse(report.line.contains("rolled back", ignoreCase = true), report.line)
    }

    @Test
    fun failureReportsClaimARollbackOnlyWhenTheEngineProvesOne() {
        matrix.forEach { fixture ->
            val plan = sealed(fixture)
            WritePhase.entries.forEach { phase ->
                FailureEvidence.entries.forEach { evidence ->
                    val failure = WriteFailure(phase, evidence, "E1", "engine said no")
                    val report = EngineFailureReports.report(plan, failure)
                    val notDispatched = phase != WritePhase.Dispatch || evidence == FailureEvidence.NotDispatched
                    val rejected = evidence == FailureEvidence.ServerRejected
                    val expected = when {
                        phase == WritePhase.Acknowledged -> WriteOutcome.Committed::class
                        notDispatched -> WriteOutcome.NotApplied::class
                        rejected && fixture.rollsBack -> WriteOutcome.RolledBack::class
                        else -> WriteOutcome.OutcomeUnknown::class
                    }
                    val context = "${fixture.engine} $phase $evidence: ${report.line}"
                    assertEquals(expected, report.outcome::class, context)
                    assertEquals(plan.bindingDigest, report.outcome.admission)
                    val claimsRollback = report.line.contains("rolled back", ignoreCase = true)
                    assertEquals(report.outcome is WriteOutcome.RolledBack, claimsRollback, context)
                    assertTrue("target=${fixture.store.capabilityPath}" in report.evidence, context)
                    assertTrue("engine=${fixture.engine.name}" in report.evidence, context)
                    assertTrue("evidence=${evidence.name}" in report.evidence, context)
                    assertTrue("code=E1" in report.evidence, context)
                    if (report.outcome is WriteOutcome.OutcomeUnknown) {
                        assertTrue(fixture.recovery.reference in report.line, context)
                    }
                }
            }
        }
    }

    @Test
    fun failureReportsNameEachTargetsOwnRecoveryStep() {
        val lost = WriteFailure(WritePhase.Dispatch, FailureEvidence.TransportLost, "io", "connection reset")
        val steps = mapOf(
            postgres to "pg_stat_activity",
            memgraph to "snapshot snap-7",
            d1 to "Time Travel bookmark bm-7",
            clickHouse to "system.query_log",
            sqlite to "database file",
        )
        steps.forEach { (fixture, step) ->
            val line = EngineFailureReports.report(sealed(fixture), lost).line
            assertTrue(line.startsWith("Outcome unknown"), line)
            assertTrue(step in line, line)
        }

        val mutationStatement = "ALTER TABLE events DELETE WHERE ts < 7"
        val mutation = ready(clickHouse, mutationStatement)
        assertEquals(StatementClass.ClickHouseMutation, mutation.classified.statementClass)
        assertEquals(Use.Admin, mutation.classified.requiredUse)
        val plan = mutation.seal(
            "plan-mutation", clickHouse.store, ImpactEstimate(500, LockSeverity.NonTransactional, 1_000),
            BeforeImageDigest.capture(emptyList()), clickHouse.recovery, "sha256:m", "mutation", false, now,
        )
        val rejected = WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "http_500", "timeout")
        val report = EngineFailureReports.report(plan, rejected)
        assertIs<WriteOutcome.OutcomeUnknown>(report.outcome)
        assertTrue("system.mutations" in report.line, report.line)
        val accepted = EngineFailureReports.report(
            plan,
            WriteFailure(WritePhase.Acknowledged, FailureEvidence.Unclassified, null, "receipt row count missing"),
        )
        assertIs<WriteOutcome.Committed>(accepted.outcome)
        assertTrue("runs asynchronously" in accepted.line, accepted.line)
    }

    @Test
    fun classifiersReadWordsOutsideLiteralsAndCommentsAndSeeHiddenWrites() {
        fun pg(sql: String) = PostgresSafetyContract.classify(sql)
        assertEquals(StatementClass.UnboundedDml, pg("DELETE FROM users -- where id = 1").statementClass)
        assertEquals(StatementClass.UnboundedDml, pg("DELETE FROM users /* where id = 1 */").statementClass)
        assertEquals(StatementClass.UnboundedDml, pg("UPDATE users SET note = 'where'").statementClass)
        assertEquals(StatementClass.BoundedBatchDml, pg("DELETE FROM users WHERE note = '--'").statementClass)
        val cte = pg("WITH gone AS (DELETE FROM users RETURNING id) SELECT count(*) FROM gone")
        assertEquals(StatementClass.UnboundedDml, cte.statementClass)
        assertEquals("postgres.dml.delete", cte.engineClassification)
        assertEquals(Use.Admin, cte.requiredUse)
        assertEquals(StatementClass.UnboundedDml, pg("EXPLAIN ANALYZE DELETE FROM users").statementClass)
        assertEquals(StatementClass.ReadOnly, pg("EXPLAIN DELETE FROM users").statementClass)
        assertEquals(StatementClass.ReadOnly, pg("WITH x AS (SELECT 1) SELECT * FROM x").statementClass)
        assertFalse(pg("VACUUM accounts").supportsTransactionalRollback)

        val sqliteCte = SqliteSafetyContract.classify("WITH x AS (SELECT 1) DELETE FROM cache WHERE key IN x")
        assertEquals("sqlite.dml.delete", sqliteCte.engineClassification)
        val d1Cte = D1SafetyContract.classify("WITH x AS (SELECT 1) DELETE FROM notes")
        assertEquals(StatementClass.UnboundedDml, d1Cte.statementClass)

        fun cypher(query: String) = MemgraphSafetyContract.classify(query).statementClass
        assertEquals(StatementClass.GraphWrite, cypher("MATCH (a)-->(b) SET b.seen = true"))
        assertEquals(StatementClass.GraphWrite, cypher("MATCH (a)-[:KNOWS]->(b) SET b.seen = true"))
        assertEquals(StatementClass.UnboundedDml, cypher("MATCH (n) DETACH DELETE n // where n.id = 1"))
        assertEquals(StatementClass.UnboundedDml, cypher("MATCH (n {note: 'where'}) DETACH DELETE n"))
        assertEquals(StatementClass.UnboundedDml, cypher("MATCH (n {note: \"where\"}) DETACH DELETE n"))
        assertEquals(StatementClass.ReadOnly, cypher("MATCH (n {note: 'set'}) RETURN n"))
        val procedure = MemgraphSafetyContract.classify("CALL periodic.iterate('x', 'y', {})")
        assertFalse(procedure.supportsTransactionalRollback)
    }

    @Test
    fun dryRunAndGuardRefuseStatementsNoPlanCanDescribeTruthfully() {
        val smuggled = mapOf(
            postgres to "UPDATE accounts SET plan = 'pro' WHERE id = 7; DROP TABLE accounts",
            memgraph to "MATCH (u:User {id: 7}) SET u.plan = 'pro'; MATCH (n) DETACH DELETE n",
            d1 to "UPDATE notes SET archived = 1 WHERE id = 'n7'; DROP TABLE notes",
            clickHouse to "INSERT INTO events VALUES (7, 'ok'); DROP TABLE events",
            sqlite to "UPDATE cache SET hits = 2 WHERE key = 'k7'; DROP TABLE cache",
        )
        smuggled.forEach { (fixture, sql) ->
            val refused = assertIs<EngineDryRun.Refused>(EngineDryRuns.rehearse(fixture.engine, sql))
            assertEquals("multiple_statements", refused.code)
            assertEquals("multiple_statements", blocked(fixture, sealed(fixture, statement = sql)))
            assertIs<EngineDryRun.Ready>(EngineDryRuns.rehearse(fixture.engine, fixture.statement + ";"))
            val commit = assertIs<EngineDryRun.Refused>(EngineDryRuns.rehearse(fixture.engine, "COMMIT"))
            assertEquals("transaction_control", commit.code)
        }
        assertIs<EngineDryRun.Ready>(
            EngineDryRuns.rehearse(StoreEngine.Postgres, "UPDATE accounts SET note = ';' WHERE id = 7"),
        )
        assertIs<EngineDryRun.Ready>(
            EngineDryRuns.rehearse(StoreEngine.Memgraph, "MATCH (u {id: 7}) SET u.note = \"a;b\""),
        )

        val session =
            assertIs<EngineDryRun.Refused>(EngineDryRuns.rehearse(StoreEngine.Postgres, "SET search_path = x"))
        assertEquals("session_setting", session.code)
        assertIs<EngineDryRun.Ready>(EngineDryRuns.rehearse(StoreEngine.Postgres, "SET LOCAL lock_timeout = '1s'"))
        val sessionPlan = sealed(
            postgres,
            statement = "SET search_path = x",
            statementClass = StatementClass.Administrative,
            label = "postgres.admin",
            lock = LockSeverity.TableExclusive,
        )
        val sessionDecision = PostgresSafetyContract.guardApply(
            lease(postgres, Use.Admin),
            sessionPlan,
            "SET search_path = x",
            now + 100L,
        )
        assertEquals("session_setting", assertIs<ApplyGuardDecision.Blocked>(sessionDecision).code)

        val pragma = assertIs<EngineDryRun.Refused>(EngineDryRuns.rehearse(StoreEngine.D1, "PRAGMA foreign_keys = OFF"))
        assertEquals("d1_forbidden_statement", pragma.code)
        val pragmaPlan = sealed(
            d1,
            statement = "PRAGMA foreign_keys = OFF",
            statementClass = StatementClass.Administrative,
            label = D1SafetyContract.FORBIDDEN_ADMIN,
        )
        val pragmaDecision = D1SafetyContract.guardApply(
            lease(d1, Use.Admin),
            pragmaPlan,
            "PRAGMA foreign_keys = OFF",
            now + 100L,
        )
        assertEquals("d1_forbidden_statement", assertIs<ApplyGuardDecision.Blocked>(pragmaDecision).code)

        val read = assertIs<EngineDryRun.Refused>(EngineDryRuns.rehearse(StoreEngine.ClickHouse, "SELECT 1"))
        assertEquals("read_only_statement", read.code)
    }
}
