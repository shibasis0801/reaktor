package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable

@Serializable
enum class PromotionPhase {
    Observed,
    Candidate,
    Verified,
    Promoted,
    Demoted,
}

/**
 * Lifecycle governing promotion of repeated verified agent sequences into zero-token deterministic
 * workflows, and safe demotion back to agentic execution upon schema or command drift.
 */
object PromotionLifecycle : StateMachine<PromotionPhase>(
    states = PromotionPhase.entries,
    entry = setOf(PromotionPhase.Observed),
) {
    val qualify by move(PromotionPhase.Observed, into = PromotionPhase.Candidate)
    val verify by move(PromotionPhase.Candidate, into = PromotionPhase.Verified)
    val promote by move(PromotionPhase.Verified, into = PromotionPhase.Promoted)
    val demote by move(
        setOf(PromotionPhase.Candidate, PromotionPhase.Verified, PromotionPhase.Promoted),
        into = PromotionPhase.Demoted,
    )
    val reobserve by move(PromotionPhase.Demoted, into = PromotionPhase.Observed)
}
