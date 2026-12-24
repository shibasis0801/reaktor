package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.cloud.database.ComparisonBasis
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationLedgerKind
import dev.shibasis.reaktor.cloud.database.MigrationState
import kotlinx.serialization.Serializable

/** What became of a gated migration apply run. */
@Serializable
enum class MigrationApplyState {
    /** Every planned step committed and matched reconciliation. */
    Applied,

    /** Earlier steps committed before a later step rolled back or was not applied; remaining steps were skipped. */
    Partial,

    /** No step committed; the run failed or rolled back before changing the target. */
    Failed,

    /** A step ended with an unknown outcome or contradicted post-apply ledger reconciliation. */
    OutcomeUnknown,

    /** Refused by the gate before any credential was loaded or statement dispatched. */
    Refused,
}

/** One planned migration step's outcome and post-apply ledger confirmation. */
@Serializable
data class MigrationStepReceipt(
    val version: String,
    val name: String,
    val sqlDigest: String,
    val statementClass: StatementClass,
    val transactional: Boolean,
    val admissionDigest: String? = null,
    val outcome: WriteOutcome? = null,
    val skipped: Boolean = false,
    val ledgerRecorded: Boolean = false,
) {
    internal fun canonical(): String =
        listOf(
            version,
            name,
            sqlDigest,
            statementClass.name,
            transactional.toString(),
            admissionDigest ?: "-",
            outcome?.let(WriteOutcomes::headline) ?: "-",
            skipped.toString(),
            ledgerRecorded.toString(),
        ).joinToString("|") { "${it.length}:$it" }
}

/** Comparison between what migration apply ran and what the target's migration ledger holds afterward. */
@Serializable
data class MigrationReconciliation(
    val ledger: MigrationLedgerKind,
    val basis: ComparisonBasis,
    val beforeLedgerDigest: String,
    val afterLedgerDigest: String? = null,
    val recordedVersions: List<String> = emptyList(),
    val missingVersions: List<String> = emptyList(),
    val driftedVersions: List<String> = emptyList(),
    val reconciled: Boolean = false,
    val detail: String,
) {
    internal fun canonical(): String =
        listOf(
            ledger.name,
            basis.name,
            beforeLedgerDigest,
            afterLedgerDigest ?: "-",
            recordedVersions.joinToString(","),
            missingVersions.joinToString(","),
            driftedVersions.joinToString(","),
            reconciled.toString(),
            detail,
        ).joinToString("|") { "${it.length}:$it" }
}

/**
 * Tamper-evident receipt of one gated migration apply run: binds engine, target, planner and applier identities,
 * policy, environment, plan digest, expiry, drift/reconciliation, recovery fallback, every step outcome, and receipt
 * id under one SHA-256 binding digest.
 */
@Serializable
data class MigrationApplyReceipt(
    val version: Int = VERSION,
    val receiptId: String,
    val planDigest: String,
    val engine: StoreEngine,
    val target: WriteTarget,
    val plannerIdentity: WriteIdentity,
    val applierIdentity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val ledger: MigrationLedgerKind,
    val basis: ComparisonBasis,
    val fallback: RecoveryPoint,
    val planExpiresAtEpochMillis: Long,
    val appliedAtEpochMillis: Long,
    val finishedAtEpochMillis: Long,
    val state: MigrationApplyState,
    val refusalCode: String? = null,
    val summary: String,
    val steps: List<MigrationStepReceipt>,
    val reconciliation: MigrationReconciliation? = null,
    val receiptDigest: String = "",
) {
    fun computeReceiptDigest(): String = PlanSha256.digestHex(canonical().encodeToByteArray())

    fun verifyIntegrity(): Boolean =
        version == VERSION && receiptDigest.isNotBlank() && receiptDigest == computeReceiptDigest()

    private fun canonical(): String {
        val header =
            listOf(
                "v" to version.toString(),
                "receipt" to receiptId,
                "plan" to planDigest,
                "engine" to engine.name,
                "target" to "${target.id}/${target.connectionDigest}/${target.sharesProduction}",
                "planner" to "${plannerIdentity.principal}/${plannerIdentity.kind.name}/${plannerIdentity.caller}",
                "applier" to "${applierIdentity.principal}/${applierIdentity.kind.name}/${applierIdentity.caller}",
                "policy" to "${policy.name}/${policy.effect}/${policy.presenceVerified}/${policy.plan}",
                "environment" to "${environment.name}/$environmentName",
                "ledger" to "${ledger.name}/${basis.name}",
                "fallback" to "${fallback.kind}/${fallback.reference}/${fallback.supportsTransactionalRollback}",
                "window" to "$planExpiresAtEpochMillis/$appliedAtEpochMillis/$finishedAtEpochMillis",
                "state" to "${state.name}/${refusalCode ?: "-"}",
                "summary" to summary,
                "reconcile" to (reconciliation?.canonical() ?: "-"),
            )
        val lines = header + steps.map { "step" to it.canonical() }
        return lines.joinToString("\n") { (label, value) -> "$label=${value.length}:$value" }
    }

    companion object {
        const val VERSION: Int = 1
    }
}

