package dev.shibasis.reaktor.unlock

/**
 * Canonical I1 access tiers shared between key/secret handles and device unlock prompts.
 */
enum class UnlockAccessTier {
    AfterFirstUnlock,
    UserPresence,
    StrongBiometry,
    AppBound,
    ;

    val requiresInteractivePrompt: Boolean
        get() = this == UserPresence || this == StrongBiometry
}

/**
 * Attested handle returned once a [TieredUnlockGate] satisfies an [UnlockAccessTier].
 */
data class UnlockHandle(
    val tier: UnlockAccessTier,
    val kind: UnlockKind,
    val attestedAtMillis: Long,
)

sealed interface TierUnlockOutcome {
    data class Granted(val handle: UnlockHandle) : TierUnlockOutcome

    data object Cancelled : TierUnlockOutcome

    data class Unavailable(val reason: String) : TierUnlockOutcome

    data class Denied(val reason: String) : TierUnlockOutcome
}

fun UnlockKind.satisfies(tier: UnlockAccessTier): Boolean = when (tier) {
    UnlockAccessTier.AfterFirstUnlock, UnlockAccessTier.AppBound -> true

    UnlockAccessTier.UserPresence -> this != UnlockKind.None

    UnlockAccessTier.StrongBiometry ->
        this == UnlockKind.Fingerprint || this == UnlockKind.Face || this == UnlockKind.Biometric
}

/**
 * Enforces [UnlockAccessTier] guarantees over a platform [DeviceUnlock], refusing silent
 * fallback from [UnlockAccessTier.StrongBiometry] to PIN/passcode-only credentials.
 */
class TieredUnlockGate(
    private val unlock: DeviceUnlock,
    private val nowMillis: () -> Long,
) {
    suspend fun request(
        tier: UnlockAccessTier,
        title: String,
        reason: String,
    ): TierUnlockOutcome {
        val kind = unlock.kind()
        if (!tier.requiresInteractivePrompt) {
            return TierUnlockOutcome.Granted(UnlockHandle(tier, kind, nowMillis()))
        }
        if (!kind.satisfies(tier)) {
            return TierUnlockOutcome.Unavailable("Device unlock kind $kind does not satisfy $tier")
        }
        return when (val result = unlock.ask(title, reason)) {
            Unlock.Unlocked -> TierUnlockOutcome.Granted(UnlockHandle(tier, kind, nowMillis()))
            Unlock.Cancelled -> TierUnlockOutcome.Cancelled
            Unlock.Unavailable -> TierUnlockOutcome.Unavailable("Device unlock became unavailable")
            is Unlock.Failed -> TierUnlockOutcome.Denied(result.message)
        }
    }
}
