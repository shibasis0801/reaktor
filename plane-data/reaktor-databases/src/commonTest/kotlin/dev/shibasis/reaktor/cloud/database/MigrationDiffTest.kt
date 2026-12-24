package dev.shibasis.reaktor.cloud.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationDiffTest {
    private val init = DeclaredMigration("1", "V1__init.sql", "CREATE TABLE notes (id uuid PRIMARY KEY);\n")
    private val seen = DeclaredMigration("2", "V2__seen.sql", "ALTER TABLE notes ADD COLUMN seen boolean;\n")
    private val index = DeclaredMigration("10", "V10__index.sql", "CREATE INDEX notes_seen ON notes (seen);\n")

    private fun checksum(migration: DeclaredMigration) =
        MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, migration.sql)

    private fun row(
        migration: DeclaredMigration,
        fingerprint: String? = checksum(migration),
        succeeded: Boolean = true,
    ) = AppliedMigration(migration.version, migration.name, fingerprint, succeeded)

    private fun flyway(declared: List<DeclaredMigration>, applied: List<AppliedMigration>) =
        MigrationDiffs.compare(MigrationLedgerKind.Flyway, declared, applied)

    private fun states(diff: MigrationDiff) = diff.entries.associate { it.version to it.state }

    @Test
    fun flywayLedgersCompareExactlyByTheChecksumFlywayRecords() {
        val diff = flyway(listOf(init, seen, index), listOf(row(init), row(seen)))
        assertEquals(ComparisonBasis.Exact, diff.basis)
        val applied = MigrationState.Applied
        val expected = mapOf("1" to applied, "2" to applied, "10" to MigrationState.Pending)
        assertEquals(expected, states(diff))
        assertEquals(listOf("10"), diff.pending.map { it.version })
        assertTrue(diff.drift.isEmpty())
        val edited = seen.copy(sql = "ALTER TABLE notes ADD COLUMN seen boolean NOT NULL;\n")
        assertEquals(MigrationState.Changed, states(flyway(listOf(init, edited), listOf(row(init), row(seen))))["2"])
    }

    @Test
    fun theFlywayChecksumIgnoresLineBreakStyleAndALeadingByteOrderMarkButNothingElse() {
        val unix = MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, "SELECT 1;\nSELECT 2;\n")
        assertEquals(unix, MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, "﻿SELECT 1;\r\nSELECT 2;\r\n"))
        assertNotEquals(unix, MigrationDiffs.fingerprint(MigrationLedgerKind.Flyway, "SELECT 1; SELECT 2;\n"))
        assertNull(MigrationDiffs.fingerprint(MigrationLedgerKind.SchemaMigrations, "SELECT 1;"))
    }

    @Test
    fun ledgersWithoutAFingerprintFallBackToIdentityAndSaySo() {
        val applied = listOf(AppliedMigration("1", "V1__init.sql"), AppliedMigration("2", "V2__renamed.sql"))
        val diff = MigrationDiffs.compare(MigrationLedgerKind.SchemaMigrations, listOf(init, seen, index), applied)
        assertEquals(ComparisonBasis.Identity, diff.basis)
        assertEquals(MigrationState.Applied, states(diff)["1"])
        assertEquals(MigrationState.Changed, states(diff)["2"])
        assertEquals(ComparisonBasis.Identity, flyway(listOf(init), listOf(row(init, fingerprint = null))).basis)
    }

    @Test
    fun failedUndeclaredAndOutOfOrderMigrationsAreDrift() {
        val hotfix = AppliedMigration("11", "V11__hotfix.sql")
        val late = DeclaredMigration("3", "V3__late.sql", "ALTER TABLE notes ADD COLUMN late int;\n")
        val ledger = listOf(row(init), row(seen, succeeded = false), row(index), hotfix)
        val diff = flyway(listOf(init, seen, late, index), ledger)
        assertEquals(
            listOf("2" to MigrationState.Failed, "3" to MigrationState.OutOfOrder, "11" to MigrationState.Undeclared),
            diff.drift.map { it.version to it.state },
        )
        assertEquals(listOf("1", "2", "3", "10", "11"), diff.entries.map { it.version })
    }

    @Test
    fun versionsOrderBySegmentNumericallyAndLedgerDigestsIgnoreRowOrder() {
        val ordered = listOf("1.9", "20261201093000", "1.10", "2", "01.2", "1.2.1").sortedWith(MigrationDiffs.byVersion)
        assertEquals(listOf("01.2", "1.2.1", "1.9", "1.10", "2", "20261201093000"), ordered)
        val rows = listOf(row(init), row(seen))
        assertEquals(MigrationDiffs.ledgerDigest(rows), MigrationDiffs.ledgerDigest(rows.reversed()))
        val rewritten = listOf(row(init), row(seen, "1"))
        assertNotEquals(MigrationDiffs.ledgerDigest(rows), MigrationDiffs.ledgerDigest(rewritten))
    }
}
