package dev.shibasis.reaktor.cloud.database.infra

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.ComparisonBasis
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDialect
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedger
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import dev.shibasis.reaktor.cloud.database.MigrationState
import dev.shibasis.reaktor.cloud.database.SqlReadStatement
import dev.shibasis.reaktor.cloud.database.safety.AdmittedMigrationStep
import dev.shibasis.reaktor.cloud.database.safety.FailureEvidence
import dev.shibasis.reaktor.cloud.database.safety.InMemoryMigrationReceiptLedger
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyGate
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyGateDecision
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyReceipt
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyReceipts
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyRequest
import dev.shibasis.reaktor.cloud.database.safety.MigrationApplyState
import dev.shibasis.reaktor.cloud.database.safety.MigrationPlan
import dev.shibasis.reaktor.cloud.database.safety.MigrationPlanDecision
import dev.shibasis.reaktor.cloud.database.safety.MigrationPlanRequest
import dev.shibasis.reaktor.cloud.database.safety.MigrationPlans
import dev.shibasis.reaktor.cloud.database.safety.MigrationReconciler
import dev.shibasis.reaktor.cloud.database.safety.MigrationSet
import dev.shibasis.reaktor.cloud.database.safety.MigrationStepReceipt
import dev.shibasis.reaktor.cloud.database.safety.RecoveryPoint
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissions
import dev.shibasis.reaktor.cloud.database.safety.WriteEnvironment
import dev.shibasis.reaktor.cloud.database.safety.WriteFailure
import dev.shibasis.reaktor.cloud.database.safety.WriteIdentity
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcome
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcomes
import dev.shibasis.reaktor.cloud.database.safety.WritePhase
import dev.shibasis.reaktor.cloud.database.safety.WritePolicy
import dev.shibasis.reaktor.cloud.database.safety.WriteTarget
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Multiplatform migration evidence verification (`q-infra`): dry-run rehearsal, version ordering,
 * drift/out-of-order/non-transactional gates, post-apply reconciliation, tamper-evident receipts,
 * and safe ledger discovery/paging SQL across PostgreSQL and D1.
 */
class MigrationEvidenceAndReconciliationTest {
    private val now = 1_800_000_000_000L
    private val pgConn = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val d1Conn = WriteTarget.connectionDigest("""{"type":"CloudflareD1","databaseId":"db-edge-1"}""")
    private val planner = WriteIdentity("planner-1", PrincipalKind.USER, "operator:planner-1")
    private val applier = WriteIdentity("applier-1", PrincipalKind.USER, "operator:applier-1")

    private val v1 = DeclaredMigration("1.9", "V1_9__init.sql", "CREATE TABLE items (id uuid PRIMARY KEY);\n")
    private val v2 = DeclaredMigration("1.10", "V1_10__state.sql", "ALTER TABLE items ADD COLUMN state text;\n")
    private val v3 = DeclaredMigration("1.11", "V1_11__drop_old.sql", "DROP TABLE old_items;\n")
    private val concurrent = DeclaredMigration(
        "1.10",
        "V1_10__idx.sql",
        "CREATE INDEX CONCURRENTLY items_state_idx ON items (state);\n",
    )

