package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind

data class ClassifiedStatement(
    val engine: StoreEngine,
    val statementClass: StatementClass,
    val engineClassification: String,
    val defaultLockSeverity: LockSeverity,
    val requiredUse: Use,
    val supportsTransactionalRollback: Boolean,
)

sealed interface ApplyGuardDecision {
    data class Approved(
        val plan: WritePlan,
        val lease: ConnectionLease,
        val executionMessage: String,
    ) : ApplyGuardDecision

    data class Blocked(
        val code: String,
        val message: String,
    ) : ApplyGuardDecision
}

/**
 * Engine-specific statement classification and Plan/Apply safety contract.
 *
 * Words inside string literals and comments never classify a statement. A plan is approved only when its recovery
 * point states exactly what this engine can undo for this statement, and a failure is reported only as what its
 * evidence proves on this target: [WriteOutcome.RolledBack] needs an engine rejection under a real transaction.
 */
interface EngineSafetyContract {
    val engine: StoreEngine
    val supportsTransactionalRollback: Boolean
    val supportsCopyOnWriteBranch: Boolean

    /** The recovery point kinds this engine actually offers. */
    val recoveryKinds: Set<String>

    fun classify(statement: String): ClassifiedStatement

    fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision

    /** What to do next on this target once [outcome] is known, worded so it never claims an undo that did not run. */
    fun nextStep(plan: WritePlan, outcome: WriteOutcome): String

    /** Whether a rejection of [statement] leaves this engine as if it never ran. */
    fun rollsBack(statement: String): Boolean =
        supportsTransactionalRollback && classify(statement).supportsTransactionalRollback
}

object EngineSafetyRegistry {
    fun forEngine(engine: StoreEngine): EngineSafetyContract = when (engine) {
        StoreEngine.Postgres -> PostgresSafetyContract
        StoreEngine.Memgraph -> MemgraphSafetyContract
        StoreEngine.D1 -> D1SafetyContract
        StoreEngine.ClickHouse -> ClickHouseSafetyContract
        StoreEngine.SQLite -> SqliteSafetyContract
    }
}

object PostgresSafetyContract : EngineSafetyContract {
    override val engine: StoreEngine = StoreEngine.Postgres
    override val supportsTransactionalRollback: Boolean = true
    override val supportsCopyOnWriteBranch: Boolean = true
    override val recoveryKinds: Set<String> = setOf("transaction", "savepoint", "savepoint_and_pitr", "pitr")

    private val dmlVerbs = setOf("insert", "update", "delete", "merge")

    override fun classify(statement: String): ClassifiedStatement {
        val tokens = statementWords(statement)
        val first = tokens.firstOrNull().orEmpty()
        val inTransaction = !MigrationDryRun.hasOutsideTransaction(statement)
        val verb = writeVerb(tokens, dmlVerbs)
        return when {
            verb != null -> {
                val bounded = verb == "insert" || "where" in tokens
                val stmtClass = if (bounded) StatementClass.BoundedBatchDml else StatementClass.UnboundedDml
                val use = if (bounded) Use.Apply else Use.Admin
                classified(stmtClass, "postgres.dml.$verb", LockSeverity.RowLevel, use, inTransaction)
            }

            first in setOf("select", "with", "values", "explain", "show") ->
                classified(StatementClass.ReadOnly, "postgres.read", LockSeverity.None, Use.Read, inTransaction)

            first in setOf("drop", "truncate") ->
                classified(
                    StatementClass.DestructiveDdl,
                    "postgres.destructive_ddl",
                    LockSeverity.TableExclusive,
                    Use.Admin,
                    inTransaction,
                )

            first in setOf("alter", "create") -> {
                val lock = if ("concurrently" in tokens) LockSeverity.TableShare else LockSeverity.TableExclusive
                classified(StatementClass.SchemaDdl, "postgres.ddl", lock, Use.Apply, inTransaction)
            }

            first in setOf("grant", "revoke", "copy", "vacuum", "reindex", "set") ->
                classified(
                    StatementClass.Administrative,
                    "postgres.admin",
                    LockSeverity.TableExclusive,
                    Use.Admin,
                    inTransaction,
                )

            else ->
                classified(StatementClass.Unknown, "postgres.unknown", LockSeverity.TableExclusive, Use.Admin, false)
        }
    }

