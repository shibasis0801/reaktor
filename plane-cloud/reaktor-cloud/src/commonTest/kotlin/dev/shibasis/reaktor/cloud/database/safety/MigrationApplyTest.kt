package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationApplyTest {
    private val now = 1_800_000_000_000L
    private val connection = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val d1Connection = WriteTarget.connectionDigest("""{"type":"CloudflareD1","databaseId":"db-1"}""")
    private val init = DeclaredMigration("1", "V1__init.sql", "CREATE TABLE notes (id uuid PRIMARY KEY);\n")
    private val alter = DeclaredMigration("2", "V2__seen.sql", "ALTER TABLE notes ADD COLUMN seen boolean;\n")
    private val drop = DeclaredMigration("3", "V3__drop.sql", "DROP TABLE legacy_notes;\n")
    private val concurrent =
        DeclaredMigration("2", "V2__idx.sql", "CREATE INDEX CONCURRENTLY notes_seen_idx ON notes (seen);\n")
    private val planner = WriteIdentity("planner-1", PrincipalKind.USER, "operator:planner-1")
    private val applier = WriteIdentity("applier-1", PrincipalKind.USER, "operator:applier-1")

    private fun flywayRow(migration: DeclaredMigration): AppliedMigration =
        AppliedMigration(
            migration.version,
            migration.name,
            MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, migration.sql),
        )

    private fun planRequest(
        declared: List<DeclaredMigration> = listOf(init, alter, drop),
        applied: List<AppliedMigration> = listOf(flywayRow(init)),
        engine: StoreEngine = StoreEngine.Postgres,
        ledger: MigrationLedgerKind = MigrationLedgerKind.Flyway,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
        environmentName: String = "dev",
        target: WriteTarget = WriteTarget(
            if (engine == StoreEngine.D1) "d1/$environmentName" else "postgres/$environmentName",
            if (engine == StoreEngine.D1) d1Connection else connection,
        ),
        fallback: RecoveryPoint? = null,
    ) = MigrationPlanRequest(
        engine = engine,
        target = target,
        identity = planner,
        policy = WritePolicy("kernel-floor", "LiveRead", presenceVerified = false, plan = "sha256:plan"),
        environment = environment,
        environmentName = environmentName,
        migrations = MigrationSet(ledger, declared, applied, fallback),
        receipt = "plan-1",
    )

    private fun planned(request: MigrationPlanRequest = planRequest()): MigrationPlan =
        assertIs<MigrationPlanDecision.Planned>(MigrationPlans.plan(request, now)).plan

    private fun applyRequest(
        plan: MigrationPlan,
        declared: List<DeclaredMigration> = listOf(init, alter, drop),
        applied: List<AppliedMigration> = listOf(flywayRow(init)),
        engine: StoreEngine = plan.engine,
        target: WriteTarget = plan.target,
        identity: WriteIdentity = applier,
        policy: WritePolicy = WritePolicy(
            name = plan.policy.name,
            effect = "DataMigration",
            presenceVerified = plan.environment == WriteEnvironment.Production,
            plan = "sha256:apply",
        ),
        environment: WriteEnvironment = plan.environment,
        environmentName: String = plan.environmentName,
        ledger: MigrationLedgerKind = plan.ledger,
        receiptId: String = "apply-1",
    ) = MigrationApplyRequest(
        plan = plan,
        engine = engine,
        target = target,
        identity = identity,
        policy = policy,
        environment = environment,
        environmentName = environmentName,
        migrations = MigrationSet(ledger, declared, applied, plan.fallback),
        receiptId = receiptId,
    )

    private fun refusal(request: MigrationApplyRequest, at: Long = now + 100): String =
        assertIs<MigrationApplyGateDecision.Refused>(MigrationApplyGate.admit(request, at)).code

    @Test
    fun gateAdmitsValidPostgresNonTransactionalAndD1PlansWithPerStepAdmissions() {
        val pgPlan = planned()
        val pgAdmitted = assertIs<MigrationApplyGateDecision.Admitted>(
            MigrationApplyGate.admit(applyRequest(pgPlan), now + 100),
        )
        assertEquals(listOf("2", "3"), pgAdmitted.steps.map { it.step.version })
        assertTrue(pgAdmitted.steps.all { it.admission.recovery.supportsTransactionalRollback })
        assertEquals("apply-1:2", pgAdmitted.steps[0].admission.receipt)
        assertEquals("apply-1:3", pgAdmitted.steps[1].admission.receipt)

        val pitr = RecoveryPoint("pitr", "wal-g:2026-01-01", supportsTransactionalRollback = false)
        val nonTxPlan = planned(planRequest(declared = listOf(init, concurrent), fallback = pitr))
        val nonTxAdmitted = assertIs<MigrationApplyGateDecision.Admitted>(
            MigrationApplyGate.admit(applyRequest(nonTxPlan, declared = listOf(init, concurrent)), now + 100),
        )
        val step = nonTxAdmitted.steps.single()
        assertFalse(step.step.transactional)
        assertFalse(step.admission.recovery.supportsTransactionalRollback)
        assertEquals(pitr, step.admission.recovery)

        val d1Applied = listOf(AppliedMigration("1", init.name))
        val d1Plan = planned(
            planRequest(
                declared = listOf(init, alter),
                applied = d1Applied,
                engine = StoreEngine.D1,
                ledger = MigrationLedgerKind.D1,
            ),
        )
        val d1Admitted = assertIs<MigrationApplyGateDecision.Admitted>(
            MigrationApplyGate.admit(
                applyRequest(d1Plan, declared = listOf(init, alter), applied = d1Applied),
                now + 100,
            ),
        )
        assertEquals(WriteAdmissions.D1_BOOKMARK, d1Admitted.steps.single().admission.recovery.kind)
        assertFalse(d1Admitted.steps.single().admission.recovery.supportsTransactionalRollback)
    }

    @Test
    fun gateRefusesEveryUnsupportedOrDriftedBindingCombination() {
        val plan = planned()
        val prodPlan = planned(planRequest(environment = WriteEnvironment.Production, environmentName = "production"))

        assertEquals("no_migration_ledger", refusal(applyRequest(plan, engine = StoreEngine.ClickHouse)))
        assertEquals("engine_drift", refusal(applyRequest(plan, engine = StoreEngine.D1)))
        assertEquals("ledger_mismatch", refusal(applyRequest(plan, ledger = MigrationLedgerKind.D1)))
        assertEquals("unnamed_environment", refusal(applyRequest(plan, environmentName = " ")))
        assertEquals("missing_receipt", refusal(applyRequest(plan, receiptId = " ")))
        val shared = plan.target.copy(sharesProduction = true)
        assertEquals("shared_production", refusal(applyRequest(plan, target = shared)))
        val otherConn = WriteTarget.connectionDigest("""{"type":"KubernetesService"}""")
        assertEquals("target_drift", refusal(applyRequest(plan, target = WriteTarget("postgres/dev", otherConn))))
        assertEquals("environment_drift", refusal(applyRequest(plan, environmentName = "staging")))
        assertEquals(
            "policy_drift",
            refusal(applyRequest(plan, policy = WritePolicy("other-policy", "DataMigration", false, "sha256:apply"))),
        )
        assertEquals(
            "production_presence",
            refusal(
                applyRequest(
                    prodPlan,
                    policy = WritePolicy("kernel-floor", "DataMigration", presenceVerified = false, plan = "sha256:a"),
                ),
            ),
        )
        assertEquals("plan_expired", refusal(applyRequest(plan), at = plan.expiresAtEpochMillis + 1))
        assertEquals("not_yet_valid", refusal(applyRequest(plan), at = now - 1))
        assertEquals("digest_drift", refusal(applyRequest(plan.copy(receipt = "tampered"))))
        assertEquals("ledger_drift", refusal(applyRequest(plan, applied = listOf(flywayRow(init), flywayRow(alter)))))
        assertEquals(
            "migration_drift",
            refusal(applyRequest(plan, declared = listOf(init, alter.copy(sql = alter.sql + "\n"), drop))),
        )
    }

    @Test
    fun reconciliationAndReceiptsDistinguishAppliedPartialFailedUnknownAndRefused() {
        val plan = planned()
        val req = applyRequest(plan)
        val admitted = assertIs<MigrationApplyGateDecision.Admitted>(MigrationApplyGate.admit(req, now + 100))
        val step2 = admitted.steps[0]
        val step3 = admitted.steps[1]

        // 1. Cleanly applied & reconciled
        val committedSteps = listOf(
            stepReceipt(step2, WriteOutcome.Committed(step2.admission.bindingDigest)),
            stepReceipt(step3, WriteOutcome.Committed(step3.admission.bindingDigest)),
        )
        val afterAll = listOf(flywayRow(init), flywayRow(alter), flywayRow(drop))
        val (recSteps, rec) = MigrationReconciler.reconcile(plan, req.migrations.declared, committedSteps, afterAll)
        assertTrue(rec.reconciled)
        assertEquals(listOf("2", "3"), rec.recordedVersions)
        assertTrue(recSteps.all { it.ledgerRecorded })
        val appliedReceipt = MigrationApplyReceipts.settle(req, recSteps, rec, now + 100, now + 200)
        assertEquals(MigrationApplyState.Applied, appliedReceipt.state)
        assertTrue(appliedReceipt.verifyIntegrity())

        // 2. Contradictory ledger after commit settles as OutcomeUnknown
        val (missingSteps, missingRec) =
            MigrationReconciler.reconcile(plan, req.migrations.declared, committedSteps, listOf(flywayRow(init)))
        assertFalse(missingRec.reconciled)
        assertEquals(listOf("2", "3"), missingRec.missingVersions)
        val contradicted = MigrationApplyReceipts.settle(req, missingSteps, missingRec, now + 100, now + 200)
        assertEquals(MigrationApplyState.OutcomeUnknown, contradicted.state)
        assertTrue(contradicted.verifyIntegrity())

        // 3. Partial apply (step 2 committed, step 3 rolled back)
        val rollback = WriteOutcomes.settle(
            step3.admission,
            WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "42P01", "table does not exist"),
        )
        assertIs<WriteOutcome.RolledBack>(rollback)
        val partialSteps = listOf(
            stepReceipt(step2, WriteOutcome.Committed(step2.admission.bindingDigest)),
            stepReceipt(step3, rollback),
        )
        val (pSteps, pRec) = MigrationReconciler.reconcile(
            plan,
            req.migrations.declared,
            partialSteps,
            listOf(flywayRow(init), flywayRow(alter)),
        )
        val partialReceipt = MigrationApplyReceipts.settle(req, pSteps, pRec, now + 100, now + 200)
        assertEquals(MigrationApplyState.Partial, partialReceipt.state)
        assertTrue(pRec.reconciled)
        assertEquals(listOf("2"), pRec.recordedVersions)

        // 4. Failed apply (step 2 rolled back, step 3 skipped)
        val firstFail = WriteOutcomes.settle(
            step2.admission,
            WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "42701", "duplicate column"),
        )
        val failedSteps = listOf(
            stepReceipt(step2, firstFail),
            stepReceipt(step3, null, skipped = true),
        )
        val failedReceipt = MigrationApplyReceipts.settle(req, failedSteps, null, now + 100, now + 200)
        assertEquals(MigrationApplyState.Failed, failedReceipt.state)

        // 5. Non-transactional Postgres failure settles as OutcomeUnknown, never RolledBack
        val pitr = RecoveryPoint("pitr", "wal-g:1", supportsTransactionalRollback = false)
        val nonTxPlan = planned(planRequest(declared = listOf(init, concurrent), fallback = pitr))
        val nonTxReq = applyRequest(nonTxPlan, declared = listOf(init, concurrent))
        val nonTxStep = assertIs<MigrationApplyGateDecision.Admitted>(
            MigrationApplyGate.admit(nonTxReq, now + 100),
        ).steps.single()
        val nonTxOutcome = WriteOutcomes.settle(
            nonTxStep.admission,
            WriteFailure(WritePhase.Dispatch, FailureEvidence.ServerRejected, "55000", "concurrent index failed"),
        )
        assertIs<WriteOutcome.OutcomeUnknown>(nonTxOutcome)
        val unknownReceipt = MigrationApplyReceipts.settle(
            nonTxReq,
            listOf(stepReceipt(nonTxStep, nonTxOutcome)),
            null,
            now + 100,
            now + 200,
        )
        assertEquals(MigrationApplyState.OutcomeUnknown, unknownReceipt.state)

        // 6. Refused receipt binds every field and verifies integrity
        val refusedReceipt = MigrationApplyReceipts.refused(req, "ledger_drift", "drifted", now + 100)
        assertEquals(MigrationApplyState.Refused, refusedReceipt.state)
        assertEquals("ledger_drift", refusedReceipt.refusalCode)
        assertTrue(refusedReceipt.verifyIntegrity())
    }

    @Test
    fun receiptIntegrityDetectsAnyTamperedFieldAndSurvivesJsonRoundTrip() {
        val plan = planned()
        val req = applyRequest(plan)
        val receipt = MigrationApplyReceipts.refused(req, "plan_expired", "expired", now + 100)
        assertTrue(receipt.verifyIntegrity())

        val json = Json { encodeDefaults = true }
        val decoded = json.decodeFromString(
            MigrationApplyReceipt.serializer(),
            json.encodeToString(MigrationApplyReceipt.serializer(), receipt),
        )
        assertEquals(receipt, decoded)
        assertTrue(decoded.verifyIntegrity())

        assertFalse(receipt.copy(engine = StoreEngine.D1).verifyIntegrity())
        assertFalse(receipt.copy(target = receipt.target.copy(id = "other")).verifyIntegrity())
        assertFalse(receipt.copy(plannerIdentity = applier).verifyIntegrity())
        assertFalse(receipt.copy(applierIdentity = planner).verifyIntegrity())
        assertFalse(receipt.copy(policy = receipt.policy.copy(presenceVerified = true)).verifyIntegrity())
        assertFalse(receipt.copy(environment = WriteEnvironment.Production).verifyIntegrity())
        assertFalse(receipt.copy(planDigest = "0".repeat(64)).verifyIntegrity())
        assertFalse(receipt.copy(planExpiresAtEpochMillis = receipt.planExpiresAtEpochMillis + 1).verifyIntegrity())
        assertFalse(receipt.copy(fallback = receipt.fallback.copy(reference = "other")).verifyIntegrity())
        assertFalse(receipt.copy(state = MigrationApplyState.Applied).verifyIntegrity())
        assertFalse(receipt.copy(receiptDigest = "").verifyIntegrity())
    }

    @Test
    fun inMemoryLedgerEnforcesIntegrityIdempotencyAndQueries() {
        val ledger = InMemoryMigrationReceiptLedger()
        val plan = planned()
        val req1 = applyRequest(plan, receiptId = "apply-1")
        val req2 = applyRequest(plan, receiptId = "apply-2")
        val r1 = MigrationApplyReceipts.refused(req1, "ledger_drift", "drifted", now + 100)
        val r2 = MigrationApplyReceipts.refused(req2, "plan_expired", "expired", now + 200)

        assertEquals(r1, ledger.append(r1))
        assertEquals(r1, ledger.append(r1))
        assertEquals(r2, ledger.append(r2))
        assertEquals(r1, ledger.find("apply-1"))
        assertNull(ledger.find("missing"))
        assertEquals(listOf("apply-2", "apply-1"), ledger.forPlan(plan.bindingDigest).map { it.receiptId })
        assertEquals(r2, ledger.latest("postgres/dev"))
        assertEquals(2, ledger.all("postgres/dev", WriteEnvironment.NonProduction).size)
        assertTrue(ledger.all("postgres/dev", WriteEnvironment.Production).isEmpty())

        assertFailsWith<IllegalArgumentException> {
            ledger.append(r1.copy(summary = "tampered"))
        }
        val conflicting = MigrationApplyReceipts.refused(req1, "different_code", "different", now + 300)
        assertNotNull(conflicting.receiptDigest)
        assertFailsWith<IllegalArgumentException> {
            ledger.append(conflicting)
        }
    }

    private fun stepReceipt(
        item: AdmittedMigrationStep,
        outcome: WriteOutcome?,
        skipped: Boolean = false,
    ) = MigrationStepReceipt(
        version = item.step.version,
        name = item.step.name,
        sqlDigest = item.step.sqlDigest,
        statementClass = item.step.statementClass,
        transactional = item.step.transactional,
        admissionDigest = item.admission.bindingDigest.takeUnless { skipped },
        outcome = outcome,
        skipped = skipped,
    )
}
