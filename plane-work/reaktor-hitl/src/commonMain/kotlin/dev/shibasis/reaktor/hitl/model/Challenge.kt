package dev.shibasis.reaktor.hitl.model

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
enum class ChallengeKind(val label: String) {
    OtpRelay("One-time code"),
    HumanTakeover("Portal takeover"),
    Approval("Approval"),
    DocumentRequest("Document"),
    PaymentApproval("Payment"),
    Decision("Decision"),
    Review("Review"),
}

@Serializable
enum class TakeoverReason(val label: String) {
    Captcha("Visual verification"),
    DscSignature("Digital signature token"),
    LoginVerification("Interactive sign-in"),
    PaymentCheckout("Payment confirmation"),
    ManualFormStep("Manual portal step"),
}

@Serializable
enum class ChallengePhase(val label: String) {
    Pending("Waiting"),
    Notified("Pushed"),
    Claimed("In progress"),
    Resolved("Resolved"),
    Declined("Declined"),
    Expired("Expired"),
    Cancelled("Cancelled"),
    Superseded("Superseded"),
}

object ChallengeLifecycle : StateMachine<ChallengePhase>(
    states = ChallengePhase.entries,
    entry = setOf(ChallengePhase.Pending),
    finals = setOf(
        ChallengePhase.Resolved,
        ChallengePhase.Declined,
        ChallengePhase.Expired,
        ChallengePhase.Cancelled,
        ChallengePhase.Superseded,
    ),
    name = "ChallengeLifecycle",
) {
    private val open = states.toSet() - finals

    val notify by move(ChallengePhase.Pending, into = ChallengePhase.Notified)
    val claim by move(setOf(ChallengePhase.Pending, ChallengePhase.Notified), into = ChallengePhase.Claimed)
    val resolve by move(open, into = ChallengePhase.Resolved)
    val decline by move(open, into = ChallengePhase.Declined)
    val expire by move(open, into = ChallengePhase.Expired)
    val cancel by move(open, into = ChallengePhase.Cancelled)
    val supersede by move(open, into = ChallengePhase.Superseded)

    /** A lapsed claim lease, or a deferral, hands the challenge back to the queue. */
    val release by move(ChallengePhase.Claimed, into = ChallengePhase.Notified)
}

@Serializable
data class OtpChannel(
    val senderPatterns: List<String> = emptyList(),
    val packageAllowList: List<String> = DEFAULT_PACKAGES,
    val minDigits: Int = DEFAULT_MIN_DIGITS,
    val maxDigits: Int = DEFAULT_MAX_DIGITS,
    val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {
    companion object {
        const val DEFAULT_MIN_DIGITS = 4
        const val DEFAULT_MAX_DIGITS = 8
        const val DEFAULT_TTL_MILLIS = 180_000L
        val DEFAULT_PACKAGES = listOf(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.google.android.gm",
        )
    }
}

@Serializable
data class OtpSignalMessage(
    val app: String,
    val sender: String,
    val title: String = "",
    val text: String = "",
    val lines: List<String> = emptyList(),
    val receivedAtMillis: Long = 0L,
)

@Serializable
data class OtpCandidate(
    val code: String,
    val sender: String,
    val app: String,
    val snippet: String,
    val receivedAtMillis: Long,
    val confidence: Int,
)

@Serializable
data class EphemeralCode(
    val challengeId: String,
    val code: String,
    val secondsLeft: Int,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Challenge(
    val id: String,
    val kind: ChallengeKind,
    val title: String,
    val summary: String = "",
    val phase: ChallengePhase = ChallengePhase.Pending,
    val requesterId: String,
    val requesterName: String,
    val assigneeRole: String = "",
    val portalId: String = "",
    val portalUrl: String = "",
    val workflowRunId: String = "",
    val workflowStepKey: String = "",
    val takeoverReason: TakeoverReason? = null,
    val otpChannel: OtpChannel? = null,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
    val claimedBy: String? = null,
    val resolvedBy: String? = null,
    val resolvedAtMillis: Long? = null,
    val resolutionNote: String = "",
    val hasEphemeralCode: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val revision: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val requester: PrincipalRef = PrincipalRef(requesterId, PrincipalKind.USER),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val audience: ChallengeAudience = ChallengeAudience(role = assigneeRole),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val source: ChallengeSource? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val resolvedPrincipal: PrincipalRef? = null,
    /** The revision of the one terminal transition, written by that transition; later code reads keep it. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val settledRevision: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val claimedPrincipal: PrincipalRef? = null,
    /** The claim holder renews before this instant; the timer releases the claim after it. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val leaseUntilMillis: Long? = null,
    /** Hidden from attention feeds until this instant, when the timer pushes it again. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deferredUntilMillis: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deferrals: Int = 0,
    /** The latest keyed commands, written by the same revision-fenced swap as the move they made. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val commands: List<CommandStamp> = emptyList(),
) {
    companion object {
        const val UNSPECIFIED_REVISION = -1L
        const val RETAINED_COMMANDS = 16
    }

    val isOpen: Boolean
        get() = phase !in ChallengeLifecycle.finals

    /** The next instant the timer acts on this challenge: expiry, a lapsed lease, or the end of a deferral. */
    val dueAtMillis: Long?
        get() = if (!isOpen) {
            null
        } else {
            minOf(expiresAtMillis, leaseUntilMillis ?: Long.MAX_VALUE, deferredUntilMillis ?: Long.MAX_VALUE)
        }

    fun isDeferredAt(now: Long): Boolean = isOpen && (deferredUntilMillis ?: Long.MIN_VALUE) > now

    fun leaseHeldAt(now: Long): PrincipalRef? =
        claimedPrincipal?.takeIf { phase == ChallengePhase.Claimed && (leaseUntilMillis ?: Long.MAX_VALUE) > now }

    fun command(key: String, principal: PrincipalRef): CommandStamp? =
        commands.lastOrNull { it.key == key && it.principal == principal }
}

/** One caller's idempotency key, bound to the move it made and the revision that move wrote. */
@Serializable
data class CommandStamp(val key: String, val principal: PrincipalRef, val move: String, val revision: Long)
