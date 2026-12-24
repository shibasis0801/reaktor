package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import kotlinx.serialization.Serializable

/**
 * One pending migration exactly as apply would run it, classified statement by statement without executing anything:
 * the digest of its bytes, its most severe statement class and lock, and whether it can run inside one transaction.
 */
@Serializable
data class DryRunStep(
    val version: String,
    val name: String,
    val sqlDigest: String,
    val statements: Int,
    val statementClass: StatementClass,
    val engineClassification: String,
    val lockSeverity: LockSeverity,
    val transactional: Boolean,
) {
    internal fun canonical(): String =
        listOf(
            version, name, sqlDigest, statements.toString(), statementClass.name, engineClassification,
            lockSeverity.name, transactional.toString(),
        ).joinToString("|") { "${it.length}:$it" }
}

internal sealed interface Rehearsal {
    data class Ready(val step: DryRunStep) : Rehearsal

    data class Refused(val code: String, val detail: String) : Rehearsal
}

/**
 * Rehearses a migration on paper. Literals, comments and dollar-quoted bodies never split or classify a statement.
 * A migration that ends its own transaction, or that sets session state a pooled backend would keep, is refused,
 * because the plan could no longer state truthfully what a failure leaves behind.
 */
internal object MigrationDryRun {
    private val transactionControl =
        setOf("begin", "start", "commit", "end", "rollback", "abort", "savepoint", "release")
    private val clusterWide = setOf("database", "tablespace", "subscription")
    private val severity =
        listOf(
            StatementClass.ReadOnly, StatementClass.SingleRowDml, StatementClass.BoundedBatchDml,
            StatementClass.GraphWrite, StatementClass.SchemaDdl, StatementClass.ClickHouseMutation,
            StatementClass.UnboundedDml, StatementClass.Administrative, StatementClass.DestructiveDdl,
            StatementClass.Unknown,
        )

    fun rehearse(engine: StoreEngine, migration: DeclaredMigration): Rehearsal {
        val statements = Statements(migration.sql).words()
        val session = if (engine == StoreEngine.Postgres) SessionSettingGuard.violation(migration.sql) else null
        return when {
            statements.isEmpty() -> refused("empty_migration", "Migration ${migration.version} holds no statement")

            statements.any { it.endsTransaction() } ->
                refused(
                    "transaction_control",
                    "Migration ${migration.version} opens or ends its own transaction; apply runs each migration in " +
                        "one, so remove BEGIN, COMMIT and ROLLBACK",
                )

            session != null ->
                refused("session_setting", "Migration ${migration.version}: $session. Use SET LOCAL instead")

            else -> Rehearsal.Ready(step(engine, migration, statements))
        }
    }

    private fun step(engine: StoreEngine, migration: DeclaredMigration, statements: List<List<String>>): DryRunStep {
        val contract = EngineSafetyRegistry.forEngine(engine)
        val classified = statements.map { contract.classify(it.joinToString(" ")) }
        val worst = classified.maxBy { severity.indexOf(it.statementClass) }
        val outside = engine == StoreEngine.Postgres && statements.any { it.outsideTransaction() }
        return DryRunStep(
            version = migration.version,
            name = migration.name,
            sqlDigest = migration.digest,
            statements = statements.size,
            statementClass = worst.statementClass,
            engineClassification = worst.engineClassification,
            lockSeverity = classified.maxOf { it.defaultLockSeverity },
            transactional = contract.supportsTransactionalRollback && !outside,
        )
    }

    fun hasOutsideTransaction(sql: String): Boolean = Statements(sql).words().any { it.outsideTransaction() }

    private fun List<String>.endsTransaction(): Boolean = first() in transactionControl

    /** PostgreSQL refuses these inside a transaction block, so a failure part-way cannot roll them back. */
    private fun List<String>.outsideTransaction(): Boolean {
        val second = getOrNull(1)
        val concurrentIndex = "concurrently" in this && "index" in this
        return when (first()) {
            "vacuum" -> true
            "create", "drop" -> second in clusterWide || concurrentIndex
            "reindex" -> "concurrently" in this || second == "system" || second == "database"
            "alter" -> second == "system"
            "cluster" -> size == 1
            else -> false
        }
    }

    private fun refused(code: String, detail: String) = Rehearsal.Refused(code, detail)
}

/**
 * Splits SQL into statements on the semicolons the scanner reports, keeping a SQL-standard `BEGIN ATOMIC … END` body,
 * whose inner statements end in semicolons too, inside the statement that declares it.
 */
private class Statements(private val sql: String) {
    private val statements = mutableListOf<List<String>>()
    private var current = mutableListOf<String>()
    private var atomicDepth = 0

    fun words(): List<List<String>> {
        SqlScanner(sql).scan().forEach(::accept)
        flush()
        return statements
    }

    private fun accept(token: SqlToken) {
        when {
            token == SqlToken.SEMICOLON && atomicDepth == 0 -> flush()
            token is SqlToken.Word -> track(token.text)
            else -> Unit
        }
    }

    private fun track(word: String) {
        val previous = current.lastOrNull()
        current += word
        when {
            word == "atomic" && previous == "begin" -> atomicDepth++
            atomicDepth > 0 && word == "case" -> atomicDepth++
            atomicDepth > 0 && word == "end" -> atomicDepth--
        }
    }

    private fun flush() {
        if (current.isNotEmpty()) statements += current
        current = mutableListOf()
    }
}
