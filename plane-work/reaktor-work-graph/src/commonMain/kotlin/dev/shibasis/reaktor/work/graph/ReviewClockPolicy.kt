package dev.shibasis.reaktor.work.graph

import kotlinx.serialization.Serializable

/** Outcome of evaluating review, revision, payment, and dispute clocks at a logical instant. */
@Serializable
enum class ClockDisposition {
    OnSchedule,
    InReview,
    PaymentProtectedDuringReview,
    ReviewWindowLapsedEscalateArbiter,
    DisputeWindowLapsedEscalateFallback,
    PaymentDue,
    PaymentOverdue,
    WorkOverdue,
    RevisionCapReachedDispute,
}

/**
 * Pure, deterministic commercial review-aware clock policy.
 *
 * Implements:
 * - t_review-end = t_d + reviewDurationMs
 * - t_payment-due = t_a + paymentDurationMs
 * - t_dispute-end = t_dispute + disputeDurationMs
 *
 * Guarantees that a timely qualifying delivery in review or dispute never causes the coupled
 * payment commitment to expire prematurely, while bounding review, revision, and arbitration durations.
 */
@Serializable
data class ReviewClockPolicy(
    val deliverByMs: Long,
    val reviewDurationMs: Long,
    val paymentDurationMs: Long,
    val maximumRevisions: Int,
    val disputeDurationMs: Long,
    val arbiterId: String,
    val fallbackArbiterId: String? = null,
) {
    init {
        require(reviewDurationMs > 0L) { "reviewDurationMs must be positive" }
        require(paymentDurationMs > 0L) { "paymentDurationMs must be positive" }
        require(maximumRevisions >= 0) { "maximumRevisions cannot be negative" }
        require(disputeDurationMs > 0L) { "disputeDurationMs must be positive" }
        require(arbiterId.isNotBlank()) { "arbiterId must be non-blank" }
    }

    fun reviewEndAt(deliveryTimeMs: Long): Long = deliveryTimeMs + reviewDurationMs

    fun paymentDueAt(acceptanceTimeMs: Long): Long = acceptanceTimeMs + paymentDurationMs

    fun disputeEndAt(disputeOpenedAtMs: Long): Long = disputeOpenedAtMs + disputeDurationMs

    fun isDeliveryTimely(deliveryTimeMs: Long, pausedReviewMs: Long = 0L): Boolean =
        deliveryTimeMs <= deliverByMs + pausedReviewMs.coerceAtLeast(0L)

    fun canRequestAnotherRevision(completedRevisions: Int): Boolean =
        completedRevisions < maximumRevisions

    fun activeAuthority(
        nowMs: Long,
        reviewStartedAtMs: Long?,
        disputeOpenedAtMs: Long?,
        primaryArbiterAvailable: Boolean = true,
    ): String = when {
        disputeOpenedAtMs != null &&
            (!primaryArbiterAvailable || nowMs > disputeEndAt(disputeOpenedAtMs)) &&
            fallbackArbiterId != null -> fallbackArbiterId
        disputeOpenedAtMs != null -> arbiterId
        reviewStartedAtMs != null && nowMs > reviewEndAt(reviewStartedAtMs) -> arbiterId
        else -> arbiterId
    }

    fun evaluatePaymentClock(
        nowMs: Long,
        deliveryTimeMs: Long?,
        acceptanceTimeMs: Long?,
        disputeOpenedAtMs: Long?,
        pausedReviewMs: Long = 0L,
    ): ClockDisposition = when {
        acceptanceTimeMs != null -> {
            if (nowMs <= paymentDueAt(acceptanceTimeMs)) ClockDisposition.PaymentDue
            else ClockDisposition.PaymentOverdue
        }
        disputeOpenedAtMs != null -> {
            if (nowMs > disputeEndAt(disputeOpenedAtMs) && fallbackArbiterId != null) {
                ClockDisposition.DisputeWindowLapsedEscalateFallback
            } else {
                ClockDisposition.PaymentProtectedDuringReview
            }
        }
        deliveryTimeMs != null && isDeliveryTimely(deliveryTimeMs, pausedReviewMs) -> {
            if (nowMs > reviewEndAt(deliveryTimeMs)) {
                ClockDisposition.ReviewWindowLapsedEscalateArbiter
            } else {
                ClockDisposition.PaymentProtectedDuringReview
            }
        }
        nowMs > deliverByMs + pausedReviewMs.coerceAtLeast(0L) -> ClockDisposition.WorkOverdue
        else -> ClockDisposition.OnSchedule
    }

    fun evaluateWorkClock(
        nowMs: Long,
        deliveryTimeMs: Long?,
        completedRevisions: Int,
        disputeOpenedAtMs: Long?,
        pausedReviewMs: Long = 0L,
    ): ClockDisposition = when {
        disputeOpenedAtMs != null -> {
            if (nowMs > disputeEndAt(disputeOpenedAtMs) && fallbackArbiterId != null) {
                ClockDisposition.DisputeWindowLapsedEscalateFallback
            } else {
                ClockDisposition.RevisionCapReachedDispute
            }
        }
        completedRevisions > maximumRevisions -> ClockDisposition.RevisionCapReachedDispute
        deliveryTimeMs != null -> {
            if (nowMs > reviewEndAt(deliveryTimeMs)) {
                ClockDisposition.ReviewWindowLapsedEscalateArbiter
            } else {
                ClockDisposition.InReview
            }
        }
        nowMs > deliverByMs + pausedReviewMs.coerceAtLeast(0L) -> ClockDisposition.WorkOverdue
        else -> ClockDisposition.OnSchedule
    }
}
