package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class PromotionPolicy(
    val minObservations: Int = DEFAULT_MIN_OBSERVATIONS,
    val minSteps: Int = DEFAULT_MIN_STEPS,
    val requireAllExitZero: Boolean = true,
) {
    init {
        require(minObservations >= 2) { "minObservations must be at least 2" }
        require(minSteps >= 1) { "minSteps must be at least 1" }
    }

    companion object {
        const val DEFAULT_MIN_OBSERVATIONS: Int = 3
        const val DEFAULT_MIN_STEPS: Int = 2
    }
}

sealed interface PromotionDecision {
    data class Recorded(
        val workflowKey: String,
        val phase: PromotionPhase,
        val verifiedCount: Int,
    ) : PromotionDecision

    data class Promoted(val workflow: PromotedWorkflow) : PromotionDecision

    data class Accepted(val accepted: AcceptedWorkflow) : PromotionDecision

    data class Demoted(
        val workflowKey: String,
        val previousPhase: PromotionPhase,
        val reason: String,
    ) : PromotionDecision

    data class Rejected(
        val workflowKey: String,
        val reason: String,
    ) : PromotionDecision
}

/**
 * Observes repeated verified tool/command sequences, promotes stable exit-0 routines into
 * zero-token [PromotedWorkflow] graphs, and cleanly demotes on schema or execution drift.
 * A person [accept]s one exact promoted version; [snapshot] and the [ledger] constructor make the
 * whole state durable and restorable without replaying any agent run.
 */
