package dev.shibasis.reaktor.cloud.database.safety

/**
 * A write rehearsed on paper against one engine: how that engine classifies the statement, the lock it takes,
 * the lease it needs and whether a rejection rolls it back. Nothing runs. A [Ready] rehearsal seals only a plan
 * whose recovery point and dry-run evidence claim no more than the engine can undo.
 */
sealed interface EngineDryRun {
    data class Ready(
        val statement: String,
        val classified: ClassifiedStatement,
        val rollsBack: Boolean,
        val recoveryKinds: Set<String>,
    ) : EngineDryRun {
        val engine: StoreEngine get() = classified.engine

        fun seal(
            planId: String,
            targetStore: StoreRef,
            impact: ImpactEstimate,
            beforeImage: BeforeImageDigest,
            recovery: RecoveryPoint,
            explainDigest: String,
            summary: String,
            rollbackVerified: Boolean,
            nowMillis: Long,
            expiryMillis: Long = WritePlan.MAX_EXPIRY_MILLIS,
            branchScope: CopyOnWriteBranchScope? = null,
        ): WritePlan {
            require(targetStore.engine == engine) { "Target ${targetStore.capabilityPath} is not a $engine store" }
            require(recovery.kind in recoveryKinds) { "$engine recovers through ${recoveryKinds.sorted()}" }
            require(recovery.supportsTransactionalRollback == rollsBack) {
                "$engine ${if (rollsBack) "rolls back" else "cannot roll back"} ${classified.engineClassification}"
            }
            require(!rollbackVerified || rollsBack) { "$engine cannot verify a rollback it cannot perform" }
            require(impact.lockSeverity.ordinal >= classified.defaultLockSeverity.ordinal) {
                "$engine takes ${classified.defaultLockSeverity} for ${classified.engineClassification}"
            }
            return WritePlan.seal(
                planId = planId,
                engine = engine,
                targetStore = targetStore,
                normalizedStatement = statement,
                statementClass = classified.statementClass,
                engineClassification = classified.engineClassification,
                impactEstimate = impact,
                beforeImage = beforeImage,
                recoveryPoint = recovery,
                dryRunEvidence = DryRunEvidence(explainDigest, nowMillis, rollbackVerified, summary),
                createdAtEpochMillis = nowMillis,
                expiryMillis = expiryMillis,
                branchScope = branchScope,
            )
        }
    }

    data class Refused(val code: String, val detail: String) : EngineDryRun
}

object EngineDryRuns {
    fun rehearse(engine: StoreEngine, statement: String): EngineDryRun {
        statementShapeRefusal(engine, statement)?.let { return EngineDryRun.Refused(it.code, it.message) }
        if (engine == StoreEngine.Postgres) {
            SessionSettingGuard.violation(statement)?.let {
                return EngineDryRun.Refused("session_setting", "$it; use SET LOCAL, which ends with the transaction")
            }
        }
        val contract = EngineSafetyRegistry.forEngine(engine)
        val classified = contract.classify(statement)
        return when {
            classified.statementClass == StatementClass.ReadOnly ->
                EngineDryRun.Refused("read_only_statement", "A read needs no write plan")

            classified.engineClassification == D1SafetyContract.FORBIDDEN_ADMIN ->
                EngineDryRun.Refused(
                    "d1_forbidden_statement",
                    "D1 refuses ATTACH, DETACH, VACUUM and session PRAGMA statements",
                )

            else ->
                EngineDryRun.Ready(statement.trim(), classified, contract.rollsBack(statement), contract.recoveryKinds)
        }
    }
}

/** What one failed apply proves on its target, the facts that prove it, and the target's own next step. */
data class EngineFailureReport(
    val engine: StoreEngine,
    val target: String,
    val planId: String,
    val outcome: WriteOutcome,
    val evidence: List<String>,
    val line: String,
)

/**
 * Settles a planned write's failure the way [WriteOutcomes.settle] settles an admitted one, judged by this plan's
 * statement on this engine: a rejected concurrent index build or ClickHouse mutation is an unknown outcome, never
 * a rollback.
 */
object EngineFailureReports {
    fun settle(plan: WritePlan, failure: WriteFailure): WriteOutcome {
        val digest = plan.bindingDigest
        val transactional = plan.recoveryPoint.supportsTransactionalRollback &&
            EngineSafetyRegistry.forEngine(plan.engine).rollsBack(plan.normalizedStatement)
        val notDispatched = failure.phase != WritePhase.Dispatch || failure.evidence == FailureEvidence.NotDispatched
        val rejected = failure.evidence == FailureEvidence.ServerRejected
        return when {
            failure.phase == WritePhase.Acknowledged -> WriteOutcome.Committed(digest, failure.message)
            notDispatched -> WriteOutcome.NotApplied(digest, failure)
            rejected && transactional -> WriteOutcome.RolledBack(digest, failure)
            else -> WriteOutcome.OutcomeUnknown(digest, failure, plan.recoveryPoint)
        }
    }

    fun report(plan: WritePlan, failure: WriteFailure): EngineFailureReport {
        val outcome = settle(plan, failure)
        val evidence = listOfNotNull(
            "engine=${plan.engine.name}",
            "target=${plan.targetStore.capabilityPath}",
            "plan=${plan.planId}",
            "class=${plan.engineClassification}",
            "phase=${failure.phase.name}",
            "evidence=${failure.evidence.name}",
            failure.code?.let { "code=$it" },
            "recovery=${plan.recoveryPoint.kind}:${plan.recoveryPoint.reference}",
        )
        val step = EngineSafetyRegistry.forEngine(plan.engine).nextStep(plan, outcome)
        return EngineFailureReport(
            engine = plan.engine,
            target = plan.targetStore.capabilityPath,
            planId = plan.planId,
            outcome = outcome,
            evidence = evidence,
            line = WriteOutcomes.line(outcome) + " · " + step,
        )
    }
}
