package dev.shibasis.reaktor.telemetry.rollout

enum class RolloutPhase {
    Monitoring,
    Holding,
    Halted,
    Advanced,
}

data class RolloutStepRecord(
    val stepIndex: Int,
    val observedAtEpochMillis: Long?,
    val decision: RolloutDecision,
    val phase: RolloutPhase,
    val stickyFromPriorHalt: Boolean,
)

data class RolloutReplayTranscript(
    val steps: List<RolloutStepRecord>,
    val finalPhase: RolloutPhase,
    val haltedAtStep: Int?,
    val haltDecision: RolloutDecision.Halt?,
    val srmHoldCount: Int,
    val staleHoldCount: Int,
    val advanceCount: Int,
)

/**
 * Stateful sequential rollout session enforcing sticky auto-halt semantics across observation windows.
 *
 * Once any observation triggers [RolloutDecision.Halt], the halt is permanently latched for the session:
 * later clean, stale, or SRM observations cannot clear the halt or advance the rollout.
 * Temporary [RolloutDecision.SrmHold] and [RolloutDecision.StaleHold] holds do not latch and recover
 * cleanly once split balance and telemetry freshness return.
 */
class StickyRolloutSession(
    private val evaluator: SequentialRolloutEvaluator,
    initialHalt: RolloutDecision.Halt? = null,
) {
    private var latched: RolloutDecision.Halt? = initialHalt
    private var currentPhase: RolloutPhase = if (initialHalt != null) RolloutPhase.Halted else RolloutPhase.Monitoring
    private var nextIndex: Int = 0

    val latchedHalt: RolloutDecision.Halt? get() = latched
    val phase: RolloutPhase get() = currentPhase
    val isHalted: Boolean get() = latched != null

    fun observe(observation: RolloutObservation, nowEpochMillis: Long? = null): RolloutStepRecord {
        val index = nextIndex++
        val prior = latched
        if (prior != null) {
            currentPhase = RolloutPhase.Halted
            return RolloutStepRecord(
                stepIndex = index,
                observedAtEpochMillis = nowEpochMillis ?: observation.observedAtEpochMillis,
                decision = prior,
                phase = RolloutPhase.Halted,
                stickyFromPriorHalt = true,
            )
        }
        val decision = evaluator.evaluate(observation, nowEpochMillis)
        currentPhase = phaseFor(decision)
        if (decision is RolloutDecision.Halt) {
            latched = decision
        }
        return RolloutStepRecord(
            stepIndex = index,
            observedAtEpochMillis = nowEpochMillis ?: observation.observedAtEpochMillis,
            decision = decision,
            phase = currentPhase,
            stickyFromPriorHalt = false,
        )
    }

    fun replay(observations: List<Pair<RolloutObservation, Long?>>): RolloutReplayTranscript {
        val steps = observations.map { (observation, now) -> observe(observation, now) }
        val firstHalt = steps.firstOrNull { it.decision is RolloutDecision.Halt }
        return RolloutReplayTranscript(
            steps = steps,
            finalPhase = currentPhase,
            haltedAtStep = firstHalt?.stepIndex,
            haltDecision = latched,
            srmHoldCount = steps.count { it.decision is RolloutDecision.SrmHold },
            staleHoldCount = steps.count { it.decision is RolloutDecision.StaleHold },
            advanceCount = steps.count { it.decision is RolloutDecision.Advance },
        )
    }

    private fun phaseFor(decision: RolloutDecision): RolloutPhase = when (decision) {
        is RolloutDecision.Halt -> RolloutPhase.Halted
        is RolloutDecision.SrmHold, is RolloutDecision.StaleHold -> RolloutPhase.Holding
        is RolloutDecision.Advance -> RolloutPhase.Advanced
        is RolloutDecision.Continue -> RolloutPhase.Monitoring
    }
}