    override fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision {
        commonApplyGuard(this, lease, plan, statement, nowMillis)?.let { return it }
        SessionSettingGuard.violation(statement)?.let {
            return ApplyGuardDecision.Blocked("session_setting", "$it; use SET LOCAL, which ends with the transaction")
        }
        recoveryGuard(this, plan)?.let { return it }
        val guard = if (plan.recoveryPoint.supportsTransactionalRollback) "transactional" else "non-transactional"
        return ApplyGuardDecision.Approved(plan, lease, "Postgres apply approved under $guard lock_timeout guard")
    }

    override fun nextStep(plan: WritePlan, outcome: WriteOutcome): String {
        val recovery = plan.recoveryPoint
        val pitr = if (recovery.kind.endsWith("pitr")) {
            "point-in-time recovery to ${recovery.reference}"
        } else {
            "the store's point-in-time recovery"
        }
        val words = statementWords(plan.normalizedStatement)
        val concurrentIndex = "concurrently" in words && "index" in words
        return when (outcome) {
            is WriteOutcome.Committed -> "Undoing the committed write needs $pitr"
            is WriteOutcome.RolledBack -> "The transaction rolled back; nothing to undo"
            is WriteOutcome.NotApplied -> "The statement never reached Postgres; nothing changed"
            is WriteOutcome.OutcomeUnknown ->
                if (concurrentIndex) {
                    "An interrupted concurrent index build can leave an INVALID index: check pg_index.indisvalid " +
                        "and drop it before retrying"
                } else {
                    "Check pg_stat_activity for the backend and read the rows before retrying; " +
                        "undoing an applied write needs $pitr"
                }
        }
    }

    private fun classified(
        statementClass: StatementClass,
        label: String,
        lock: LockSeverity,
        use: Use,
        inTransaction: Boolean,
    ): ClassifiedStatement = ClassifiedStatement(engine, statementClass, label, lock, use, inTransaction)
}

object MemgraphSafetyContract : EngineSafetyContract {
    override val engine: StoreEngine = StoreEngine.Memgraph
    override val supportsTransactionalRollback: Boolean = true
    override val supportsCopyOnWriteBranch: Boolean = true
    override val recoveryKinds: Set<String> = setOf("transaction", "snapshot")

    override fun classify(statement: String): ClassifiedStatement {
        val tokens = statementWords(statement, cypher = true)
        return classifyWriteOrSchema(tokens) ?: classifyReadOrAdmin(tokens)
    }

    private fun classifyWriteOrSchema(tokens: List<String>): ClassifiedStatement? {
        val hasDetachDelete = "detach" in tokens && "delete" in tokens
        return when {
            "drop" in tokens && "graph" in tokens ->
                classified(
                    StatementClass.DestructiveDdl,
                    "memgraph.drop_graph",
                    LockSeverity.DatabaseExclusive,
                    Use.Admin,
                    false,
                )

            hasDetachDelete && "where" !in tokens ->
                classified(
                    StatementClass.UnboundedDml,
                    "memgraph.unbounded_detach_delete",
                    LockSeverity.TableExclusive,
                    Use.Admin,
                    true,
                )

            tokens.any { it in CYPHER_WRITE_TOKENS } && "index" !in tokens ->
                classified(StatementClass.GraphWrite, "memgraph.cypher_write", LockSeverity.RowLevel, Use.Apply, true)

            "index" in tokens || "constraint" in tokens ->
                classified(StatementClass.SchemaDdl, "memgraph.schema", LockSeverity.TableExclusive, Use.Apply, false)

            else -> null
        }
    }

    private fun classifyReadOrAdmin(tokens: List<String>): ClassifiedStatement = when (tokens.firstOrNull()) {
        "call" ->
            classified(StatementClass.Administrative, "memgraph.procedure", LockSeverity.TableShare, Use.Admin, false)

        "match", "return", "explain", "profile", "show" ->
            classified(StatementClass.ReadOnly, "memgraph.cypher_read", LockSeverity.None, Use.Read, true)

        else -> classified(StatementClass.Unknown, "memgraph.unknown", LockSeverity.TableExclusive, Use.Admin, false)
    }

