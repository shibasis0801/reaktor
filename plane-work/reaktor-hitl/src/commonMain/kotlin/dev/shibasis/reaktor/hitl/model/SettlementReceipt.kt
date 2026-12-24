package dev.shibasis.reaktor.hitl.model

import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes

/**
 * The authoritative record of a challenge's one terminal transition.
 *
 * [id] is the key a workflow resumes on. A receipt is delivered again only when a host stopped between the wake and
 * its acknowledgement, so a workflow that resumes once per [id] resumes exactly once.
 */
@Serializable
data class SettlementReceipt(
    val challengeId: String,
    val revision: Long,
    val phase: ChallengePhase,
    val settledAtMillis: Long,
    val workflowRunId: String = "",
    val workflowStepKey: String = "",
    val source: ChallengeSource? = null,
    val settledBy: PrincipalRef? = null,
    val note: String = "",
) {
    init {
        require(phase in ChallengeLifecycle.finals) { "A receipt records a terminal phase, not $phase" }
    }

    val id: String get() = "$challengeId@$revision"

    companion object {
        /** Settlements recorded before receipts existed carry no [Challenge.settledRevision] and yield none. */
        fun of(challenge: Challenge): SettlementReceipt? {
            val revision = challenge.settledRevision?.takeUnless { challenge.isOpen } ?: return null
            return SettlementReceipt(
                challengeId = challenge.id,
                revision = revision,
                phase = challenge.phase,
                settledAtMillis = challenge.resolvedAtMillis ?: 0L,
                workflowRunId = challenge.workflowRunId,
                workflowStepKey = challenge.workflowStepKey,
                source = challenge.source,
                settledBy = challenge.resolvedPrincipal,
                note = challenge.resolutionNote,
            )
        }
    }
}

@Serializable
enum class WakePhase { Pending, Claimed, Delivered }

/** One claimant delivers a receipt at a time; a claim its holder never acknowledged lapses back to pending. */
object WakeLifecycle : StateMachine<WakePhase>(
    states = WakePhase.entries,
    entry = setOf(WakePhase.Pending),
    finals = setOf(WakePhase.Delivered),
    inFlight = setOf(WakePhase.Claimed),
    name = "WakeLifecycle",
) {
    val claim by move(WakePhase.Pending, into = WakePhase.Claimed)
    val acknowledge by move(WakePhase.Claimed, into = WakePhase.Delivered)
    val release by move(WakePhase.Claimed, into = WakePhase.Pending)
    val lapse by move(WakePhase.Claimed, into = WakePhase.Pending, after = 1.minutes)
}

@Serializable
data class ChallengeWake(
    val receipt: SettlementReceipt,
    val phase: WakePhase = WakePhase.Pending,
    val claimedAtMillis: Long = 0L,
)
