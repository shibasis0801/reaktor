package dev.shibasis.reaktor.unlock

import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.KeyProtection
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.secrets.TieredVault
import dev.shibasis.reaktor.secrets.toKeyProtection
import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration.Companion.seconds

enum class UnlockPromptPhase {
    Idle,
    CheckingCapability,
    Prompting,
    Attested,
    Cancelled,
    Denied,
    Unavailable,
}

object UnlockPromptLifecycle : StateMachine<UnlockPromptPhase>(
    states = UnlockPromptPhase.entries,
    entry = setOf(UnlockPromptPhase.Idle),
    finals = setOf(
        UnlockPromptPhase.Attested,
        UnlockPromptPhase.Cancelled,
        UnlockPromptPhase.Denied,
        UnlockPromptPhase.Unavailable,
    ),
    inFlight = setOf(UnlockPromptPhase.Prompting),
) {
    val inspectCapability by move(UnlockPromptPhase.Idle, into = UnlockPromptPhase.CheckingCapability)
    val attestDirectly by move(UnlockPromptPhase.CheckingCapability, into = UnlockPromptPhase.Attested)
    val denyDirectly by move(UnlockPromptPhase.CheckingCapability, into = UnlockPromptPhase.Denied)
    val markUnavailable by move(UnlockPromptPhase.CheckingCapability, into = UnlockPromptPhase.Unavailable)
    val beginPrompt by move(UnlockPromptPhase.CheckingCapability, into = UnlockPromptPhase.Prompting)
    val confirmPrompt by move(UnlockPromptPhase.Prompting, into = UnlockPromptPhase.Attested)
    val cancelPrompt by move(UnlockPromptPhase.Prompting, into = UnlockPromptPhase.Cancelled)
    val promptTimeout by move(UnlockPromptPhase.Prompting, into = UnlockPromptPhase.Cancelled, after = 60.seconds)
    val failPrompt by move(UnlockPromptPhase.Prompting, into = UnlockPromptPhase.Denied)
    val loseCapability by move(UnlockPromptPhase.Prompting, into = UnlockPromptPhase.Unavailable)
}

data class KeyUnlockAttestation(
    val protection: KeyProtection,
    val kind: UnlockKind,
    val attestedAtMillis: Long,
)

sealed interface KeyUnlockOutcome {
    data class Attested(val attestation: KeyUnlockAttestation) : KeyUnlockOutcome

    data object Cancelled : KeyUnlockOutcome

    data class Unavailable(val reason: String) : KeyUnlockOutcome

    data class Denied(val reason: String) : KeyUnlockOutcome
}

sealed interface ProtectedSecretRead {
    data class Released(
        val secret: Secret<ByteArray>,
        val attestation: KeyUnlockAttestation,
    ) : ProtectedSecretRead

    data class Locked(val outcome: KeyUnlockOutcome) : ProtectedSecretRead

    data class VaultFailure(val reason: String) : ProtectedSecretRead
}

fun KeyProtection.toUnlockAccessTier(): UnlockAccessTier = when (this) {
    KeyProtection.AfterFirstUnlock -> UnlockAccessTier.AfterFirstUnlock
    KeyProtection.UserPresence -> UnlockAccessTier.UserPresence
    KeyProtection.StrongBiometry -> UnlockAccessTier.StrongBiometry
    KeyProtection.AppBound -> UnlockAccessTier.AppBound
}

fun UnlockAccessTier.toKeyProtection(): KeyProtection = when (this) {
    UnlockAccessTier.AfterFirstUnlock -> KeyProtection.AfterFirstUnlock
    UnlockAccessTier.UserPresence -> KeyProtection.UserPresence
    UnlockAccessTier.StrongBiometry -> KeyProtection.StrongBiometry
    UnlockAccessTier.AppBound -> KeyProtection.AppBound
}

fun UnlockKind.satisfiesProtection(protection: KeyProtection): Boolean = when (protection) {
    KeyProtection.AfterFirstUnlock, KeyProtection.AppBound -> true

    KeyProtection.UserPresence -> this != UnlockKind.None

    KeyProtection.StrongBiometry ->
        this == UnlockKind.Fingerprint || this == UnlockKind.Face || this == UnlockKind.Biometric
}

/**
 * Thin biometric unlock delegation contract enforcing [KeyProtection] policies over a platform
 * [DeviceUnlock] without duplicating key-storage logic inside `reaktor-unlock`.
 */