    override fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision {
        commonApplyGuard(this, lease, plan, statement, nowMillis)?.let { return it }
        recoveryGuard(this, plan)?.let { return it }
        return ApplyGuardDecision.Approved(
            plan,
            lease,
            "Memgraph Cypher apply approved with ${plan.recoveryPoint.kind} recovery ${plan.recoveryPoint.reference}",
        )
    }

    override fun nextStep(plan: WritePlan, outcome: WriteOutcome): String {
        val recovery = plan.recoveryPoint
        val snapshot = if (recovery.kind == "snapshot") {
            "snapshot ${recovery.reference}"
        } else {
            "a Memgraph snapshot taken before it"
        }
        return when (outcome) {
            is WriteOutcome.Committed -> "Undoing the committed write needs $snapshot"
            is WriteOutcome.RolledBack -> "Memgraph aborted the transaction; nothing to undo"
            is WriteOutcome.NotApplied -> "The query never reached Memgraph; nothing changed"
            is WriteOutcome.OutcomeUnknown ->
                "Read the affected nodes and edges before retrying; undoing an applied write needs $snapshot"
        }
    }

    private fun classified(
        statementClass: StatementClass,
        label: String,
        lock: LockSeverity,
        use: Use,
        inTransaction: Boolean,
    ): ClassifiedStatement = ClassifiedStatement(engine, statementClass, label, lock, use, inTransaction)

    private val CYPHER_WRITE_TOKENS = setOf("create", "merge", "set", "delete", "remove")
}

object D1SafetyContract : EngineSafetyContract {
    override val engine: StoreEngine = StoreEngine.D1
    override val supportsTransactionalRollback: Boolean = false
    override val supportsCopyOnWriteBranch: Boolean = true
    override val recoveryKinds: Set<String> = setOf(WriteAdmissions.D1_BOOKMARK)

    const val FORBIDDEN_ADMIN: String = "d1.forbidden_admin"

    override fun classify(statement: String): ClassifiedStatement {
        val tokens = statementWords(statement)
        val first = tokens.firstOrNull().orEmpty()
        val verb = writeVerb(tokens, SQLITE_DML_VERBS)
        return when {
            verb != null -> {
                val bounded = verb == "insert" || "where" in tokens
                val stmtClass = if (bounded) StatementClass.BoundedBatchDml else StatementClass.UnboundedDml
                val use = if (bounded) Use.Apply else Use.Admin
                classified(stmtClass, "d1.dml.$verb", LockSeverity.DatabaseExclusive, use)
            }

            first in setOf("select", "with", "values", "explain") ->
                classified(StatementClass.ReadOnly, "d1.read", LockSeverity.None, Use.Read)

            first in setOf("attach", "detach", "pragma", "vacuum") ->
                classified(StatementClass.Administrative, FORBIDDEN_ADMIN, LockSeverity.DatabaseExclusive, Use.Admin)

            first == "drop" ->
                classified(StatementClass.DestructiveDdl, "d1.drop", LockSeverity.DatabaseExclusive, Use.Admin)

            first in setOf("alter", "create") ->
                classified(StatementClass.SchemaDdl, "d1.ddl", LockSeverity.DatabaseExclusive, Use.Apply)

            else ->
                classified(StatementClass.Unknown, "d1.unknown", LockSeverity.DatabaseExclusive, Use.Admin)
        }
    }

    override fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision {
        commonApplyGuard(this, lease, plan, statement, nowMillis)?.let { return it }
        if (plan.engineClassification == FORBIDDEN_ADMIN) {
            return ApplyGuardDecision.Blocked(
                "d1_forbidden_statement",
                "D1 refuses ATTACH, DETACH, VACUUM and session PRAGMA statements",
            )
        }
        if (plan.recoveryPoint.kind != WriteAdmissions.D1_BOOKMARK) {
            return ApplyGuardDecision.Blocked(
                "missing_d1_bookmark",
                "D1 writes require a Time Travel bookmark recovery point",
            )
        }
        recoveryGuard(this, plan)?.let { return it }
        return ApplyGuardDecision.Approved(
            plan,
            lease,
            "D1 batch apply approved with Time Travel bookmark ${plan.recoveryPoint.reference}",
        )
    }

