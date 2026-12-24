package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/**
 * Canonical I1 protection policy governing when a vault key or secret may be accessed.
 */
@Serializable
enum class KeyProtection {
    AfterFirstUnlock,
    UserPresence,
    StrongBiometry,
    AppBound,
    ;

    val requiresInteractivePresence: Boolean
        get() = this == UserPresence || this == StrongBiometry

    val requiresBiometry: Boolean
        get() = this == StrongBiometry

    val allowsPasscodeFallback: Boolean
        get() = this == UserPresence

    val exportableAllowed: Boolean
        get() = this == AfterFirstUnlock

    fun isSatisfiedBy(attested: KeyProtection): Boolean = when (this) {
        AfterFirstUnlock -> attested != AppBound
        UserPresence -> attested == UserPresence || attested == StrongBiometry
        StrongBiometry -> attested == StrongBiometry
        AppBound -> attested == AppBound
    }

    fun isSatisfiedBy(attested: Set<KeyProtection>): Boolean =
        attested.any(::isSatisfiedBy)

    fun toAccessTier(): SecretAccessTier = when (this) {
        AfterFirstUnlock -> SecretAccessTier.AfterFirstUnlock
        UserPresence -> SecretAccessTier.UserPresence
        StrongBiometry -> SecretAccessTier.StrongBiometry
        AppBound -> SecretAccessTier.AppBound
    }
}

fun SecretAccessTier.toKeyProtection(): KeyProtection = when (this) {
    SecretAccessTier.AfterFirstUnlock -> KeyProtection.AfterFirstUnlock
    SecretAccessTier.UserPresence -> KeyProtection.UserPresence
    SecretAccessTier.StrongBiometry -> KeyProtection.StrongBiometry
    SecretAccessTier.AppBound -> KeyProtection.AppBound
}

@Serializable
data class KeyProtectionPolicy(
    val protection: KeyProtection,
    val hardwareBacked: Boolean = protection == KeyProtection.StrongBiometry || protection == KeyProtection.AppBound,
    val exportable: Boolean = false,
    val invalidateOnBiometryChange: Boolean = protection == KeyProtection.StrongBiometry,
    val validityWindowSeconds: Int = DEFAULT_VALIDITY_SECONDS,
) {
    init {
        require(!exportable || protection.exportableAllowed) {
            "KeyProtection.$protection cannot permit exportable key material"
        }
        require(hardwareBacked || protection !in setOf(KeyProtection.AppBound, KeyProtection.StrongBiometry)) {
            "Hardware protection is mandatory for $protection"
        }
        require(validityWindowSeconds >= 0) { "validityWindowSeconds must be non-negative" }
        require(!(protection == KeyProtection.StrongBiometry && validityWindowSeconds > MAX_STRONG_BIOMETRY_SECONDS)) {
            "StrongBiometry validity window cannot exceed $MAX_STRONG_BIOMETRY_SECONDS seconds"
        }
    }

    fun toHandle(ref: SecretRef): KeyHandle = KeyHandle(
        ref = ref,
        tier = protection.toAccessTier(),
        hardwareBacked = hardwareBacked,
        exportable = exportable,
    )

    fun evaluate(attested: Set<KeyProtection>): KeyAccessDecision =
        if (protection.isSatisfiedBy(attested)) {
            KeyAccessDecision.Permitted(protection)
        } else {
            KeyAccessDecision.ElevationRequired(
                required = protection,
                reason = "Protection $protection is not satisfied by $attested",
            )
        }

    companion object {
        const val DEFAULT_VALIDITY_SECONDS: Int = 30
        const val MAX_STRONG_BIOMETRY_SECONDS: Int = 60
    }
}

sealed interface KeyAccessDecision {
    data class Permitted(val protection: KeyProtection) : KeyAccessDecision

    data class ElevationRequired(
        val required: KeyProtection,
        val reason: String,
    ) : KeyAccessDecision
}

enum class KeyAccessPhase {
    Sealed,
    Authorizing,
    Released,
    Wiped,
    Denied,
}

object KeyAccessLifecycle : StateMachine<KeyAccessPhase>(
    states = KeyAccessPhase.entries,
    entry = setOf(KeyAccessPhase.Sealed),
    finals = setOf(KeyAccessPhase.Wiped, KeyAccessPhase.Denied),
    inFlight = setOf(KeyAccessPhase.Authorizing, KeyAccessPhase.Released),
) {
    val requestAccess by move(KeyAccessPhase.Sealed, into = KeyAccessPhase.Authorizing)
    val release by move(KeyAccessPhase.Authorizing, into = KeyAccessPhase.Released)
    val deny by move(KeyAccessPhase.Authorizing, into = KeyAccessPhase.Denied)
    val authorizeTimeout by move(KeyAccessPhase.Authorizing, into = KeyAccessPhase.Denied, after = 30.seconds)
    val wipe by move(KeyAccessPhase.Released, into = KeyAccessPhase.Wiped)
    val leaseExpired by move(KeyAccessPhase.Released, into = KeyAccessPhase.Wiped, after = 60.seconds)
}

class KeyAccessDeniedException(message: String) : IllegalStateException(message)

/**
 * Reads a secret guarded by [KeyProtectionPolicy], checking [attested] protections and advancing
 * [KeyAccessLifecycle] before material leaves the vault.
 */
suspend fun TieredVault.readProtectedSecret(
    ref: SecretRef,
    policy: KeyProtectionPolicy,
    attested: Set<KeyProtection>,
    presenceGate: suspend (KeyProtection, KeyHandle) -> Boolean = { _, _ -> false },
): Result<Secret<ByteArray>> {
    val handle = policy.toHandle(ref)
    val authorizing = KeyAccessLifecycle.step(KeyAccessPhase.Sealed, KeyAccessLifecycle.requestAccess)
    val read = runCatchingCancellable {
        if (handle.tier == SecretAccessTier.AppBound || handleOf(handle.vaultKey) != handle) {
            throw KeyAccessDeniedException("Handle unavailable for byte access")
        }
        val admitted = if (policy.protection.requiresInteractivePresence) {
            presenceGate(policy.protection, handle)
        } else {
            policy.evaluate(attested) is KeyAccessDecision.Permitted
        }
        if (!admitted) throw KeyAccessDeniedException("Key protection not satisfied")
        readSecret(handle) { tier, keyHandle -> keyHandle == handle && tier == handle.tier }.getOrThrow()
    }
    if (read.isSuccess) {
        KeyAccessLifecycle.step(authorizing, KeyAccessLifecycle.release)
    } else {
        KeyAccessLifecycle.step(authorizing, KeyAccessLifecycle.deny)
    }
    return read
}
