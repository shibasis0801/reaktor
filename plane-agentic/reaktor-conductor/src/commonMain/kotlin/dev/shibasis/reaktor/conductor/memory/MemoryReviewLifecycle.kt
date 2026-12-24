package dev.shibasis.reaktor.conductor.memory

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.state.StateMachine

/**
 * Explicit review gate ensuring unreviewed agent proposals (`Proposed`) can never jump directly
 * into `Promoted` project rules without passing through human/peer review (`Reviewed`).
 */
object MemoryReviewLifecycle : StateMachine<MemoryReviewState>(
    states = MemoryReviewState.entries,
    entry = setOf(MemoryReviewState.Proposed),
    finals = setOf(MemoryReviewState.Promoted, MemoryReviewState.Rejected),
) {
    val approve by move(MemoryReviewState.Proposed, into = MemoryReviewState.Reviewed)
    val reject by move(setOf(MemoryReviewState.Proposed, MemoryReviewState.Reviewed), into = MemoryReviewState.Rejected)
    val promote by move(MemoryReviewState.Reviewed, into = MemoryReviewState.Promoted)
}

fun MemoryFact.markReviewed(
    reviewer: BoardActor,
    updatedAtMillis: Long,
): MemoryFact {
    require(reviewer.name.isNotBlank()) { "Reviewer name must not be blank" }
    require(updatedAtMillis >= updatedAt) { "updatedAtMillis must be monotonic" }
    val next = MemoryReviewLifecycle.step(reviewState, MemoryReviewLifecycle.approve)
    return copy(
        status = MemoryStatus.Kept,
        reviewState = next,
        reviewedBy = reviewer,
        revision = revision + 1L,
        updatedAt = updatedAtMillis,
    )
}

fun MemoryFact.promoteToRule(
    reviewer: BoardActor,
    updatedAtMillis: Long,
): MemoryFact {
    require(reviewer.name.isNotBlank()) { "Reviewer name must not be blank" }
    require(updatedAtMillis >= updatedAt) { "updatedAtMillis must be monotonic" }
    val next = MemoryReviewLifecycle.step(reviewState, MemoryReviewLifecycle.promote)
    return copy(
        status = MemoryStatus.Kept,
        reviewState = next,
        reviewedBy = reviewer,
        revision = revision + 1L,
        updatedAt = updatedAtMillis,
    )
}

fun MemoryFact.rejectProposal(
    reviewer: BoardActor,
    updatedAtMillis: Long,
): MemoryFact {
    require(reviewer.name.isNotBlank()) { "Reviewer name must not be blank" }
    require(updatedAtMillis >= updatedAt) { "updatedAtMillis must be monotonic" }
    val next = MemoryReviewLifecycle.step(reviewState, MemoryReviewLifecycle.reject)
    return copy(
        status = MemoryStatus.Retired,
        reviewState = next,
        reviewedBy = reviewer,
        revision = revision + 1L,
        updatedAt = updatedAtMillis,
    )
}