class WorkflowPromoter(
    private val policy: PromotionPolicy = PromotionPolicy(),
    ledger: PromotionLedger = PromotionLedger(),
) {
    private data class LedgerEntry(
        val phase: PromotionPhase,
        val schemaFingerprint: String,
        val verifiedRunIds: LinkedHashSet<String>,
        val version: Int,
        val activeWorkflow: PromotedWorkflow?,
        val acceptance: WorkflowAcceptance? = null,
    )

    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<String, LedgerEntry>()

    init {
        ledger.entries.forEach { entry ->
            entries[entry.workflowKey] = LedgerEntry(
                phase = entry.phase,
                schemaFingerprint = entry.schemaFingerprint,
                verifiedRunIds = LinkedHashSet(entry.verifiedRunIds),
                version = entry.version,
                activeWorkflow = entry.activeWorkflow,
                acceptance = entry.acceptance,
            )
        }
    }

    fun phaseOf(workflowKey: String): PromotionPhase? = synchronized(lock) { entries[workflowKey]?.phase }

    fun activeWorkflow(workflowKey: String): PromotedWorkflow? = synchronized(lock) {
        entries[workflowKey]?.takeIf { it.phase == PromotionPhase.Promoted }?.activeWorkflow
    }

    fun acceptedWorkflow(workflowKey: String): AcceptedWorkflow? = synchronized(lock) {
        val entry = entries[workflowKey]?.takeIf { it.phase == PromotionPhase.Promoted } ?: return@synchronized null
        val workflow = entry.activeWorkflow ?: return@synchronized null
        entry.acceptance?.let { acceptance -> AcceptedWorkflow(workflow, acceptance) }
    }

    fun accept(
        workflowKey: String,
        by: BoardActor,
        atEpochMillis: Long,
        expectedDigest: String,
    ): PromotionDecision = synchronized(lock) {
        val entry = entries[workflowKey]
            ?: return@synchronized PromotionDecision.Rejected(workflowKey, "Unknown workflow '$workflowKey'")
        val workflow = entry.activeWorkflow?.takeIf { entry.phase == PromotionPhase.Promoted }
            ?: return@synchronized PromotionDecision.Rejected(workflowKey, "Workflow '$workflowKey' is not promoted")
        if (by.kind != BoardActorKind.Person || by.name.isBlank()) {
            return@synchronized PromotionDecision.Rejected(workflowKey, "Only a person accepts a workflow")
        }
        if (workflow.contentDigest != expectedDigest) {
            return@synchronized PromotionDecision.Rejected(workflowKey, "Workflow changed since it was reviewed")
        }
        val existing = entry.acceptance
        if (existing != null) return@synchronized PromotionDecision.Accepted(AcceptedWorkflow(workflow, existing))
        val acceptance = WorkflowAcceptance(by, atEpochMillis, workflow.version, workflow.contentDigest)
        entries[workflowKey] = entry.copy(acceptance = acceptance)
        PromotionDecision.Accepted(AcceptedWorkflow(workflow, acceptance))
    }

    fun snapshot(): PromotionLedger = synchronized(lock) {
        PromotionLedger(
            entries.entries.sortedBy { it.key }.map { (key, entry) ->
                PromotionLedgerEntry(
                    workflowKey = key,
                    phase = entry.phase,
                    schemaFingerprint = entry.schemaFingerprint,
                    verifiedRunIds = entry.verifiedRunIds.toList(),
                    version = entry.version,
                    activeWorkflow = entry.activeWorkflow,
                    acceptance = entry.acceptance,
                )
            },
        )
    }

    fun observe(observation: WorkflowObservation): PromotionDecision {
        val preflightFailure = checkEligibility(observation)
        if (preflightFailure != null) {
            return synchronized(lock) { handleIneligibleObservation(observation.workflowKey, preflightFailure) }
        }
        val fingerprint = observation.schemaFingerprint()
        return synchronized(lock) { recordObservation(observation, fingerprint) }
    }

    private fun recordObservation(observation: WorkflowObservation, fingerprint: String): PromotionDecision {
        val existing = entries[observation.workflowKey]
        return when {
            existing == null -> startNewEntry(observation, fingerprint)

            existing.phase == PromotionPhase.Demoted -> restartFromDemoted(existing, observation, fingerprint)

            existing.schemaFingerprint != fingerprint -> demoteEntry(
                workflowKey = observation.workflowKey,
                entry = existing,
                reason = "Schema or step sequence drifted from fingerprint ${existing.schemaFingerprint.take(12)}",
            )

            else -> advanceEntry(existing, observation)
        }
    }

    fun recordRuntimeDrift(workflowKey: String, reason: String): PromotionDecision = synchronized(lock) {
        require(reason.isNotBlank()) { "Drift reason must not be blank" }
        val existing = entries[workflowKey]
            ?: return@synchronized PromotionDecision.Rejected(workflowKey, "Unknown workflow '$workflowKey'")
        demoteEntry(workflowKey, existing, reason)
    }

    private fun checkEligibility(observation: WorkflowObservation): String? = when {
        observation.steps.size < policy.minSteps ->
            "Observation has ${observation.steps.size} steps (minimum ${policy.minSteps})"

        policy.requireAllExitZero && !observation.allExitZero ->
            "Observation contains non-zero exit codes"

        else -> null
    }

    private fun handleIneligibleObservation(workflowKey: String, reason: String): PromotionDecision {
        val existing = entries[workflowKey] ?: return PromotionDecision.Rejected(workflowKey, reason)
        if (existing.phase in DEMOTABLE_PHASES) {
            return demoteEntry(workflowKey, existing, reason)
        }
        return PromotionDecision.Rejected(workflowKey, reason)
    }

    private fun startNewEntry(observation: WorkflowObservation, fingerprint: String): PromotionDecision {
        val runs = linkedSetOf(observation.runId)
        val entry = LedgerEntry(
            phase = PromotionPhase.Observed,
            schemaFingerprint = fingerprint,
            verifiedRunIds = runs,
            version = 0,
            activeWorkflow = null,
        )
        entries[observation.workflowKey] = entry
        return PromotionDecision.Recorded(observation.workflowKey, PromotionPhase.Observed, runs.size)
    }

    private fun restartFromDemoted(
        existing: LedgerEntry,
        observation: WorkflowObservation,
        fingerprint: String,
    ): PromotionDecision {
        val nextPhase = PromotionLifecycle.step(existing.phase, PromotionLifecycle.reobserve)
        val runs = linkedSetOf(observation.runId)
        entries[observation.workflowKey] = LedgerEntry(
            phase = nextPhase,
            schemaFingerprint = fingerprint,
            verifiedRunIds = runs,
            version = existing.version,
            activeWorkflow = null,
        )
        return PromotionDecision.Recorded(observation.workflowKey, nextPhase, runs.size)
    }

    private fun advanceEntry(existing: LedgerEntry, observation: WorkflowObservation): PromotionDecision {
        if (existing.phase == PromotionPhase.Promoted) {
            val active = requireNotNull(existing.activeWorkflow)
            return PromotionDecision.Promoted(active)
        }
        val runs = LinkedHashSet(existing.verifiedRunIds).apply { add(observation.runId) }
        val nextPhase = computeNextPhase(existing.phase, runs.size)
        if (nextPhase == PromotionPhase.Promoted) {
            val workflow = buildPromotedWorkflow(
                observation = observation,
                fingerprint = existing.schemaFingerprint,
                version = existing.version + 1,
                verifiedCount = runs.size,
            )
            entries[observation.workflowKey] = existing.copy(
                phase = PromotionPhase.Promoted,
                verifiedRunIds = runs,
                version = workflow.version,
                activeWorkflow = workflow,
                acceptance = null,
            )
            return PromotionDecision.Promoted(workflow)
        }
        entries[observation.workflowKey] = existing.copy(phase = nextPhase, verifiedRunIds = runs)
        return PromotionDecision.Recorded(observation.workflowKey, nextPhase, runs.size)
    }

    private fun computeNextPhase(current: PromotionPhase, verifiedRuns: Int): PromotionPhase {
        var phase = current
        if (phase == PromotionPhase.Observed && verifiedRuns >= 2) {
            phase = PromotionLifecycle.step(phase, PromotionLifecycle.qualify)
        }
        if (phase == PromotionPhase.Candidate && verifiedRuns >= policy.minObservations) {
            phase = PromotionLifecycle.step(phase, PromotionLifecycle.verify)
        }
        if (phase == PromotionPhase.Verified && verifiedRuns >= policy.minObservations) {
            phase = PromotionLifecycle.step(phase, PromotionLifecycle.promote)
        }
        return phase
    }

    private fun demoteEntry(
        workflowKey: String,
        entry: LedgerEntry,
        reason: String,
    ): PromotionDecision {
        if (entry.phase !in DEMOTABLE_PHASES) {
            return PromotionDecision.Rejected(workflowKey, reason)
        }
        val next = PromotionLifecycle.step(entry.phase, PromotionLifecycle.demote)
        entries[workflowKey] = entry.copy(phase = next, activeWorkflow = null, acceptance = null)
        return PromotionDecision.Demoted(workflowKey = workflowKey, previousPhase = entry.phase, reason = reason)
    }

    private fun buildPromotedWorkflow(
        observation: WorkflowObservation,
        fingerprint: String,
        version: Int,
        verifiedCount: Int,
    ): PromotedWorkflow {
        val deterministicSteps = observation.steps.mapIndexed { index, step ->
            DeterministicStep(
                stepId = step.stepId,
                command = step.command,
                argumentTemplates = step.argumentTemplates,
                dependsOn = if (index == 0) emptyList() else listOf(observation.steps[index - 1].stepId),
            )
        }
        return PromotedWorkflow(
            workflowKey = observation.workflowKey,
            version = version,
            phase = PromotionPhase.Promoted,
            schemaFingerprint = fingerprint,
            parameters = observation.parameters,
            steps = deterministicSteps,
            verifiedObservationCount = verifiedCount,
            tokensPerExecution = 0,
        )
    }

    companion object {
        private val DEMOTABLE_PHASES: Set<PromotionPhase> = setOf(
            PromotionPhase.Candidate,
            PromotionPhase.Verified,
            PromotionPhase.Promoted,
        )
    }
}
