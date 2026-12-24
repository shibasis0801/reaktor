package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.cloud.database.AppliedMigration
import dev.shibasis.reaktor.cloud.database.ComparisonBasis
import dev.shibasis.reaktor.cloud.database.DeclaredMigration
import dev.shibasis.reaktor.cloud.database.MigrationDiffs
import dev.shibasis.reaktor.cloud.database.MigrationState

/**
 * Append-only ledger of tamper-evident [MigrationApplyReceipt] records. Verifies receipt integrity on every append
 * and rejects conflicting duplicate ids so applied, partial, unknown-outcome, and refused migration runs stay audited.
 */
interface MigrationReceiptLedger {
    fun append(receipt: MigrationApplyReceipt): MigrationApplyReceipt

    fun find(receiptId: String): MigrationApplyReceipt?

    fun forPlan(planDigest: String): List<MigrationApplyReceipt>

    fun all(
        targetId: String? = null,
        environment: WriteEnvironment? = null,
    ): List<MigrationApplyReceipt>

    fun latest(targetId: String): MigrationApplyReceipt? = all(targetId = targetId).firstOrNull()
}

/** Multiplatform in-memory [MigrationReceiptLedger] for deterministic testing and ephemeral hosts. */
class InMemoryMigrationReceiptLedger : MigrationReceiptLedger {
    private val records = LinkedHashMap<String, MigrationApplyReceipt>()

    override fun append(receipt: MigrationApplyReceipt): MigrationApplyReceipt {
        require(receipt.verifyIntegrity()) {
            "Migration apply receipt ${receipt.receiptId} failed SHA-256 integrity verification"
        }
        val existing = records[receipt.receiptId]
        if (existing != null) {
            require(existing == receipt) {
                "Conflicting receipt already recorded for id ${receipt.receiptId}"
            }
            return existing
        }
        records[receipt.receiptId] = receipt
        return receipt
    }

    override fun find(receiptId: String): MigrationApplyReceipt? = records[receiptId]

    override fun forPlan(planDigest: String): List<MigrationApplyReceipt> =
        records.values
            .filter { it.planDigest == planDigest }
            .sortedByDescending { it.appliedAtEpochMillis }

    override fun all(
        targetId: String?,
        environment: WriteEnvironment?,
    ): List<MigrationApplyReceipt> =
        records.values
            .filter {
                (targetId == null || it.target.id == targetId) &&
                    (environment == null || it.environment == environment)
            }
            .sortedByDescending { it.appliedAtEpochMillis }
}

/** Reconciles applied steps against a post-apply ledger snapshot without fabricating certainty. */
object MigrationReconciler {
    fun reconcile(
        plan: MigrationPlan,
        declared: List<DeclaredMigration>,
        steps: List<MigrationStepReceipt>,
        afterApplied: List<AppliedMigration>?,
        readFailure: String? = null,
    ): Pair<List<MigrationStepReceipt>, MigrationReconciliation> {
        if (afterApplied == null) return unread(plan, steps, readFailure)
        val diff = MigrationDiffs.compare(plan.ledger, declared, afterApplied)
        val appliedOk = diff.entries.filter { it.state == MigrationState.Applied }.map { it.version }.toSet()
        val drifted = diff.drift.map { it.version }
        val updated = steps.map { it.copy(ledgerRecorded = it.version in appliedOk) }
        val recorded = plan.steps.map { it.version }.filter { it in appliedOk }
        val expected = updated.filter {
            it.outcome is WriteOutcome.Committed || it.outcome is WriteOutcome.OutcomeUnknown
        }
        val missing = expected.map { it.version }.filter { it !in appliedOk }
        val unknown = updated.filter { it.outcome is WriteOutcome.OutcomeUnknown }.map { it.version }
        val clean = drifted.isEmpty() && missing.isEmpty() && unknown.isEmpty()
        return updated to MigrationReconciliation(
            ledger = plan.ledger,
            basis = diff.basis,
            beforeLedgerDigest = plan.ledgerDigest,
            afterLedgerDigest = MigrationDiffs.ledgerDigest(afterApplied),
            recordedVersions = recorded,
            missingVersions = missing,
            driftedVersions = drifted,
            reconciled = clean,
            detail = summarize(plan, recorded, missing, drifted, unknown, diff.basis),
        )
    }

    private fun unread(
        plan: MigrationPlan,
        steps: List<MigrationStepReceipt>,
        readFailure: String?,
    ): Pair<List<MigrationStepReceipt>, MigrationReconciliation> {
        val detail =
            readFailure?.let { "Post-apply ledger read failed: $it; verify target ledger before retrying" }
                ?: "Post-apply ledger was not read; reconcile against the target ledger before retrying"
        return steps to MigrationReconciliation(
            ledger = plan.ledger,
            basis = plan.basis,
            beforeLedgerDigest = plan.ledgerDigest,
            afterLedgerDigest = null,
            reconciled = false,
            detail = detail,
        )
    }

