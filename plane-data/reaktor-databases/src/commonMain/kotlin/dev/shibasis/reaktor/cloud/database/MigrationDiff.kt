package dev.shibasis.reaktor.cloud.database

import dev.shibasis.reaktor.core.digest.Sha256
import kotlinx.serialization.Serializable

/** One migration the repository declares: the version and name its ledger records, and the exact SQL apply runs. */
@Serializable
data class DeclaredMigration(val version: String, val name: String, val sql: String) {
    init {
        require(version.isNotBlank() && name.isNotBlank()) { "A declared migration has a version and a name" }
        require(sql.isNotBlank()) { "Migration $version has no SQL" }
    }

    /** The SHA-256 of the exact bytes apply would send. */
    val digest: String get() = Sha256.hex(sql.encodeToByteArray())

    override fun toString(): String = "DeclaredMigration($version, $name)"
}

/** One ledger row, with the fingerprint the ledger itself recorded when its format keeps one. */
@Serializable
data class AppliedMigration(
    val version: String,
    val name: String,
    val fingerprint: String? = null,
    val succeeded: Boolean = true,
)

/**
 * How a migration was matched to its ledger row. [Exact] means the ledger keeps a fingerprint that Reaktor recomputes
 * from the declared bytes, so a match proves the same content ran. [Identity] is the declared fallback for ledgers that
 * keep none: version and name match, and the content is unproven.
 */
@Serializable
enum class ComparisonBasis { Exact, Identity }

/** Where one migration stands between the repository and the ledger. */
@Serializable
enum class MigrationState {
    Applied,
    Pending,

    /** Pending, but older than a migration the ledger already applied. */
    OutOfOrder,

    /** Applied under a name or with content other than the repository declares now. */
    Changed,

    /** The ledger recorded it as failed. */
    Failed,

    /** In the ledger, but not in the repository. */
    Undeclared,
}

@Serializable
data class MigrationComparison(
    val version: String,
    val name: String,
    val state: MigrationState,
    val basis: ComparisonBasis,
)

/** The comparison of a repository's migrations with one ledger, in version order. */
@Serializable
data class MigrationDiff(val ledger: MigrationLedgerKind, val entries: List<MigrationComparison>) {
    /** Exact only when every migration the ledger holds was matched by content. */
    val basis: ComparisonBasis
        get() =
            if (entries.any { it.state != MigrationState.Pending && it.basis == ComparisonBasis.Identity }) {
                ComparisonBasis.Identity
            } else {
                ComparisonBasis.Exact
            }

    val pending: List<MigrationComparison> get() = entries.filter { it.state == MigrationState.Pending }

    /** Every entry that makes applying the pending migrations unsafe until a person resolves it. */
    val drift: List<MigrationComparison>
        get() = entries.filter { it.state != MigrationState.Applied && it.state != MigrationState.Pending }
}

/** Compares declared migrations with a ledger exactly where the ledger allows it, and says so where it does not. */
object MigrationDiffs {
    private const val BYTE_ORDER_MARK = "﻿"
    private val lineBreak = Regex("\r\n|\r|\n")
    private val versionSeparator = Regex("[._-]")

    fun compare(
        ledger: MigrationLedgerKind,
        declared: List<DeclaredMigration>,
        applied: List<AppliedMigration>,
    ): MigrationDiff {
        val versions = declared.map { it.version }
        require(versions.distinct().size == versions.size) { "Each declared migration has its own version" }
        val rows = applied.associateBy { it.version }
        val newest = rows.keys.maxWithOrNull(byVersion)
        val known = declared.map { compare(ledger, it, rows[it.version], newest) }
        val undeclared =
            (rows.keys - versions.toSet()).map { version ->
                val row = rows.getValue(version)
                MigrationComparison(version, row.name, MigrationState.Undeclared, ComparisonBasis.Identity)
            }
        return MigrationDiff(ledger, (known + undeclared).sortedWith(compareBy(byVersion) { it.version }))
    }

    /**
     * The fingerprint [ledger] records for [sql], when Reaktor implements that ledger's own algorithm. Flyway records
     * the CRC-32 of the script's lines without their line breaks, after a leading byte-order mark is dropped.
     */
    fun fingerprint(ledger: MigrationLedgerKind, sql: String): String? =
        when (ledger) {
            MigrationLedgerKind.Flyway -> Crc32.of(sql.removePrefix(BYTE_ORDER_MARK).replace(lineBreak, "")).toString()
            else -> null
        }

    /** The SHA-256 of a ledger's rows in version order, so a plan proves its ledger has not changed since. */
    fun ledgerDigest(applied: List<AppliedMigration>): String {
        val canonical =
            applied.sortedWith(compareBy(byVersion) { it.version }).joinToString("\n") { row ->
                listOf(row.version, row.name, row.fingerprint ?: "-", row.succeeded.toString())
                    .joinToString("|") { "${it.length}:$it" }
            }
        return Sha256.hex(canonical.encodeToByteArray())
    }

    /** Orders versions segment by segment, numerically where both segments are numbers, so 1.10 follows 1.9. */
    val byVersion: Comparator<String> =
        Comparator { left, right ->
            val leftSegments = left.split(versionSeparator)
            val rightSegments = right.split(versionSeparator)
            val order = leftSegments.zip(rightSegments).map { (a, b) -> compareSegment(a, b) }.firstOrNull { it != 0 }
            order ?: leftSegments.size.compareTo(rightSegments.size)
        }

    private fun compare(
        ledger: MigrationLedgerKind,
        migration: DeclaredMigration,
        row: AppliedMigration?,
        newest: String?,
    ): MigrationComparison {
        val expected = fingerprint(ledger, migration.sql)
        val exact = expected != null && (row == null || row.fingerprint != null)
        val checked = expected.takeIf { exact }
        val state = if (row == null) pending(migration.version, newest) else applied(migration, row, checked)
        val basis = if (exact) ComparisonBasis.Exact else ComparisonBasis.Identity
        return MigrationComparison(migration.version, migration.name, state, basis)
    }

    private fun pending(version: String, newest: String?): MigrationState =
        if (newest != null && byVersion.compare(version, newest) < 0) {
            MigrationState.OutOfOrder
        } else {
            MigrationState.Pending
        }

    private fun applied(migration: DeclaredMigration, row: AppliedMigration, expected: String?): MigrationState =
        when {
            !row.succeeded -> MigrationState.Failed
            row.name != migration.name -> MigrationState.Changed
            expected != null && row.fingerprint != expected -> MigrationState.Changed
            else -> MigrationState.Applied
        }

    private fun compareSegment(left: String, right: String): Int {
        val numeric = left.isNotEmpty() && right.isNotEmpty() && left.all(Char::isDigit) && right.all(Char::isDigit)
        if (!numeric) return left.compareTo(right)
        val a = left.trimStart('0')
        val b = right.trimStart('0')
        return if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)
    }
}

/** IEEE CRC-32, as java.util.zip.CRC32 computes it, over the UTF-8 bytes of a string. */
internal object Crc32 {
    private const val POLYNOMIAL = 0xEDB88320.toInt()
    private val table =
        IntArray(256) { entry ->
            (0 until 8).fold(entry) { crc, _ -> if (crc and 1 != 0) (crc ushr 1) xor POLYNOMIAL else crc ushr 1 }
        }

    fun of(text: String): Int =
        text.encodeToByteArray()
            .fold(-1) { crc, byte -> table[(crc xor byte.toInt()) and 0xFF] xor (crc ushr 8) }
            .inv()
}