/** Everything the migration apply gate checks before any credential is read or statement dispatched. */
data class MigrationApplyRequest(
    val plan: MigrationPlan,
    val engine: StoreEngine,
    val target: WriteTarget,
    val identity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val migrations: MigrationSet,
    val receiptId: String,
)

/** One planned migration paired with its verified, sealed per-step [WriteAdmission]. */
data class AdmittedMigrationStep(
    val step: DryRunStep,
    val migration: DeclaredMigration,
    val admission: WriteAdmission,
)

sealed interface MigrationApplyGateDecision {
    data class Admitted(
        val plan: MigrationPlan,
        val steps: List<AdmittedMigrationStep>,
    ) : MigrationApplyGateDecision

    data class Refused(val code: String, val detail: String) : MigrationApplyGateDecision
}

/**
 * Red-list aware migration apply gate. Re-verifies every binding—engine, target, identity, policy, environment,
 * digest, expiry, ledger/file drift, recovery fallback, and receipt—and admits each step individually through
 * [WriteAdmissions]. Unsupported or drifted combinations refuse execution before credentials or dispatch.
 */
object MigrationApplyGate {
    fun admit(request: MigrationApplyRequest, nowMillis: Long): MigrationApplyGateDecision {
        bindingRefusal(request)?.let { return it }
        policyRefusal(request)?.let { return it }
        planRefusal(request, nowMillis)?.let { return it }
        diffRefusal(request)?.let { return it }
        fallbackRefusal(request)?.let { return it }
        return admitSteps(request, nowMillis)
    }

    private fun bindingRefusal(request: MigrationApplyRequest): MigrationApplyGateDecision.Refused? {
        val d1 = request.engine == StoreEngine.D1
        val badLedger = d1 != (request.migrations.ledger == MigrationLedgerKind.D1) ||
            request.migrations.ledger != request.plan.ledger
        return when {
            request.engine !in MigrationPlans.plannableEngines ->
                refused("no_migration_ledger", "${request.engine} keeps no migration ledger Reaktor applies against")
            request.engine != request.plan.engine ->
                refused("engine_drift", "Planned for ${request.plan.engine}, applied to ${request.engine}")
            badLedger -> refused("ledger_mismatch", "Apply ledger ${request.migrations.ledger} differs from plan")
            request.environmentName.isBlank() -> refused("unnamed_environment", "Apply must name its environment")
            request.receiptId.isBlank() -> refused("missing_receipt", "Apply must record its outcome under a receipt")
            request.target.sharesProduction && request.environment != WriteEnvironment.Production ->
                refused("shared_production", "${request.target.id} also serves production; apply as production")
            request.target != request.plan.target ->
                refused("target_drift", "${request.target.id} does not match the planned target binding")
            request.environment != request.plan.environment ||
                request.environmentName != request.plan.environmentName ->
                refused("environment_drift", "Apply environment differs from planned ${request.plan.environmentName}")
            request.plan.steps.isEmpty() -> refused("nothing_pending", "The migration plan has no pending steps")
            else -> null
        }
    }

    private fun policyRefusal(request: MigrationApplyRequest): MigrationApplyGateDecision.Refused? {
        val production = request.environment == WriteEnvironment.Production || request.target.sharesProduction
        return when {
            production && !request.policy.presenceVerified ->
                refused("production_presence", "Production migrations require a verified human presence proof")
            request.policy.name != request.plan.policy.name ->
                refused("policy_drift", "Apply policy ${request.policy.name} differs from ${request.plan.policy.name}")
            else -> null
        }
    }