    override fun nextStep(plan: WritePlan, outcome: WriteOutcome): String {
        val ref = plan.recoveryPoint.reference
        return when (outcome) {
            is WriteOutcome.Committed -> "Undoing the committed write needs a Time Travel restore to bookmark $ref"
            is WriteOutcome.RolledBack, is WriteOutcome.OutcomeUnknown ->
                "D1 has no interactive transaction: read the rows before retrying, and restore Time Travel " +
                    "bookmark $ref if the write applied"
            is WriteOutcome.NotApplied -> "The batch never reached D1; nothing changed"
        }
    }

    private fun classified(
        statementClass: StatementClass,
        label: String,
        lock: LockSeverity,
        use: Use,
    ): ClassifiedStatement = ClassifiedStatement(engine, statementClass, label, lock, use, false)
}

/**
 * ClickHouse safety contract:
 * - Agents (`PrincipalKind.AGENT`) are strictly restricted to `readonly=1` view-only queries.
 * - ClickHouse mutations are asynchronous and non-transactional; this contract NEVER prints "Rolled back".
 */
object ClickHouseSafetyContract : EngineSafetyContract {
    override val engine: StoreEngine = StoreEngine.ClickHouse
    override val supportsTransactionalRollback: Boolean = false
    override val supportsCopyOnWriteBranch: Boolean = false
    override val recoveryKinds: Set<String> = setOf(WriteAdmissions.BACKUP_RECOVERY, "immutable_part_backup")

    override fun classify(statement: String): ClassifiedStatement {
        val tokens = statementWords(statement)
        val first = tokens.firstOrNull().orEmpty()
        return when {
            first in setOf("select", "with", "show", "describe", "desc", "explain") ->
                classified(StatementClass.ReadOnly, "clickhouse.view_only", LockSeverity.None, Use.Read)

            first == "insert" ->
                classified(
                    StatementClass.BoundedBatchDml,
                    "clickhouse.append_insert",
                    LockSeverity.NonTransactional,
                    Use.Apply,
                )

            first == "alter" && ("update" in tokens || "delete" in tokens) ->
                classified(
                    StatementClass.ClickHouseMutation,
                    MUTATION,
                    LockSeverity.NonTransactional,
                    Use.Admin,
                )

            first in setOf("drop", "truncate", "system", "optimize", "kill") ->
                classified(
                    StatementClass.DestructiveDdl,
                    "clickhouse.destructive_admin",
                    LockSeverity.NonTransactional,
                    Use.Admin,
                )

            first in setOf("create", "alter") ->
                classified(StatementClass.SchemaDdl, "clickhouse.ddl", LockSeverity.NonTransactional, Use.Apply)

            else ->
                classified(StatementClass.Unknown, "clickhouse.unknown", LockSeverity.NonTransactional, Use.Admin)
        }
    }

    override fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision {
        if (lease.principalKind == PrincipalKind.AGENT) {
            return ApplyGuardDecision.Blocked(
                "clickhouse_agent_readonly_only",
                "ClickHouse agents are restricted to readonly=1 view-only queries; writes are forbidden",
            )
        }
        if (lease.sessionSettings["readonly"] == "1") {
            return ApplyGuardDecision.Blocked(
                "clickhouse_readonly_session",
                "ClickHouse session has readonly=1 and cannot apply writes",
            )
        }
        if (plan.recoveryPoint.supportsTransactionalRollback) {
            return ApplyGuardDecision.Blocked(
                "clickhouse_no_tx_rollback",
                "ClickHouse lacks transactional rollback; set supportsTransactionalRollback=false",
            )
        }
        commonApplyGuard(this, lease, plan, statement, nowMillis)?.let { return it }
        recoveryGuard(this, plan)?.let { return it }
        return ApplyGuardDecision.Approved(
            plan,
            lease,
            "ClickHouse non-transactional apply approved; recovery uses backup ${plan.recoveryPoint.reference}",
        )
    }

