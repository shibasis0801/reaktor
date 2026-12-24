package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.ComparisonBasis
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationComparison
import dev.shibasis.reaktor.cloud.database.MigrationDiff
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import dev.shibasis.reaktor.cloud.database.MigrationState
import kotlinx.serialization.Serializable

/**
 * A dry-run migration plan: the exact ordered steps apply would run against one target, the ledger state they were
 * compared with and how exactly, the declared fallback if a step fails, and who planned it under which policy, sealed
 * under one SHA-256 binding with a hard expiry. Nothing in it has executed. Apply re-verifies it against the target,
 * the ledger and the repository right before running and refuses anything that drifted. Each step is still admitted
 * as a write of its own, so a plan never stands in for the presence proof a production write needs.
 */
@Serializable
data class MigrationPlan(
    val version: Int = VERSION,
    val engine: StoreEngine,
    val target: WriteTarget,
    val identity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val ledger: MigrationLedgerKind,
    val basis: ComparisonBasis,
    val ledgerDigest: String,
    val steps: List<DryRunStep>,
    val fallback: RecoveryPoint,
    val receipt: String,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val bindingDigest: String = "",
) {
    fun computeBindingDigest(): String = PlanSha256.digestHex(canonical().encodeToByteArray())

    /** Checks this plan against the engine, connection, repository and ledger an apply is about to use. */
    fun verify(
        engine: StoreEngine,
        connectionDigest: String,
        declared: List<DeclaredMigration>,
        applied: List<AppliedMigration>,
        nowMillis: Long,
    ): PlanVerification =
        windowRejection(nowMillis)
            ?: integrityRejection()
            ?: targetRejection(engine, connectionDigest)
            ?: driftRejection(declared, applied)
            ?: PlanVerification.Valid

    private fun windowRejection(nowMillis: Long): PlanVerification.Rejected? {
        val lifetime = expiresAtEpochMillis - issuedAtEpochMillis
        return when {
            version != VERSION -> rejected("unsupported_version", "Expected migration plan v$VERSION, got v$version")
            lifetime !in 1L..MAX_TTL_MILLIS -> rejected("invalid_expiry_window", "A plan lives at most 15 minutes")
            nowMillis < issuedAtEpochMillis -> rejected("not_yet_valid", "The plan was issued in the future")
            nowMillis > expiresAtEpochMillis -> rejected("plan_expired", "The plan expired; plan again")
            else -> null
        }
    }

    private fun integrityRejection(): PlanVerification.Rejected? =
        if (bindingDigest == computeBindingDigest()) {
            null
        } else {
            rejected("digest_drift", "The plan no longer matches its SHA-256 binding")
        }

    private fun targetRejection(engine: StoreEngine, connectionDigest: String): PlanVerification.Rejected? =
        when {
            engine != this.engine -> rejected("engine_drift", "Planned for ${this.engine}, applied to $engine")
            connectionDigest != target.connectionDigest -> rejected("target_drift", "${target.id} resolved elsewhere")
            else -> null
        }

    private fun driftRejection(
        declared: List<DeclaredMigration>,
        applied: List<AppliedMigration>,
    ): PlanVerification.Rejected? {
        val files = declared.associateBy { it.version }
        val rewritten = steps.firstOrNull { step -> files[step.version]?.let { it.digest == step.sqlDigest } != true }
        return when {
            MigrationDiffs.ledgerDigest(applied) != ledgerDigest ->
                rejected("ledger_drift", "The ledger changed after the plan was made; plan again")

            files.size != declared.size -> rejected("migration_drift", "Two migrations now share a version")

            rewritten != null ->
                rejected("migration_drift", "Migration ${rewritten.version} changed after the plan was made")

            MigrationDiffs.compare(ledger, declared, applied).pending.map { it.version } != steps.map { it.version } ->
                rejected("migration_drift", "The repository's pending migrations changed after the plan was made")

            else -> null
        }
    }

    private fun canonical(): String {
        val fields =
            listOf(
                "v" to version.toString(),
                "engine" to engine.name,
                "target" to target.id,
                "connection" to target.connectionDigest,
                "shares" to target.sharesProduction.toString(),
                "principal" to identity.principal,
                "kind" to identity.kind.name,
                "caller" to identity.caller,
                "policy" to "${policy.name}/${policy.effect}/${policy.presenceVerified}/${policy.plan}",
                "environment" to "${environment.name}/$environmentName",
                "ledger" to "${ledger.name}/${basis.name}/$ledgerDigest",
                "fallback" to "${fallback.kind}/${fallback.reference}/${fallback.supportsTransactionalRollback}",
                "receipt" to receipt,
                "window" to "$issuedAtEpochMillis/$expiresAtEpochMillis",
            )
        val lines = fields + steps.map { "step" to it.canonical() }
        return lines.joinToString("\n") { (label, value) -> "$label=${value.length}:$value" }
    }

    companion object {
        const val VERSION: Int = 1
        const val MAX_TTL_MILLIS: Long = 15L * 60L * 1000L

        private fun rejected(code: String, detail: String) = PlanVerification.Rejected(code, detail)
    }
}

