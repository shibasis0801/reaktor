package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.state.Move

/** The authentication gate owns principal kind and role; request payloads cannot supply either. */
fun authorize(actor: Operator, current: Challenge, move: Move.To<ChallengePhase>) {
    if (!actor.isHuman) forbidden("human-principal")
    if (move !in humanMoves) forbidden("system-move")
    if (!actor.matchesAudience(current)) forbidden("audience")
    if (move == ChallengeLifecycle.cancel && current.requester == actor.principal) return
    if (!actor.canResolve) forbidden(actor.role)
    if (requiresIndependentHuman(current.kind) && current.requester.id == actor.principal.id) {
        forbidden("self-approval")
    }
}

private val humanMoves = setOf(
    ChallengeLifecycle.claim, ChallengeLifecycle.resolve, ChallengeLifecycle.decline, ChallengeLifecycle.cancel,
)

private fun requiresIndependentHuman(kind: ChallengeKind): Boolean = when (kind) {
    ChallengeKind.Approval, ChallengeKind.Review -> true

    ChallengeKind.OtpRelay,
    ChallengeKind.HumanTakeover,
    ChallengeKind.DocumentRequest,
    ChallengeKind.PaymentApproval,
    ChallengeKind.Decision,
    -> false
}

private fun forbidden(reason: String): Nothing = refuse(
    Problem.Forbidden(reason), 403, "The authenticated principal cannot perform this challenge move: $reason.",
)