interface KeyUnlockDelegate {
    suspend fun authorize(
        protection: KeyProtection,
        title: String,
        reason: String,
    ): KeyUnlockOutcome
}

class BiometricKeyUnlockDelegate(
    private val unlock: DeviceUnlock,
    private val nowMillis: () -> Long,
    private val appBoundVerifier: suspend () -> Boolean = { false },
) : KeyUnlockDelegate {
    override suspend fun authorize(
        protection: KeyProtection,
        title: String,
        reason: String,
    ): KeyUnlockOutcome {
        val checking = UnlockPromptLifecycle.step(UnlockPromptPhase.Idle, UnlockPromptLifecycle.inspectCapability)
        val kind = unlock.kind()
        return when (protection) {
            KeyProtection.AfterFirstUnlock -> {
                UnlockPromptLifecycle.step(checking, UnlockPromptLifecycle.attestDirectly)
                KeyUnlockOutcome.Attested(KeyUnlockAttestation(protection, kind, nowMillis()))
            }

            KeyProtection.AppBound -> authorizeAppBound(checking, kind)

            KeyProtection.UserPresence, KeyProtection.StrongBiometry ->
                authorizeInteractive(checking, protection, kind, title, reason)
        }
    }

    private suspend fun authorizeAppBound(
        checking: UnlockPromptPhase,
        kind: UnlockKind,
    ): KeyUnlockOutcome {
        if (appBoundVerifier()) {
            UnlockPromptLifecycle.step(checking, UnlockPromptLifecycle.attestDirectly)
            return KeyUnlockOutcome.Attested(KeyUnlockAttestation(KeyProtection.AppBound, kind, nowMillis()))
        }
        UnlockPromptLifecycle.step(checking, UnlockPromptLifecycle.denyDirectly)
        return KeyUnlockOutcome.Denied("App-bound key attestation was not satisfied")
    }

    private suspend fun authorizeInteractive(
        checking: UnlockPromptPhase,
        protection: KeyProtection,
        kind: UnlockKind,
        title: String,
        reason: String,
    ): KeyUnlockOutcome {
        if (!kind.satisfiesProtection(protection)) {
            UnlockPromptLifecycle.step(checking, UnlockPromptLifecycle.markUnavailable)
            return KeyUnlockOutcome.Unavailable("Device unlock kind $kind does not satisfy $protection")
        }
        val prompting = UnlockPromptLifecycle.step(checking, UnlockPromptLifecycle.beginPrompt)
        return when (val result = unlock.ask(title, reason)) {
            Unlock.Unlocked -> {
                UnlockPromptLifecycle.step(prompting, UnlockPromptLifecycle.confirmPrompt)
                KeyUnlockOutcome.Attested(KeyUnlockAttestation(protection, kind, nowMillis()))
            }

            Unlock.Cancelled -> {
                UnlockPromptLifecycle.step(prompting, UnlockPromptLifecycle.cancelPrompt)
                KeyUnlockOutcome.Cancelled
            }

            Unlock.Unavailable -> {
                UnlockPromptLifecycle.step(prompting, UnlockPromptLifecycle.loseCapability)
                KeyUnlockOutcome.Unavailable("Device unlock became unavailable")
            }

            is Unlock.Failed -> {
                UnlockPromptLifecycle.step(prompting, UnlockPromptLifecycle.failPrompt)
                KeyUnlockOutcome.Denied(result.message)
            }
        }
    }
}

/**
 * Delegates biometric/presence authorization for [handle] and reads its redacted [Secret] from [vault].
 */
suspend fun KeyUnlockDelegate.unlockAndRead(
    vault: TieredVault,
    handle: KeyHandle,
    title: String,
    reason: String,
): ProtectedSecretRead {
    val outcome = authorize(handle.protection, title, reason)
    if (outcome !is KeyUnlockOutcome.Attested) {
        return ProtectedSecretRead.Locked(outcome)
    }
    return vault.readSecret(handle) { tier, _ ->
        tier.toKeyProtection().isSatisfiedBy(outcome.attestation.protection)
    }.fold(
        onSuccess = { secret -> ProtectedSecretRead.Released(secret, outcome.attestation) },
        onFailure = { failure -> ProtectedSecretRead.VaultFailure(failure.message ?: "Vault read failed") },
    )
}
