package dev.shibasis.reaktor.hitl.producer

import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.TakeoverReason
import kotlinx.serialization.Serializable

/**
 * How the runtime treats one producer's challenges. A producer names itself in `ChallengeSource.producer`; the
 * server applies its policy at open and on every claim and deferral.
 */
@Serializable
data class ProducerPolicy(
    val producer: String,
    val kind: ChallengeKind,
    val takeoverReason: TakeoverReason? = null,
    val leaseMillis: Long = DEFAULT_LEASE_MILLIS,
    val maxDeferrals: Int = DEFAULT_MAX_DEFERRALS,
    val maxDeferMillis: Long = DEFAULT_MAX_DEFER_MILLIS,
) {
    init {
        require(producer.isNotBlank() && leaseMillis > 0 && maxDeferrals >= 0 && maxDeferMillis >= 0)
        require((kind == ChallengeKind.HumanTakeover) == (takeoverReason != null)) {
            "Only a takeover producer names a takeover reason"
        }
    }

    val defers: Boolean get() = maxDeferrals > 0 && maxDeferMillis > 0

    companion object {
        const val DEFAULT_LEASE_MILLIS = 300_000L
        const val DEFAULT_MAX_DEFERRALS = 2
        const val DEFAULT_MAX_DEFER_MILLIS = 3_600_000L
        const val UNREGISTERED = "unregistered"

        /** Challenges without a registered producer keep the defaults. */
        val Default = ProducerPolicy(UNREGISTERED, ChallengeKind.Decision)
    }
}

class ChallengeProducers(policies: List<ProducerPolicy>) {
    val policies: List<ProducerPolicy> = policies.toList()
    private val byName = this.policies.associateBy { it.producer }

    init {
        require(byName.size == this.policies.size) { "Producer names must be unique" }
        require(ProducerPolicy.UNREGISTERED !in byName) { "${ProducerPolicy.UNREGISTERED} is reserved" }
    }

    operator fun get(producer: String?): ProducerPolicy? = producer?.let(byName::get)

    fun policyFor(producer: String?): ProducerPolicy = get(producer) ?: ProducerPolicy.Default

    companion object {
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE

        /** Every producer that opens challenges through `reaktor.hitl`. */
        val Standard = ChallengeProducers(
            listOf(
                ProducerPolicy("kernel.door", ChallengeKind.Approval),
                ProducerPolicy("kernel.plan-write", ChallengeKind.Review),
                ProducerPolicy("mcp.elicitation", ChallengeKind.Decision, maxDeferrals = 0),
                ProducerPolicy("mcp.tool-approval", ChallengeKind.Approval, maxDeferrals = 0),
                ProducerPolicy("agent.tool-call", ChallengeKind.Approval, leaseMillis = 2 * MINUTE),
                ProducerPolicy("agent.handoff", ChallengeKind.Decision),
                ProducerPolicy("work.land", ChallengeKind.Review, leaseMillis = 15 * MINUTE),
                ProducerPolicy("work.review", ChallengeKind.Review, leaseMillis = 30 * MINUTE, maxDeferrals = 3),
                ProducerPolicy("release.promote", ChallengeKind.Approval, leaseMillis = 10 * MINUTE),
                ProducerPolicy("deploy.rung", ChallengeKind.Approval, leaseMillis = 10 * MINUTE),
                ProducerPolicy("deploy.rollback", ChallengeKind.Decision, maxDeferrals = 0),
                ProducerPolicy("data.migration", ChallengeKind.Approval, leaseMillis = 15 * MINUTE),
                ProducerPolicy("identity.key-custody", ChallengeKind.Approval, maxDeferrals = 1),
                ProducerPolicy("identity.secret-access", ChallengeKind.Approval, maxDeferrals = 1),
                ProducerPolicy(
                    "identity.sign-in",
                    ChallengeKind.HumanTakeover,
                    TakeoverReason.LoginVerification,
                    leaseMillis = 3 * MINUTE,
                    maxDeferrals = 0,
                ),
                ProducerPolicy("portal.otp", ChallengeKind.OtpRelay, leaseMillis = 2 * MINUTE, maxDeferrals = 0),
                ProducerPolicy(
                    "portal.captcha",
                    ChallengeKind.HumanTakeover,
                    TakeoverReason.Captcha,
                    leaseMillis = 3 * MINUTE,
                    maxDeferrals = 0,
                ),
                ProducerPolicy(
                    "portal.signature",
                    ChallengeKind.HumanTakeover,
                    TakeoverReason.DscSignature,
                    leaseMillis = 10 * MINUTE,
                ),
                ProducerPolicy("payment.checkout", ChallengeKind.PaymentApproval, leaseMillis = 10 * MINUTE),
                ProducerPolicy(
                    "document.request",
                    ChallengeKind.DocumentRequest,
                    leaseMillis = 30 * MINUTE,
                    maxDeferrals = 3,
                    maxDeferMillis = 12 * HOUR,
                ),
            ),
        )
    }
}

@Serializable
enum class LiveCapability(val label: String) {
    DueExpiry("Due-indexed expiry"),
    ClaimLease("Claim lease"),
    Deferral("Deferral"),
    ResumableWatch("Resumable watch"),
    KeyedCommands("Keyed commands"),
    WakeReconciliation("Durable wake reconciliation"),
    BindingSupersession("Binding supersession"),
}

@Serializable
data class CoverageCell(val capability: LiveCapability, val covered: Boolean, val reason: String = "")

@Serializable
data class CoverageRow(val producer: String, val kind: ChallengeKind, val cells: List<CoverageCell>) {
    fun cell(capability: LiveCapability): CoverageCell = cells.first { it.capability == capability }
}

private const val NO_DEFERRAL = "The producer's caller waits on the human; it allows no deferral."

/** Derived from the policies, so a producer added to the catalogue appears with its real coverage. */
fun ChallengeProducers.coverage(): List<CoverageRow> = policies.map { policy ->
    CoverageRow(
        producer = policy.producer,
        kind = policy.kind,
        cells = LiveCapability.entries.map { capability ->
            if (capability == LiveCapability.Deferral && !policy.defers) {
                CoverageCell(capability, covered = false, reason = NO_DEFERRAL)
            } else {
                CoverageCell(capability, covered = true)
            }
        },
    )
}
