package dev.shibasis.reaktor.cloud.database.safety

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** How far a write got: admission, local preparation, dispatch to the engine, or the engine's acknowledgement. */
@Serializable
enum class WritePhase { Admission, Prepare, Dispatch, Acknowledged }

/** What a failure proves about whether the engine received and applied the statement. */
@Serializable
enum class FailureEvidence {
    /** The statement never left the caller: admission, credentials, connection or login failed first. */
    NotDispatched,

    /** The engine answered with an error for the statement or its commit. */
    ServerRejected,

    /** The connection broke, timed out or was cut after the statement left, so the engine's answer was lost. */
    TransportLost,

    /** The caller was stopped while the write was in flight. */
    Interrupted,

    /** Anything else. It proves nothing about what the engine did. */
    Unclassified,
}

@Serializable
data class WriteFailure(
    val phase: WritePhase,
    val evidence: FailureEvidence,
    val code: String? = null,
    val message: String,
)

/**
 * What became of one admitted write. Only the engine's own answer proves an outcome: [Committed] when it acknowledged
 * the write, [RolledBack] when a transactional engine rejected the statement or its commit, [NotApplied] when the
 * statement never reached it. Everything else is [OutcomeUnknown]: a lost connection, a timeout, an interrupted caller,
 * and any failure after dispatch on an engine without transactional undo. An unknown outcome is never reported as
 * rolled back, because the write may have applied.
 */
@Serializable
sealed interface WriteOutcome {
    /** The binding digest of the admission this outcome settles. */
    val admission: String

    @Serializable
    @SerialName("committed")
    data class Committed(override val admission: String, val receiptProblem: String? = null) : WriteOutcome

    @Serializable
    @SerialName("rolled-back")
    data class RolledBack(override val admission: String, val failure: WriteFailure) : WriteOutcome

    @Serializable
    @SerialName("not-applied")
    data class NotApplied(override val admission: String, val failure: WriteFailure) : WriteOutcome

    @Serializable
    @SerialName("outcome-unknown")
    data class OutcomeUnknown(
        override val admission: String,
        val failure: WriteFailure,
        val recovery: RecoveryPoint,
    ) : WriteOutcome
}

/** Settles outcomes from failure evidence and words them for receipts. */
object WriteOutcomes {
    /** The outcome [failure] proves for [admission], judged by the engine's transactional guarantees. */
    fun settle(admission: WriteAdmission, failure: WriteFailure): WriteOutcome {
        val digest = admission.bindingDigest
        val transactional =
            EngineSafetyRegistry.forEngine(admission.engine).supportsTransactionalRollback &&
                admission.recovery.supportsTransactionalRollback
        val notDispatched = failure.phase != WritePhase.Dispatch || failure.evidence == FailureEvidence.NotDispatched
        val rejected = failure.evidence == FailureEvidence.ServerRejected
        return when {
            failure.phase == WritePhase.Acknowledged -> WriteOutcome.Committed(digest, failure.message)
            notDispatched -> WriteOutcome.NotApplied(digest, failure)
            rejected && transactional -> WriteOutcome.RolledBack(digest, failure)
            else -> WriteOutcome.OutcomeUnknown(digest, failure, admission.recovery)
        }
    }

    fun headline(outcome: WriteOutcome): String =
        when (outcome) {
            is WriteOutcome.Committed -> "Committed"
            is WriteOutcome.RolledBack -> "Rolled back"
            is WriteOutcome.NotApplied -> "Not applied"
            is WriteOutcome.OutcomeUnknown -> "Outcome unknown"
        }

    /**
     * The receipt wording. The engine's message comes after the outcome so a receipt that keeps only its first line
     * still states the outcome, and an unknown outcome always says to read the target before retrying.
     */
    fun line(outcome: WriteOutcome): String =
        when (outcome) {
            is WriteOutcome.Committed ->
                listOfNotNull(headline(outcome), outcome.receiptProblem?.let { "receipt incomplete: $it" })
                    .joinToString(SEPARATOR)

            is WriteOutcome.RolledBack -> headline(outcome) + SEPARATOR + outcome.failure.message

            is WriteOutcome.NotApplied -> headline(outcome) + SEPARATOR + outcome.failure.message

            is WriteOutcome.OutcomeUnknown ->
                listOf(
                    headline(outcome),
                    "read the target before retrying; recovery ${outcome.recovery.kind} ${outcome.recovery.reference}",
                    outcome.failure.message,
                ).joinToString(SEPARATOR)
        }

    private const val SEPARATOR = " · "
}

/** An engine's definite refusal of a statement or its commit, raised where no driver exception type exists. */
class WriteRejected(val code: String, message: String) : RuntimeException(message)

/** Raised when a write failed before its statement left the caller, so the engine cannot have applied it. */
class WriteNotDispatched(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