    override fun nextStep(plan: WritePlan, outcome: WriteOutcome): String {
        val ref = plan.recoveryPoint.reference
        val mutation = plan.engineClassification == MUTATION
        return when (outcome) {
            is WriteOutcome.Committed ->
                if (mutation) {
                    "The mutation was accepted and runs asynchronously; follow it in system.mutations. " +
                        "No transactional undo exists — restore from backup $ref"
                } else {
                    "No transactional undo exists — restore from immutable backup $ref"
                }

            is WriteOutcome.NotApplied -> "The query never reached ClickHouse; nothing changed"

            is WriteOutcome.RolledBack, is WriteOutcome.OutcomeUnknown ->
                if (mutation) {
                    "The mutation may still be running: check system.mutations and KILL MUTATION if needed. " +
                        "No transactional undo exists — restore from backup $ref"
                } else {
                    "Inserted parts may already be visible: check system.query_log and the rows before retrying. " +
                        "No transactional undo exists — restore from backup $ref"
                }
        }
    }

    private fun classified(
        statementClass: StatementClass,
        label: String,
        lock: LockSeverity,
        use: Use,
    ): ClassifiedStatement = ClassifiedStatement(engine, statementClass, label, lock, use, false)

    private const val MUTATION = "clickhouse.async_mutation"
}

object SqliteSafetyContract : EngineSafetyContract {
    override val engine: StoreEngine = StoreEngine.SQLite
    override val supportsTransactionalRollback: Boolean = true
    override val supportsCopyOnWriteBranch: Boolean = true
    override val recoveryKinds: Set<String> = setOf("transaction", "savepoint", "wal_savepoint")

    override fun classify(statement: String): ClassifiedStatement {
        val tokens = statementWords(statement)
        val first = tokens.firstOrNull().orEmpty()
        val verb = writeVerb(tokens, SQLITE_DML_VERBS)
        return when {
            verb != null -> {
                val bounded = verb == "insert" || "where" in tokens
                val stmtClass = if (bounded) StatementClass.BoundedBatchDml else StatementClass.UnboundedDml
                val use = if (bounded) Use.Apply else Use.Admin
                classified(stmtClass, "sqlite.dml.$verb", LockSeverity.DatabaseExclusive, use, true)
            }

            first in setOf("select", "with", "values", "explain") ->
                classified(StatementClass.ReadOnly, "sqlite.read", LockSeverity.None, Use.Read, true)

            first in setOf("attach", "detach", "pragma") ->
                classified(
                    StatementClass.Administrative,
                    "sqlite.admin",
                    LockSeverity.DatabaseExclusive,
                    Use.Admin,
                    false,
                )

            first == "vacuum" ->
                classified(
                    StatementClass.DestructiveDdl,
                    "sqlite.destructive",
                    LockSeverity.DatabaseExclusive,
                    Use.Admin,
                    false,
                )

            first == "drop" ->
                classified(
                    StatementClass.DestructiveDdl,
                    "sqlite.destructive",
                    LockSeverity.DatabaseExclusive,
                    Use.Admin,
                    true,
                )

            first in setOf("alter", "create") ->
                classified(StatementClass.SchemaDdl, "sqlite.ddl", LockSeverity.DatabaseExclusive, Use.Apply, true)

            else ->
                classified(StatementClass.Unknown, "sqlite.unknown", LockSeverity.DatabaseExclusive, Use.Admin, false)
        }
    }

    override fun guardApply(
        lease: ConnectionLease,
        plan: WritePlan,
        statement: String,
        nowMillis: Long,
    ): ApplyGuardDecision {
        commonApplyGuard(this, lease, plan, statement, nowMillis)?.let { return it }
        if (lease.sessionSettings["query_only"] == "ON") {
            return ApplyGuardDecision.Blocked("sqlite_query_only", "SQLite lease has query_only=ON")
        }
        recoveryGuard(this, plan)?.let { return it }
        return ApplyGuardDecision.Approved(
            plan,
            lease,
            "SQLite WAL apply approved with savepoint ${plan.recoveryPoint.reference}",
        )
    }

