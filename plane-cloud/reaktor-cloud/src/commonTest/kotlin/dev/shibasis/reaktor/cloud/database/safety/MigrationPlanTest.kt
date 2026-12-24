package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.ComparisonBasis
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MigrationPlanTest {
    private val now = 1_800_000_000_000L
    private val connection = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val init = DeclaredMigration("1", "V1__init.sql", "CREATE TABLE notes (id uuid PRIMARY KEY);\n")
    private val seen =
        DeclaredMigration(
            "2",
            "V2__seen.sql",
            "-- DROP TABLE notes is only a comment\nALTER TABLE notes ADD COLUMN seen boolean;\n" +
                "INSERT INTO notes (id) VALUES ('00000000-0000-0000-0000-000000000001'); -- a; DROP TABLE x\n",
        )
    private val drop =
        DeclaredMigration("3", "V3__drop.sql", "DROP TABLE legacy_notes;\nINSERT INTO audit VALUES ('x;y');\n")
    private val applied = listOf(row(init))

    private fun row(migration: DeclaredMigration): AppliedMigration {
        val checksum = MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, migration.sql)
        return AppliedMigration(migration.version, migration.name, checksum)
    }

    private fun request(
        declared: List<DeclaredMigration> = listOf(init, seen, drop),
        applied: List<AppliedMigration> = this.applied,
        engine: StoreEngine = StoreEngine.Postgres,
        ledger: MigrationLedgerKind = MigrationLedgerKind.Flyway,
        fallback: RecoveryPoint? = null,
    ) = MigrationPlanRequest(
        engine = engine,
        target = WriteTarget("postgres/dev", connection),
        identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
        policy = WritePolicy("kernel-floor", "LiveRead", false, "sha256:plan"),
        environment = WriteEnvironment.NonProduction,
        environmentName = "dev",
        migrations = MigrationSet(ledger, declared, applied, fallback),
        receipt = "migrate-1",
    )

    private fun MigrationPlanRequest.declaring(fallback: RecoveryPoint) =
        copy(migrations = migrations.copy(fallback = fallback))

    private fun planned(request: MigrationPlanRequest = request()): MigrationPlan =
        assertIs<MigrationPlanDecision.Planned>(MigrationPlans.plan(request, now)).plan

    private fun refusal(request: MigrationPlanRequest): String =
        assertIs<MigrationPlanDecision.Refused>(MigrationPlans.plan(request, now)).code

    private fun MigrationPlan.rejection(
        declared: List<DeclaredMigration> = listOf(init, seen, drop),
        applied: List<AppliedMigration> = this@MigrationPlanTest.applied,
        engine: StoreEngine = StoreEngine.Postgres,
        digest: String = connection,
        time: Long = now + 1,
    ): String = assertIs<PlanVerification.Rejected>(verify(engine, digest, declared, applied, time)).code

    @Test
    fun aPlanListsTheExactPendingStepsClassifiedWithoutRunningAnything() {
        val plan = planned()
        assertEquals(ComparisonBasis.Exact, plan.basis)
        assertEquals(listOf("2", "3"), plan.steps.map { it.version })
        val (alter, destructive) = plan.steps
        assertEquals(seen.digest, alter.sqlDigest)
        assertEquals(2, alter.statements)
        assertEquals(StatementClass.SchemaDdl, alter.statementClass)
        assertEquals(LockSeverity.TableExclusive, alter.lockSeverity)
        assertEquals(StatementClass.DestructiveDdl, destructive.statementClass)
        assertEquals(2, destructive.statements)
        assertTrue(plan.steps.all { it.transactional })
        assertEquals(WriteAdmissions.TRANSACTION_RECOVERY, plan.fallback.kind)
        assertEquals(now + MigrationPlan.MAX_TTL_MILLIS, plan.expiresAtEpochMillis)
        val verdict = plan.verify(StoreEngine.Postgres, connection, listOf(init, seen, drop), applied, now + 1)
        assertIs<PlanVerification.Valid>(verdict)
    }

    @Test
    fun applyRefusesAPlanWhoseTargetLedgerOrRepositoryDrifted() {
        val plan = planned()
        val elsewhere = WriteTarget.connectionDigest("""{"type":"KubernetesService"}""")
        assertEquals("target_drift", plan.rejection(digest = elsewhere))
        assertEquals("engine_drift", plan.rejection(engine = StoreEngine.D1))
        assertEquals("ledger_drift", plan.rejection(applied = applied + row(seen)))
        assertEquals("migration_drift", plan.rejection(declared = listOf(init, seen.copy(sql = seen.sql + "\n"), drop)))
        val fourth = DeclaredMigration("4", "V4__more.sql", "ALTER TABLE notes ADD COLUMN more int;\n")
        assertEquals("migration_drift", plan.rejection(declared = listOf(init, seen, drop, fourth)))
        assertEquals("migration_drift", plan.rejection(declared = listOf(init, seen, drop, drop.copy(name = "again"))))
        assertEquals("plan_expired", plan.rejection(time = plan.expiresAtEpochMillis + 1))
        assertEquals("not_yet_valid", plan.rejection(time = now - 1))
        assertEquals("digest_drift", plan.copy(receipt = "migrate-2").rejection())
        val widened = plan.copy(fallback = plan.fallback.copy(reference = "elsewhere"))
        assertFalse(widened.computeBindingDigest() == plan.bindingDigest)
    }

    @Test
    fun aDriftedOrOutOfOrderLedgerIsRefusedWithTheComparisonAttached() {
        val changed = request(applied = listOf(AppliedMigration("1", "V1__init.sql", "123")))
        val refused = assertIs<MigrationPlanDecision.Refused>(MigrationPlans.plan(changed, now))
        assertEquals("ledger_drift", refused.code)
        assertNotNull(refused.diff)
        assertEquals("out_of_order", refusal(request(applied = listOf(row(init), row(drop)))))
        assertEquals("nothing_pending", refusal(request(applied = listOf(row(init), row(seen), row(drop)))))
    }

    @Test
    fun migrationsThatCannotBeRecoveredTruthfullyAreRefused() {
        fun only(sql: String) = request(declared = listOf(init, DeclaredMigration("2", "V2__x.sql", sql)))
        assertEquals("transaction_control", refusal(only("BEGIN;\nALTER TABLE notes ADD COLUMN x int;\nCOMMIT;\n")))
        assertEquals("session_setting", refusal(only("SET search_path = app;\nALTER TABLE notes ADD COLUMN x int;\n")))
        assertEquals("empty_migration", refusal(only("-- nothing but a comment\n")))
        val concurrent = "CREATE INDEX CONCURRENTLY notes_x ON notes (x);\n"
        assertEquals("undeclared_fallback", refusal(only(concurrent)))
        val pitr = RecoveryPoint("pitr", "repo2", supportsTransactionalRollback = false)
        val outside = planned(only(concurrent).declaring(pitr))
        assertFalse(outside.steps.single().transactional)
        assertEquals(pitr, outside.fallback)
        val claimsUndo = RecoveryPoint("transaction", "per-migration", supportsTransactionalRollback = true)
        assertEquals("recovery_mismatch", refusal(only(concurrent).declaring(claimsUndo)))
    }

    @Test
    fun functionBodiesAndAtomicBlocksStayOneStatement() {
        val function =
            "CREATE FUNCTION touch() RETURNS trigger AS \$\$ BEGIN NEW.at = now(); COMMIT; RETURN NEW; END \$\$ " +
                "LANGUAGE plpgsql;\n" +
                "CREATE FUNCTION one() RETURNS int LANGUAGE sql BEGIN ATOMIC SELECT CASE WHEN true THEN 1 END; END;\n"
        val plan = planned(request(declared = listOf(init, DeclaredMigration("2", "V2__fn.sql", function))))
        assertEquals(2, plan.steps.single().statements)
    }

    @Test
    fun unsupportedEnginesLedgersAndTargetsAreRefused() {
        assertEquals("no_migration_ledger", refusal(request(engine = StoreEngine.ClickHouse)))
        assertEquals("ledger_mismatch", refusal(request(engine = StoreEngine.D1)))
        assertEquals("ledger_mismatch", refusal(request(ledger = MigrationLedgerKind.D1)))
        val alias = request().copy(target = WriteTarget("staging-alias", connection, sharesProduction = true))
        assertEquals("shared_production", refusal(alias))
        assertEquals("invalid_ttl", refusal(request().copy(ttlMillis = MigrationPlan.MAX_TTL_MILLIS + 1)))
        assertEquals("missing_receipt", refusal(request().copy(receipt = " ")))
    }

    @Test
    fun d1PlansRecoverThroughATimeTravelBookmark() {
        val ledger = listOf(AppliedMigration("1", "V1__init.sql"))
        val d1 = request(engine = StoreEngine.D1, ledger = MigrationLedgerKind.D1, applied = ledger)
        val plan = planned(d1)
        assertEquals(ComparisonBasis.Identity, plan.basis)
        assertEquals(WriteAdmissions.D1_BOOKMARK, plan.fallback.kind)
        assertFalse(plan.steps.any { it.transactional })
        val backup = RecoveryPoint("backup", "nightly", supportsTransactionalRollback = false)
        assertEquals("missing_d1_bookmark", refusal(d1.declaring(backup)))
    }
}