    private fun summarize(
        plan: MigrationPlan,
        recorded: List<String>,
        missing: List<String>,
        drifted: List<String>,
        unknown: List<String>,
        basis: ComparisonBasis,
    ): String =
        when {
            unknown.isNotEmpty() -> {
                val present = unknown.filter { it in recorded }
                val absent = unknown.filter { it !in recorded }
                listOfNotNull(
                    "Outcome unknown on ${unknown.joinToString()}",
                    present.takeIf { it.isNotEmpty() }?.let { "ledger shows ${it.joinToString()}" },
                    absent.takeIf { it.isNotEmpty() }?.let { "absent from ledger: ${it.joinToString()}" },
                    "inspect target before retrying",
                ).joinToString(" · ")
            }
            drifted.isNotEmpty() -> "Ledger drift after apply: ${drifted.joinToString()}"
            missing.isNotEmpty() -> "Committed step(s) missing from ${plan.ledger.name}: ${missing.joinToString()}"
            recorded.size == plan.steps.size ->
                "Reconciled (${basis.name.lowercase()}): ${recorded.size}/${plan.steps.size} in ${plan.ledger.name}"
            else -> "Reconciled partial apply: ${recorded.size}/${plan.steps.size} in ${plan.ledger.name}"
        }
}

/** Builds and seals [MigrationApplyReceipt] values from refused or executed runs. */
object MigrationApplyReceipts {
    fun refused(
        request: MigrationApplyRequest,
        code: String,
        detail: String,
        nowMillis: Long,
    ): MigrationApplyReceipt =
        seal(
            MigrationApplyReceipt(
                receiptId = request.receiptId,
                planDigest = request.plan.bindingDigest,
                engine = request.engine,
                target = request.target,
                plannerIdentity = request.plan.identity,
                applierIdentity = request.identity,
                policy = request.policy,
                environment = request.environment,
                environmentName = request.environmentName,
                ledger = request.plan.ledger,
                basis = request.plan.basis,
                fallback = request.plan.fallback,
                planExpiresAtEpochMillis = request.plan.expiresAtEpochMillis,
                appliedAtEpochMillis = nowMillis,
                finishedAtEpochMillis = nowMillis,
                state = MigrationApplyState.Refused,
                refusalCode = code,
                summary = "Refused ($code): $detail",
                steps = emptyList(),
                reconciliation = null,
            ),
        )

    fun settle(
        request: MigrationApplyRequest,
        steps: List<MigrationStepReceipt>,
        reconciliation: MigrationReconciliation?,
        startedAtMillis: Long,
        finishedAtMillis: Long,
    ): MigrationApplyReceipt {
        val state = resolveState(steps, reconciliation)
        return seal(
            MigrationApplyReceipt(
                receiptId = request.receiptId,
                planDigest = request.plan.bindingDigest,
                engine = request.engine,
                target = request.target,
                plannerIdentity = request.plan.identity,
                applierIdentity = request.identity,
                policy = request.policy,
                environment = request.environment,
                environmentName = request.environmentName,
                ledger = request.plan.ledger,
                basis = reconciliation?.basis ?: request.plan.basis,
                fallback = request.plan.fallback,
                planExpiresAtEpochMillis = request.plan.expiresAtEpochMillis,
                appliedAtEpochMillis = startedAtMillis,
                finishedAtEpochMillis = finishedAtMillis,
                state = state,
                summary = formatSummary(state, steps, reconciliation, request.plan.fallback),
                steps = steps,
                reconciliation = reconciliation,
            ),
        )
    }

    private fun resolveState(
        steps: List<MigrationStepReceipt>,
        reconciliation: MigrationReconciliation?,
    ): MigrationApplyState {
        val anyUnknown = steps.any { it.outcome is WriteOutcome.OutcomeUnknown }
        val committed = steps.count { it.outcome is WriteOutcome.Committed }
        val allCommitted = steps.isNotEmpty() && committed == steps.size
        val ledgerContradicts = reconciliation?.afterLedgerDigest != null &&
            (reconciliation.driftedVersions.isNotEmpty() || reconciliation.missingVersions.isNotEmpty())
        return when {
            anyUnknown -> MigrationApplyState.OutcomeUnknown
            allCommitted && ledgerContradicts -> MigrationApplyState.OutcomeUnknown
            allCommitted -> MigrationApplyState.Applied
            committed > 0 -> MigrationApplyState.Partial
            else -> MigrationApplyState.Failed
        }
    }

    private fun formatSummary(
        state: MigrationApplyState,
        steps: List<MigrationStepReceipt>,
        reconciliation: MigrationReconciliation?,
        fallback: RecoveryPoint,
    ): String {
        val committed = steps.count { it.outcome is WriteOutcome.Committed }
        val stopped = steps.firstOrNull { it.outcome != null && it.outcome !is WriteOutcome.Committed }
        val head = when (state) {
            MigrationApplyState.Applied -> "Applied $committed of ${steps.size} migration(s)"
            MigrationApplyState.Partial ->
                "Partial apply ($committed of ${steps.size} committed); stopped at ${stopped?.version ?: "?"}"
            MigrationApplyState.Failed ->
                "Migration apply failed at ${stopped?.version ?: "?"}: " +
                    (stopped?.outcome?.let(WriteOutcomes::line) ?: "not applied")
            MigrationApplyState.OutcomeUnknown ->
                "Outcome unknown at ${stopped?.version ?: "reconciliation"} · " +
                    "read target before retrying; recovery ${fallback.kind} ${fallback.reference}"
            MigrationApplyState.Refused -> "Refused"
        }
        return listOfNotNull(head, reconciliation?.detail).joinToString(" · ")
    }

    private fun seal(draft: MigrationApplyReceipt): MigrationApplyReceipt =
        draft.copy(receiptDigest = draft.computeReceiptDigest())
}
