package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.state.DriftFinding
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.drift
import dev.shibasis.reaktor.state.law

/**
 * Canonical [StateMachine] for V3 [Commits] lifecycle transitions from parties and liveness reactions.
 *
 * Lives in `reaktor-work-graph` (because `reaktor-state` depends on `reaktor-v3`) and supports
 * both shadow observation ([commitmentDrift]) and admission-gate enforcement ([commitmentLaw]).
 */
object CommitmentLifecycle : StateMachine<State>(
    states = State.entries,
    entry = setOf(State.PROPOSED),
    finals = setOf(State.DISCHARGED, State.RELEASED, State.CANCELLED, State.DECLINED),
) {
    val commit by move(State.PROPOSED, into = setOf(State.CONDITIONAL, State.ACTIVE))
    val decline by move(State.PROPOSED, into = State.DECLINED)
    val activate by move(State.CONDITIONAL, into = State.ACTIVE)
    val report by choice(
        State.CONDITIONAL to setOf(State.CONDITIONAL, State.DISCHARGED),
        State.ACTIVE to setOf(State.ACTIVE, State.DISCHARGED),
    )
    val deliver by choice(
        State.ACTIVE to setOf(State.ACTIVE, State.DISCHARGED),
    )
    val decide by choice(
        State.PROPOSED to setOf(State.PROPOSED, State.DECLINED),
        State.CONDITIONAL to setOf(State.CONDITIONAL, State.DISCHARGED),
        State.ACTIVE to setOf(State.ACTIVE, State.DISCHARGED),
    )
    val amend by move(
        State.CONDITIONAL to State.CONDITIONAL,
        State.ACTIVE to State.ACTIVE,
        State.VIOLATED to State.ACTIVE,
    )
    val release by choice(
        State.PROPOSED to setOf(State.RELEASED),
        State.CONDITIONAL to setOf(State.RELEASED),
        State.ACTIVE to setOf(State.RELEASED, State.DISCHARGED),
        State.VIOLATED to setOf(State.RELEASED),
    )
    val fail by move(OPEN, into = State.VIOLATED)
    val cancel by move(OPEN, into = State.CANCELLED)
    val lapse by choice(
        State.CONDITIONAL to setOf(State.PROPOSED),
        State.ACTIVE to setOf(State.PROPOSED, State.ACTIVE),
    )
    val withdrawReview by move(LIVE, into = State.PROPOSED)
    val discharge by move(State.ACTIVE, into = State.DISCHARGED)
    val violate by move(State.ACTIVE, into = State.VIOLATED)
    val horizon by move(State.ACTIVE, into = State.DISCHARGED)
    val deem by move(LIVE, into = State.DISCHARGED)
    val settle by choice(
        State.PROPOSED to setOf(State.DISCHARGED, State.RELEASED, State.DECLINED),
        State.CONDITIONAL to setOf(State.DISCHARGED, State.RELEASED, State.VIOLATED),
        State.ACTIVE to setOf(State.DISCHARGED, State.RELEASED, State.VIOLATED),
    )
    val miss by move(State.ACTIVE, into = State.VIOLATED)

    fun moveForVerb(verb: String): Move<State>? = when (verb) {
        "withdraw-review" -> withdrawReview
        "consume", "release-hold", "transfer" -> settle
        "reject-delivery" -> decide
        "commercial-contract" -> commit
        else -> move(verb)
    }

    /** V3 gate [Law] that refuses any commitment state transition outside [CommitmentLifecycle]. */
    fun commitmentLaw(): Law = law(
        stateOf = { element -> (element as? Commits)?.state },
        moveOf = { patch -> moveForVerb(patch.verb) },
    )

    /** Shadow [Listener] reporting commitment state transitions that diverge from [CommitmentLifecycle]. */
    fun commitmentDrift(report: (DriftFinding<State>) -> Unit): Listener = drift(
        stateOf = { element -> (element as? Commits)?.state },
        moveOf = ::moveForVerb,
        report = report,
    )
}