    private fun flywayRow(migration: DeclaredMigration, succeeded: Boolean = true): AppliedMigration = AppliedMigration(
        version = migration.version,
        name = migration.name,
        fingerprint = MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, migration.sql),
        succeeded = succeeded,
    )

    private fun planRequest(
        declared: List<DeclaredMigration> = listOf(v1, v2, v3),
        applied: List<AppliedMigration> = listOf(flywayRow(v1)),
        engine: StoreEngine = StoreEngine.Postgres,
        ledger: MigrationLedgerKind = MigrationLedgerKind.Flyway,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
        environmentName: String = if (environment == WriteEnvironment.Production) "production" else "dev",
        fallback: RecoveryPoint? = null,
    ): MigrationPlanRequest = MigrationPlanRequest(
        engine = engine,
        target = WriteTarget(
            "${engine.name.lowercase()}/$environmentName",
            if (engine == StoreEngine.D1) d1Conn else pgConn,
        ),
        identity = planner,
        policy = WritePolicy("kernel-floor", "LiveRead", presenceVerified = false, plan = "sha256:plan"),
        environment = environment,
        environmentName = environmentName,
        migrations = MigrationSet(ledger, declared, applied, fallback),
        receipt = "plan-evidence-1",
    )

    private fun applyRequest(
        plan: MigrationPlan,
        declared: List<DeclaredMigration> = listOf(v1, v2, v3),
        applied: List<AppliedMigration> = listOf(flywayRow(v1)),
        presenceVerified: Boolean = plan.environment == WriteEnvironment.Production,
        receiptId: String = "apply-evidence-1",
    ): MigrationApplyRequest = MigrationApplyRequest(
        plan = plan,
        engine = plan.engine,
        target = plan.target,
        identity = applier,
        policy = WritePolicy(plan.policy.name, "DataMigration", presenceVerified, "sha256:apply"),
        environment = plan.environment,
        environmentName = plan.environmentName,
        migrations = MigrationSet(plan.ledger, declared, applied, plan.fallback),
        receiptId = receiptId,
    )

    private fun stepReceipt(
        step: AdmittedMigrationStep,
        outcome: WriteOutcome?,
        skipped: Boolean = false,
    ): MigrationStepReceipt = MigrationStepReceipt(
        version = step.step.version,
        name = step.step.name,
        sqlDigest = step.step.sqlDigest,
        statementClass = step.step.statementClass,
        transactional = step.step.transactional,
        admissionDigest = step.admission.bindingDigest.takeUnless { skipped },
        outcome = outcome,
        skipped = skipped,
    )

    @Test
    fun migrationDryRunEnforcesNumericOrderingDriftDetectionAndNonTransactionalFallback() {
        // Numeric version ordering places 1.10 after 1.9, with exact Flyway CRC-32 comparison
        val diff = MigrationDiffs.compare(MigrationLedgerKind.Flyway, listOf(v2, v1), listOf(flywayRow(v1)))
        assertEquals(ComparisonBasis.Exact, diff.basis)
        assertEquals(listOf("1.9", "1.10"), diff.entries.map { it.version })
        assertEquals(listOf(MigrationState.Applied, MigrationState.Pending), diff.entries.map { it.state })

        // Out-of-order migration (1.8 declared after 1.9 applied) is refused
        val older = DeclaredMigration("1.8", "V1_8__late.sql", "CREATE TABLE late (id int);\n")
        val outOfOrder = assertIs<MigrationPlanDecision.Refused>(
            MigrationPlans.plan(planRequest(declared = listOf(older, v1, v2)), now),
        )
        assertEquals("out_of_order", outOfOrder.code)
        assertNotNull(outOfOrder.diff)

        // Modified already-applied migration checksum causes ledger_drift
        val editedV1 = v1.copy(sql = "CREATE TABLE items (id bigint PRIMARY KEY);\n")
        val drifted = assertIs<MigrationPlanDecision.Refused>(
            MigrationPlans.plan(planRequest(declared = listOf(editedV1, v2)), now),
        )
        assertEquals("ledger_drift", drifted.code)

        // Transaction control and session settings inside migrations are refused before planning
        val withTx = DeclaredMigration("1.10", "V1_10__tx.sql", "BEGIN; ALTER TABLE items ADD COLUMN x int; COMMIT;")
        assertEquals(
            "transaction_control",
            assertIs<MigrationPlanDecision.Refused>(
                MigrationPlans.plan(planRequest(declared = listOf(v1, withTx)), now),
            ).code,
        )
        val withSet = DeclaredMigration("1.10", "V1_10__set.sql", "SET search_path = app; CREATE TABLE t (id int);")
        assertEquals(
            "session_setting",
            assertIs<MigrationPlanDecision.Refused>(
                MigrationPlans.plan(planRequest(declared = listOf(v1, withSet)), now),
            ).code,
        )

        // Non-transactional Postgres step (CREATE INDEX CONCURRENTLY) demands an explicit non-tx fallback
        assertEquals(
            "undeclared_fallback",
            assertIs<MigrationPlanDecision.Refused>(
                MigrationPlans.plan(planRequest(declared = listOf(v1, concurrent), fallback = null), now),
            ).code,
        )
        val bogusTxFallback = RecoveryPoint("tx", "savepoint", supportsTransactionalRollback = true)
        assertEquals(
            "recovery_mismatch",
            assertIs<MigrationPlanDecision.Refused>(
                MigrationPlans.plan(planRequest(declared = listOf(v1, concurrent), fallback = bogusTxFallback), now),
            ).code,
        )
        val pitrFallback = RecoveryPoint("pitr", "wal-g:2026-12-13T00:00Z", supportsTransactionalRollback = false)
        val plannedConcurrent = assertIs<MigrationPlanDecision.Planned>(
            MigrationPlans.plan(planRequest(declared = listOf(v1, concurrent), fallback = pitrFallback), now),
        ).plan
        assertFalse(plannedConcurrent.steps.single().transactional)
        assertEquals(pitrFallback, plannedConcurrent.fallback)
    }

    @Test
    fun migrationApplyGateReconcilerAndLedgerProduceTamperEvidentReceiptsAcrossAllStates() {
        val ledger = InMemoryMigrationReceiptLedger()
        val prodPlan = assertIs<MigrationPlanDecision.Planned>(
            MigrationPlans.plan(
                planRequest(environment = WriteEnvironment.Production, environmentName = "production"),
                now,
            ),
        ).plan

        // 1. Production apply without verified presence is refused and recorded as a sealed Refused receipt
        val unverifiedReq = applyRequest(prodPlan, presenceVerified = false, receiptId = "apply-refused-1")
        val refusedGate = assertIs<MigrationApplyGateDecision.Refused>(
            MigrationApplyGate.admit(unverifiedReq, now + 100),
        )
        assertEquals("production_presence", refusedGate.code)
        val refusedReceipt = MigrationApplyReceipts.refused(
            unverifiedReq,
            refusedGate.code,
            refusedGate.detail,
            now + 100,
        )
        assertEquals(MigrationApplyState.Refused, refusedReceipt.state)
        assertTrue(refusedReceipt.verifyIntegrity())
        ledger.append(refusedReceipt)

        // 2. Verified production apply admits both steps and reconciles cleanly as Applied
        val verifiedReq = applyRequest(prodPlan, presenceVerified = true, receiptId = "apply-ok-2")
        val admitted = assertIs<MigrationApplyGateDecision.Admitted>(MigrationApplyGate.admit(verifiedReq, now + 200))
        assertEquals(listOf("1.10", "1.11"), admitted.steps.map { it.step.version })
        val committedSteps = admitted.steps.map { stepReceipt(it, WriteOutcome.Committed(it.admission.bindingDigest)) }
        val (reconciledSteps, reconciliation) = MigrationReconciler.reconcile(
            prodPlan,
            listOf(v1, v2, v3),
            committedSteps,
            listOf(flywayRow(v1), flywayRow(v2), flywayRow(v3)),
        )
        assertTrue(reconciliation.reconciled)
        assertEquals(listOf("1.10", "1.11"), reconciliation.recordedVersions)
        val appliedReceipt = MigrationApplyReceipts.settle(
            verifiedReq,
            reconciledSteps,
            reconciliation,
            now + 200,
            now + 350,
        )
        assertEquals(MigrationApplyState.Applied, appliedReceipt.state)
        assertTrue(appliedReceipt.verifyIntegrity())
        ledger.append(appliedReceipt)

        // 3. Transport loss on step 2 settles as OutcomeUnknown even when step 1 committed
        val lostReq = applyRequest(prodPlan, presenceVerified = true, receiptId = "apply-unknown-3")
        val lostOutcome = WriteOutcomes.settle(
            admitted.steps[1].admission,
            WriteFailure(WritePhase.Dispatch, FailureEvidence.TransportLost, null, "socket reset"),
        )
        assertIs<WriteOutcome.OutcomeUnknown>(lostOutcome)
        val mixedSteps = listOf(
            stepReceipt(admitted.steps[0], WriteOutcome.Committed(admitted.steps[0].admission.bindingDigest)),
            stepReceipt(admitted.steps[1], lostOutcome),
        )
        val (uSteps, uRec) = MigrationReconciler.reconcile(
            prodPlan,
            listOf(v1, v2, v3),
            mixedSteps,
            afterApplied = null,
            readFailure = "connection closed",
        )
        assertFalse(uRec.reconciled)
        val unknownReceipt = MigrationApplyReceipts.settle(lostReq, uSteps, uRec, now + 400, now + 500)
        assertEquals(MigrationApplyState.OutcomeUnknown, unknownReceipt.state)
        assertFalse(unknownReceipt.summary.contains("rolled back", ignoreCase = true))
        ledger.append(unknownReceipt)

        // 4. Ledger enforces integrity, idempotent re-append, conflicting-id rejection, and JSON round-trip
        assertEquals(appliedReceipt, ledger.append(appliedReceipt))
        assertEquals(3, ledger.forPlan(prodPlan.bindingDigest).size)
        assertEquals(unknownReceipt, ledger.latest("postgres/production"))
        assertTrue(ledger.all("postgres/production", WriteEnvironment.NonProduction).isEmpty())

        val json = Json { encodeDefaults = true }
        val roundTripped = json.decodeFromString(
            MigrationApplyReceipt.serializer(),
            json.encodeToString(MigrationApplyReceipt.serializer(), appliedReceipt),
        )
        assertEquals(appliedReceipt, roundTripped)
        assertTrue(roundTripped.verifyIntegrity())

        assertFailsWith<IllegalArgumentException> {
            ledger.append(appliedReceipt.copy(summary = "forged"))
        }
        assertFailsWith<IllegalArgumentException> {
            ledger.append(MigrationApplyReceipts.refused(verifiedReq, "other", "conflict", now + 600))
        }
    }

    @Test
    fun migrationLedgerDiscoveryRecognitionAndPagingStayReadOnlyAndRejectInjection() {
        val pgDiscover = MigrationLedger.discover(MigrationDialect.Postgres)
        assertEquals(pgDiscover, SqlReadStatement.normalize(pgDiscover, readOnlyTransaction = true))

        val d1Discover = MigrationLedger.discover(MigrationDialect.D1)
        assertEquals(d1Discover, SqlReadStatement.normalize(d1Discover, readOnlyTransaction = false))

        // Recognize all Postgres ledger kinds and D1, verify paging SQL is strictly read-only
        val pgFlyway = assertNotNull(
            MigrationLedger.recognize(
                MigrationDialect.Postgres,
                "public",
                "flyway_schema_history",
                listOf("installed_rank", "version", "script", "checksum", "success"),
                readable = true,
            ),
        )
        assertEquals(MigrationLedgerKind.Flyway, pgFlyway.kind)
        val pgPage = pgFlyway.page(page = 1, size = 50)
        assertEquals(pgPage, SqlReadStatement.normalize(pgPage, readOnlyTransaction = true))
        assertTrue("ORDER BY \"installed_rank\" DESC LIMIT 50 OFFSET 50" in pgPage, pgPage)

        val d1Ledger = assertNotNull(
            MigrationLedger.recognize(
                MigrationDialect.D1,
                "main",
                "d1_migrations",
                listOf("id", "name", "applied_at"),
                readable = true,
            ),
        )
        assertEquals(MigrationLedgerKind.D1, d1Ledger.kind)
        val d1Page = d1Ledger.page(page = 0, size = 25)
        assertEquals(d1Page, SqlReadStatement.normalize(d1Page, readOnlyTransaction = false))

        // Unreadable ledger refuses paging; mismatched dialect/schema or bad identifiers fail cleanly
        val unreadable = assertNotNull(
            MigrationLedger.recognize(
                MigrationDialect.Postgres,
                "public",
                "flyway_schema_history",
                listOf("installed_rank", "version", "script", "success"),
                readable = false,
            ),
        )
        assertFailsWith<IllegalArgumentException> { unreadable.page() }
        assertNull(
            MigrationLedger.recognize(
                MigrationDialect.Postgres,
                "public",
                "d1_migrations",
                listOf("id", "name", "applied_at"),
                readable = true,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            MigrationLedger.discover(MigrationDialect.D1, schema = "other", table = "d1_migrations")
        }
        assertFailsWith<IllegalArgumentException> {
            MigrationLedger.discover(MigrationDialect.Postgres, schema = "public", table = "bad\\table")
        }

        // D1 plan produces Identity basis and Time Travel bookmark recovery
        val d1Plan = assertIs<MigrationPlanDecision.Planned>(
            MigrationPlans.plan(
                planRequest(
                    declared = listOf(v1, v2),
                    applied = listOf(AppliedMigration(v1.version, v1.name)),
                    engine = StoreEngine.D1,
                    ledger = MigrationLedgerKind.D1,
                ),
                now,
            ),
        ).plan
        assertEquals(ComparisonBasis.Identity, d1Plan.basis)
        assertEquals(WriteAdmissions.D1_BOOKMARK, d1Plan.fallback.kind)
        assertFalse(d1Plan.fallback.supportsTransactionalRollback)
    }
}