    override fun nextStep(plan: WritePlan, outcome: WriteOutcome): String {
        val recovery = plan.recoveryPoint
        return when (outcome) {
            is WriteOutcome.Committed -> "Undoing the committed write needs a copy of the database file from before it"
            is WriteOutcome.RolledBack ->
                "SQLite rolled back to ${recovery.kind} ${recovery.reference}; nothing to undo"
            is WriteOutcome.NotApplied -> "The statement never reached SQLite; nothing changed"
            is WriteOutcome.OutcomeUnknown ->
                "Read the database file before retrying; undoing an applied write needs a copy of the file " +
                    "from before it"
        }
    }

    private fun classified(
        statementClass: StatementClass,
        label: String,
        lock: LockSeverity,
        use: Use,
        txRollback: Boolean,
    ): ClassifiedStatement = ClassifiedStatement(engine, statementClass, label, lock, use, txRollback)
}

private fun commonApplyGuard(
    contract: EngineSafetyContract,
    lease: ConnectionLease,
    plan: WritePlan,
    statement: String,
    nowMillis: Long,
): ApplyGuardDecision.Blocked? {
    if (!lease.isActive(nowMillis)) {
        return ApplyGuardDecision.Blocked("lease_expired", "Connection lease ${lease.leaseId} expired")
    }
    if (lease.store.engine != contract.engine || plan.engine != contract.engine) {
        return ApplyGuardDecision.Blocked("engine_mismatch", "Lease/plan engine does not match ${contract.engine}")
    }
    if (lease.readOnlyEnforced) {
        return ApplyGuardDecision.Blocked("readonly_lease", "Lease ${lease.leaseId} is read-only (${lease.use})")
    }
    if (plan.branchScope != null && !contract.supportsCopyOnWriteBranch) {
        return ApplyGuardDecision.Blocked(
            "cow_branch_unsupported",
            "${contract.engine} does not support CoW branch writes",
        )
    }
    val verification = plan.verifyForApply(statement, lease.store, nowMillis)
    if (verification is PlanVerification.Rejected) {
        return ApplyGuardDecision.Blocked(verification.code, verification.detail)
    }
    statementShapeRefusal(contract.engine, statement)?.let { return it }
    val classified = contract.classify(statement)
    return classificationDrift(plan, classified) ?: dryRunDrift(plan) ?: when {
        classified.requiredUse == Use.Admin && lease.use != Use.Admin ->
            ApplyGuardDecision.Blocked(
                "insufficient_lease_use",
                "Statement class ${classified.statementClass} requires Use.Admin lease",
            )

        else -> null
    }
}

/** One statement per plan, and never one that opens or ends the transaction the guard reasons about. */
internal fun statementShapeRefusal(engine: StoreEngine, statement: String): ApplyGuardDecision.Blocked? {
    val words = statementWords(statement, cypher = engine == StoreEngine.Memgraph)
    return when {
        words.isEmpty() -> ApplyGuardDecision.Blocked("empty_statement", "The plan holds no statement")
        statementCount(statement, engine) > 1 ->
            ApplyGuardDecision.Blocked("multiple_statements", "A plan binds exactly one statement; split the write")
        words.first() in TRANSACTION_CONTROL ->
            ApplyGuardDecision.Blocked(
                "transaction_control",
                "The apply runs inside its own transaction; remove ${words.first().uppercase()}",
            )
        else -> null
    }
}

private fun classificationDrift(plan: WritePlan, classified: ClassifiedStatement): ApplyGuardDecision.Blocked? =
    when {
        classified.statementClass != plan.statementClass ->
            ApplyGuardDecision.Blocked(
                "classification_drift",
                "Statement class ${classified.statementClass} differs from plan ${plan.statementClass}",
            )

        classified.engineClassification != plan.engineClassification ->
            ApplyGuardDecision.Blocked(
                "engine_classification_drift",
                "Engine classification ${classified.engineClassification} differs from plan " +
                    plan.engineClassification,
            )

        plan.impactEstimate.lockSeverity.ordinal < classified.defaultLockSeverity.ordinal ->
            ApplyGuardDecision.Blocked(
                "lock_understated",
                "Plan states ${plan.impactEstimate.lockSeverity} lock; the engine takes " +
                    "${classified.defaultLockSeverity}",
            )

        else -> null
    }