/** The repository's migrations for one ledger, the rows that ledger holds, and the fallback the caller declares. */
data class MigrationSet(
    val ledger: MigrationLedgerKind,
    val declared: List<DeclaredMigration>,
    val applied: List<AppliedMigration>,
    val fallback: RecoveryPoint? = null,
)

/** Everything a planner knows about one migration run before deciding whether the combination is supported. */
data class MigrationPlanRequest(
    val engine: StoreEngine,
    val target: WriteTarget,
    val identity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val migrations: MigrationSet,
    val receipt: String,
    val ttlMillis: Long = MigrationPlan.MAX_TTL_MILLIS,
)

sealed interface MigrationPlanDecision {
    data class Planned(val plan: MigrationPlan, val diff: MigrationDiff) : MigrationPlanDecision

    /** [diff] is present once the comparison ran, so a refused plan still shows where the ledger stands. */
    data class Refused(val code: String, val detail: String, val diff: MigrationDiff? = null) : MigrationPlanDecision
}

/**
 * Plans migrations against a ledger. Combinations the platform cannot apply or recover truthfully are refused: an
 * engine without a ledger Reaktor reads, a ledger that drifted from the repository, migrations older than one already
 * applied, a migration that runs its own transaction or sets session state, a step outside a transaction without a
 * declared fallback, a recovery claim the engine cannot honour, and a production connection planned under another name.
 */
object MigrationPlans {
    val plannableEngines: Set<StoreEngine> = setOf(StoreEngine.Postgres, StoreEngine.D1)

    private const val LISTED = 3

    fun plan(request: MigrationPlanRequest, nowMillis: Long): MigrationPlanDecision {
        shapeRefusal(request)?.let { return it }
        val migrations = request.migrations
        val diff = MigrationDiffs.compare(migrations.ledger, migrations.declared, migrations.applied)
        diffRefusal(diff)?.let { return it }
        val files = migrations.declared.associateBy { it.version }
        val rehearsals = diff.pending.map { MigrationDryRun.rehearse(request.engine, files.getValue(it.version)) }
        val refusal = rehearsals.filterIsInstance<Rehearsal.Refused>().firstOrNull()
        if (refusal != null) return refused(refusal.code, refusal.detail, diff)
        val steps = rehearsals.map { (it as Rehearsal.Ready).step }
        val fallback =
            migrations.fallback ?: defaultFallback(request.engine, steps, nowMillis)
                ?: return refused(
                    "undeclared_fallback",
                    "A step runs outside a transaction; declare the backup or point-in-time recovery a failure needs",
                    diff,
                )
        fallbackRefusal(request.engine, steps, fallback, diff)?.let { return it }
        return MigrationPlanDecision.Planned(seal(request, diff, steps, fallback, nowMillis), diff)
    }

