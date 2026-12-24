package dev.shibasis.reaktor.unlock

import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.KeyProtection
import dev.shibasis.reaktor.secrets.KeyProtectionPolicy
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.secrets.SecretAccessTier
import dev.shibasis.reaktor.secrets.SecretRef
import dev.shibasis.reaktor.secrets.TieredVault
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BiometricKeyUnlockTest {
    private class FakeDeviceUnlock(
        private val deviceKind: UnlockKind,
        private val response: Unlock = Unlock.Unlocked,
    ) : DeviceUnlock {
        var askCount: Int = 0
            private set

        override fun kind(): UnlockKind = deviceKind

        override suspend fun ask(title: String, reason: String): Unlock {
            askCount += 1
            return response
        }

        override fun hideContents(hidden: Boolean) = Unit
    }

    private class MemoryTieredVault : TieredVault {
        override val backendName: String = "Memory tiered vault"
        private val values = LinkedHashMap<String, ByteArray>()
        private val handles = LinkedHashMap<String, KeyHandle>()

        override suspend fun read(key: String): ByteArray? = values[key]?.copyOf()

        override suspend fun write(key: String, value: ByteArray) {
            values[key] = value.copyOf()
        }

        override suspend fun delete(key: String) {
            values.remove(key)
            handles.remove(key)
        }

        override suspend fun keys(): Set<String> = values.keys.toSet()

        override suspend fun writeSecret(handle: KeyHandle, secret: Secret<ByteArray>) {
            handles[handle.vaultKey] = handle
            secret.reveal { raw -> values[handle.vaultKey] = raw.copyOf() }
        }

        override suspend fun readSecret(
            handle: KeyHandle,
            presenceGate: suspend (SecretAccessTier, KeyHandle) -> Boolean,
        ): Result<Secret<ByteArray>> {
            if (handle.tier.requiresInteractivePresence && !presenceGate(handle.tier, handle)) {
                return Result.failure(dev.shibasis.reaktor.secrets.KeyAccessDeniedException("Presence denied"))
            }
            val payload = values[handle.vaultKey] ?: return Result.failure(NoSuchElementException("Missing"))
            return Result.success(Secret(payload.copyOf()))
        }

        override suspend fun handleOf(vaultKey: String): KeyHandle? = handles[vaultKey]
    }

    @Test
    fun unlockPromptLifecycleStateMachineIsValid() {
        val exploration = UnlockPromptLifecycle.assertValid()
        assertEquals(
            listOf(
                UnlockPromptLifecycle.inspectCapability,
                UnlockPromptLifecycle.beginPrompt,
            ),
            exploration.shortestPath(UnlockPromptPhase.Prompting)?.map { it.move },
        )
        assertEquals(
            listOf(
                UnlockPromptLifecycle.inspectCapability,
                UnlockPromptLifecycle.attestDirectly,
            ),
            exploration.shortestPath(UnlockPromptPhase.Attested)?.map { it.move },
        )
    }

    @Test
    fun delegateEnforcesAllFourKeyProtectionPoliciesWithoutSilentDowngrade() = runTest {
        val pinOnly = FakeDeviceUnlock(UnlockKind.Credential)
        var appBoundVerified = false
        val delegate = BiometricKeyUnlockDelegate(
            unlock = pinOnly,
            nowMillis = { 50_000L },
            appBoundVerifier = { appBoundVerified },
        )

        val background = assertIs<KeyUnlockOutcome.Attested>(
            delegate.authorize(KeyProtection.AfterFirstUnlock, "Sync", "Background"),
        )
        assertEquals(KeyProtection.AfterFirstUnlock, background.attestation.protection)
        assertEquals(0, pinOnly.askCount)

        assertIs<KeyUnlockOutcome.Denied>(
            delegate.authorize(KeyProtection.AppBound, "Enclave", "App bound"),
        )
        appBoundVerified = true
        val appBound = assertIs<KeyUnlockOutcome.Attested>(
            delegate.authorize(KeyProtection.AppBound, "Enclave", "App bound"),
        )
        assertEquals(KeyProtection.AppBound, appBound.attestation.protection)

        assertIs<KeyUnlockOutcome.Attested>(
            delegate.authorize(KeyProtection.UserPresence, "Approve", "Confirm"),
        )
        assertEquals(1, pinOnly.askCount)

        val refusedBiometry = assertIs<KeyUnlockOutcome.Unavailable>(
            delegate.authorize(KeyProtection.StrongBiometry, "Sign", "Production signing"),
        )
        assertTrue("StrongBiometry" in refusedBiometry.reason)
        assertEquals(1, pinOnly.askCount)
    }

    @Test
    fun unlockAndReadBridgesBiometricDelegateToTieredVaultWithRedactedSecret() = runTest {
        val vault = MemoryTieredVault()
        val ref = SecretRef.keychain("dev.reaktor.identity", "prod-signing-key")
        val handle = KeyProtectionPolicy(KeyProtection.StrongBiometry).toHandle(ref)
        vault.writeSecret(handle, Secret("ed25519-private-material".encodeToByteArray()))

        val cancelledDelegate = BiometricKeyUnlockDelegate(
            unlock = FakeDeviceUnlock(UnlockKind.Face, Unlock.Cancelled),
            nowMillis = { 100L },
        )
        val locked = assertIs<ProtectedSecretRead.Locked>(
            cancelledDelegate.unlockAndRead(vault, handle, "Sign", "Approve release"),
        )
        assertEquals(KeyUnlockOutcome.Cancelled, locked.outcome)

        val faceDelegate = BiometricKeyUnlockDelegate(
            unlock = FakeDeviceUnlock(UnlockKind.Face, Unlock.Unlocked),
            nowMillis = { 200L },
        )
        val released = assertIs<ProtectedSecretRead.Released>(
            faceDelegate.unlockAndRead(vault, handle, "Sign", "Approve release"),
        )
        assertEquals(Secret.REDACTED, released.secret.toString())
        assertFalse("ed25519-private-material" in released.secret.toString())
        assertEquals("ed25519-private-material", released.secret.reveal { it.decodeToString() })
        assertEquals(KeyProtection.StrongBiometry, released.attestation.protection)
        assertEquals(UnlockKind.Face, released.attestation.kind)
        assertEquals(200L, released.attestation.attestedAtMillis)
    }
}