/** Dry-run evidence must precede the seal and be no older than one plan lifetime. */
private fun dryRunDrift(plan: WritePlan): ApplyGuardDecision.Blocked? {
    val verifiedAt = plan.dryRunEvidence.verifiedAtEpochMillis
    return when {
        verifiedAt > plan.createdAtEpochMillis ->
            ApplyGuardDecision.Blocked("dry_run_after_seal", "Dry-run evidence postdates the sealed plan")

        plan.createdAtEpochMillis - verifiedAt > WritePlan.MAX_EXPIRY_MILLIS ->
            ApplyGuardDecision.Blocked("dry_run_stale", "Dry-run evidence is older than 15 minutes; re-plan")

        else -> null
    }
}

/** The recovery point states exactly what this engine can undo for the planned statement. */
private fun recoveryGuard(contract: EngineSafetyContract, plan: WritePlan): ApplyGuardDecision.Blocked? {
    val recovery = plan.recoveryPoint
    val rollsBack = contract.rollsBack(plan.normalizedStatement)
    return when {
        recovery.kind !in contract.recoveryKinds ->
            ApplyGuardDecision.Blocked(
                "recovery_kind_mismatch",
                "${contract.engine} recovers through ${contract.recoveryKinds.sorted().joinToString()}; " +
                    "plan names ${recovery.kind}",
            )

        recovery.supportsTransactionalRollback && !rollsBack ->
            ApplyGuardDecision.Blocked(
                "recovery_overclaims_rollback",
                "${contract.engine} cannot undo ${plan.engineClassification} transactionally; " +
                    "the recovery point claims it can",
            )

        !recovery.supportsTransactionalRollback && rollsBack ->
            ApplyGuardDecision.Blocked(
                "missing_tx_recovery",
                "${contract.engine} runs ${plan.engineClassification} in a transaction; state it in the recovery point",
            )

        plan.dryRunEvidence.rollbackVerified && !rollsBack ->
            ApplyGuardDecision.Blocked(
                "dry_run_overclaims_rollback",
                "Dry run claims a verified rollback that ${contract.engine} cannot perform for this statement",
            )

        else -> null
    }
}

private val TRANSACTION_CONTROL =
    setOf("begin", "start", "commit", "end", "rollback", "abort", "savepoint", "release")

private val SQLITE_DML_VERBS = setOf("insert", "update", "delete", "replace")

/**
 * The write verb a statement performs: its first word, the verb inside a `WITH` data-modifying CTE, or the statement
 * an `EXPLAIN ANALYZE` executes.
 */
private fun writeVerb(tokens: List<String>, verbs: Set<String>): String? {
    val first = tokens.firstOrNull() ?: return null
    val executesInner = first == "with" || (first == "explain" && "analyze" in tokens)
    return when {
        first in verbs -> first
        executesInner -> tokens.firstOrNull { it in verbs }
        else -> null
    }
}

private val CYPHER_DATA = Regex("""'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*"|//[^\n]*""")

/** Lower-case words outside string literals and comments; Cypher strings and `//` comments are data too. */
internal fun statementWords(statement: String, cypher: Boolean = false): List<String> =
    SqlScanner(cypherAsSql(statement, cypher)).scan().mapNotNull { (it as? SqlToken.Word)?.text }

private fun statementCount(statement: String, engine: StoreEngine): Int {
    var count = 0
    var pending = false
    SqlScanner(cypherAsSql(statement, engine == StoreEngine.Memgraph)).scan().forEach { token ->
        when {
            token == SqlToken.SEMICOLON -> {
                if (pending) count++
                pending = false
            }
            token is SqlToken.Word || token is SqlToken.Literal || token is SqlToken.Body -> pending = true
        }
    }
    return count + if (pending) 1 else 0
}

/** Cypher arrows such as `-->` are not SQL comments, so hyphens go once strings and `//` comments are data. */
private fun cypherAsSql(statement: String, cypher: Boolean): String =
    if (!cypher) {
        statement
    } else {
        CYPHER_DATA.replace(statement) { if (it.value.startsWith("//")) " " else " '' " }.replace('-', ' ')
    }