    private fun shapeRefusal(request: MigrationPlanRequest): MigrationPlanDecision.Refused? {
        val d1 = request.engine == StoreEngine.D1
        val versions = request.migrations.declared.map { it.version }
        return when {
            request.engine !in plannableEngines ->
                refused("no_migration_ledger", "${request.engine} keeps no migration ledger Reaktor plans against")

            d1 != (request.migrations.ledger == MigrationLedgerKind.D1) ->
                refused("ledger_mismatch", "D1 keeps its own ledger; PostgreSQL keeps the others")

            request.environmentName.isBlank() -> refused("unnamed_environment", "A plan names its environment")

            request.receipt.isBlank() -> refused("missing_receipt", "A plan records its apply under a receipt")

            request.ttlMillis !in 1L..MigrationPlan.MAX_TTL_MILLIS -> refused("invalid_ttl", "Plan for 1 ms to 15 min")

            versions.distinct().size != versions.size -> refused("duplicate_version", "Two migrations share a version")

            request.target.sharesProduction && request.environment != WriteEnvironment.Production ->
                refused("shared_production", "${request.target.id} also serves production; plan a production run")

            else -> null
        }
    }

    private fun diffRefusal(diff: MigrationDiff): MigrationPlanDecision.Refused? {
        val drift = diff.drift.filter { it.state != MigrationState.OutOfOrder }
        val late = diff.drift.filter { it.state == MigrationState.OutOfOrder }
        return when {
            drift.isNotEmpty() -> refused("ledger_drift", "Resolve the ledger first: ${describe(drift)}", diff)
            late.isNotEmpty() -> refused("out_of_order", "Older than an applied migration: ${describe(late)}", diff)
            diff.pending.isEmpty() -> refused("nothing_pending", "The ledger has every declared migration", diff)
            else -> null
        }
    }

    private fun describe(entries: List<MigrationComparison>): String =
        entries.take(LISTED).joinToString("; ") { "${it.version} ${it.state.name.lowercase()}" } +
            if (entries.size > LISTED) "; and ${entries.size - LISTED} more" else ""

    private fun defaultFallback(engine: StoreEngine, steps: List<DryRunStep>, nowMillis: Long): RecoveryPoint? =
        when {
            engine == StoreEngine.D1 -> WriteAdmissions.recoveryFor(engine, nowMillis)

            steps.all { it.transactional } ->
                RecoveryPoint(
                    kind = WriteAdmissions.TRANSACTION_RECOVERY,
                    reference = "per-migration",
                    supportsTransactionalRollback = true,
                    notes = "Each migration runs in its own transaction: a failing one rolls back alone, and the " +
                        "ones before it stay applied and recorded",
                )

            else -> null
        }

    private fun fallbackRefusal(
        engine: StoreEngine,
        steps: List<DryRunStep>,
        fallback: RecoveryPoint,
        diff: MigrationDiff,
    ): MigrationPlanDecision.Refused? {
        val rollsBack = EngineSafetyRegistry.forEngine(engine).supportsTransactionalRollback
        val transactional = rollsBack && steps.all { it.transactional }
        return when {
            fallback.supportsTransactionalRollback && !transactional ->
                refused("recovery_mismatch", "A step cannot roll back, but the declared fallback claims it can", diff)

            engine == StoreEngine.D1 && fallback.kind != WriteAdmissions.D1_BOOKMARK ->
                refused("missing_d1_bookmark", "D1 migrations recover through a Time Travel bookmark", diff)

            else -> null
        }
    }

    private fun seal(
        request: MigrationPlanRequest,
        diff: MigrationDiff,
        steps: List<DryRunStep>,
        fallback: RecoveryPoint,
        nowMillis: Long,
    ): MigrationPlan {
        val draft =
            MigrationPlan(
                engine = request.engine,
                target = request.target,
                identity = request.identity,
                policy = request.policy,
                environment = request.environment,
                environmentName = request.environmentName,
                ledger = request.migrations.ledger,
                basis = diff.basis,
                ledgerDigest = MigrationDiffs.ledgerDigest(request.migrations.applied),
                steps = steps,
                fallback = fallback,
                receipt = request.receipt,
                issuedAtEpochMillis = nowMillis,
                expiresAtEpochMillis = nowMillis + request.ttlMillis,
            )
        return draft.copy(bindingDigest = draft.computeBindingDigest())
    }

    private fun refused(code: String, detail: String, diff: MigrationDiff? = null) =
        MigrationPlanDecision.Refused(code, detail, diff)
}