    private fun planRefusal(request: MigrationApplyRequest, nowMillis: Long): MigrationApplyGateDecision.Refused? {
        val verdict = request.plan.verify(
            engine = request.engine,
            connectionDigest = request.target.connectionDigest,
            declared = request.migrations.declared,
            applied = request.migrations.applied,
            nowMillis = nowMillis,
        )
        return (verdict as? PlanVerification.Rejected)?.let { refused(it.code, it.detail) }
    }

    private fun diffRefusal(request: MigrationApplyRequest): MigrationApplyGateDecision.Refused? {
        val diff = MigrationDiffs.compare(
            request.migrations.ledger,
            request.migrations.declared,
            request.migrations.applied,
        )
        return when {
            diff.drift.any { it.state != MigrationState.OutOfOrder } ->
                refused("ledger_drift", "Resolve ledger drift before applying migrations")
            diff.drift.any { it.state == MigrationState.OutOfOrder } ->
                refused("out_of_order", "Pending migrations include an out-of-order version")
            diff.pending.isEmpty() -> refused("nothing_pending", "No pending migrations remain to apply")
            else -> null
        }
    }

    private fun fallbackRefusal(request: MigrationApplyRequest): MigrationApplyGateDecision.Refused? {
        val rollsBack = EngineSafetyRegistry.forEngine(request.engine).supportsTransactionalRollback
        val allTransactional = rollsBack && request.plan.steps.all { it.transactional }
        val fallback = request.plan.fallback
        return when {
            fallback.supportsTransactionalRollback && !allTransactional ->
                refused("recovery_mismatch", "A step cannot roll back, but the plan fallback claims it can")
            request.engine == StoreEngine.D1 && fallback.kind != WriteAdmissions.D1_BOOKMARK ->
                refused("missing_d1_bookmark", "D1 migrations recover through a Time Travel bookmark")
            else -> null
        }
    }

    private fun admitSteps(request: MigrationApplyRequest, nowMillis: Long): MigrationApplyGateDecision {
        val files = request.migrations.declared.associateBy { it.version }
        val ttl = (request.plan.expiresAtEpochMillis - nowMillis).coerceIn(1L, WriteAdmission.MAX_TTL_MILLIS)
        val admitted = mutableListOf<AdmittedMigrationStep>()
        for (step in request.plan.steps) {
            when (val result = admitSingleStep(request, step, files[step.version], ttl, nowMillis)) {
                is MigrationApplyGateDecision.Refused -> return result
                is MigrationApplyGateDecision.Admitted -> admitted += result.steps
            }
        }
        return MigrationApplyGateDecision.Admitted(request.plan, admitted)
    }

    private fun admitSingleStep(
        request: MigrationApplyRequest,
        step: DryRunStep,
        migration: DeclaredMigration?,
        ttl: Long,
        nowMillis: Long,
    ): MigrationApplyGateDecision {
        if (migration == null) return refused("migration_drift", "Planned migration ${step.version} is missing")
        val rehearsed = MigrationDryRun.rehearse(request.engine, migration)
        if (rehearsed is Rehearsal.Refused) return refused(rehearsed.code, rehearsed.detail)
        if ((rehearsed as Rehearsal.Ready).step != step) {
            return refused("step_drift", "Migration ${step.version} changed classification")
        }
        val stepRequest = WriteAdmissionRequest(
            engine = request.engine,
            target = request.target,
            identity = request.identity,
            policy = request.policy,
            environment = request.environment,
            environmentName = request.environmentName,
            statement = migration.sql,
            receipt = "${request.receiptId}:${step.version}",
            recovery = stepRecovery(request.engine, step, request.plan.fallback, nowMillis),
            ttlMillis = ttl,
        )
        return when (val decision = WriteAdmissions.admit(stepRequest, nowMillis)) {
            is WriteAdmissionDecision.Admitted ->
                MigrationApplyGateDecision.Admitted(
                    request.plan,
                    listOf(AdmittedMigrationStep(step, migration, decision.admission)),
                )
            is WriteAdmissionDecision.Refused -> refused(decision.code, decision.detail)
        }
    }

    private fun stepRecovery(
        engine: StoreEngine,
        step: DryRunStep,
        fallback: RecoveryPoint,
        nowMillis: Long,
    ): RecoveryPoint =
        if (step.transactional && !fallback.supportsTransactionalRollback) {
            WriteAdmissions.recoveryFor(engine, nowMillis)
        } else {
            fallback
        }

    private fun refused(code: String, detail: String) = MigrationApplyGateDecision.Refused(code, detail)
}
