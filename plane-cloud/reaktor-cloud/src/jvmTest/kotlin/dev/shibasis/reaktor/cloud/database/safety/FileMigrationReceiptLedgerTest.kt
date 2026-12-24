package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileMigrationReceiptLedgerTest {
    private val now = 1_800_000_000_000L
    private val connection = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val init = DeclaredMigration("1", "V1__init.sql", "CREATE TABLE notes (id uuid PRIMARY KEY);\n")
    private val alter = DeclaredMigration("2", "V2__seen.sql", "ALTER TABLE notes ADD COLUMN seen boolean;\n")

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("migration-receipts-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteTreeSafely(within = dir.parentFile)
        }
    }

    private fun sampleReceipt(
        receiptId: String,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
        appliedAt: Long = now + 100,
    ): MigrationApplyReceipt {
        val envName = if (environment == WriteEnvironment.Production) "production" else "dev"
        val applied = listOf(
            AppliedMigration(
                init.version,
                init.name,
                MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, init.sql),
            ),
        )
        val migrations = MigrationSet(MigrationLedgerKind.Flyway, listOf(init, alter), applied)
        val plan = assertIs<MigrationPlanDecision.Planned>(
            MigrationPlans.plan(
                MigrationPlanRequest(
                    engine = StoreEngine.Postgres,
                    target = WriteTarget("postgres/$envName", connection),
                    identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
                    policy = WritePolicy("kernel-floor", "LiveRead", false, "sha256:plan"),
                    environment = environment,
                    environmentName = envName,
                    migrations = migrations,
                    receipt = "plan-1",
                ),
                now,
            ),
        ).plan
        val req = MigrationApplyRequest(
            plan = plan,
            engine = StoreEngine.Postgres,
            target = plan.target,
            identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
            policy = WritePolicy(
                "kernel-floor",
                "DataMigration",
                environment == WriteEnvironment.Production,
                "sha256:a",
            ),
            environment = environment,
            environmentName = envName,
            migrations = migrations,
            receiptId = receiptId,
        )
        val step = assertIs<MigrationApplyGateDecision.Admitted>(
            MigrationApplyGate.admit(req, appliedAt),
        ).steps.single()
        val steps = listOf(
            MigrationStepReceipt(
                version = step.step.version,
                name = step.step.name,
                sqlDigest = step.step.sqlDigest,
                statementClass = step.step.statementClass,
                transactional = step.step.transactional,
                admissionDigest = step.admission.bindingDigest,
                outcome = WriteOutcome.Committed(step.admission.bindingDigest),
                ledgerRecorded = true,
            ),
        )
        val after = applied + AppliedMigration(
            alter.version,
            alter.name,
            MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, alter.sql),
        )
        val (reconciledSteps, reconciliation) = MigrationReconciler.reconcile(plan, migrations.declared, steps, after)
        return MigrationApplyReceipts.settle(req, reconciledSteps, reconciliation, appliedAt, appliedAt + 50)
    }

    @Test
    fun persistsAndReloadsVerifiedReceiptsAtomically() = withDir { dir ->
        val writer = FileMigrationReceiptLedger(dir)
        val first = sampleReceipt("apply-001", WriteEnvironment.NonProduction, now + 100)
        val second = sampleReceipt("apply-002", WriteEnvironment.Production, now + 200)

        writer.append(first)
        writer.append(first)
        writer.append(second)

        val reader = FileMigrationReceiptLedger(dir)
        assertEquals(first, reader.find("apply-001"))
        assertEquals(second, reader.find("apply-002"))
        assertNull(reader.find("missing"))
        assertEquals(listOf("apply-002", "apply-001"), reader.all().map { it.receiptId })
        assertEquals(listOf("apply-002"), reader.all(environment = WriteEnvironment.Production).map { it.receiptId })
        assertEquals(first, reader.latest("postgres/dev"))
        assertEquals(listOf("apply-001"), reader.forPlan(first.planDigest).map { it.receiptId })
        assertTrue(File(dir, "apply-001.json").isFile)
    }

    @Test
    fun rejectsTamperedFilesConflictingDuplicatesAndUnsafeIds() = withDir { dir ->
        val ledger = FileMigrationReceiptLedger(dir)
        val first = sampleReceipt("apply-001")
        ledger.append(first)

        val conflicting = sampleReceipt("apply-001", appliedAt = now + 999)
        assertFailsWith<IllegalArgumentException> { ledger.append(conflicting) }

        assertFailsWith<IllegalArgumentException> { ledger.find("../escape") }
        assertFailsWith<IllegalArgumentException> { ledger.append(first.copy(summary = "unsealed")) }

        val stored = File(dir, "apply-001.json")
        stored.writeText(stored.readText().replace("Applied 1 of 1", "Tampered summary"))
        assertFailsWith<IllegalStateException> { ledger.find("apply-001") }
    }
}
