package dev.shibasis.reaktor.unlock

import dev.shibasis.reaktor.secrets.DesktopKeychainVault
import dev.shibasis.reaktor.secrets.KeyProtection
import dev.shibasis.reaktor.secrets.KeyProtectionPolicy
import dev.shibasis.reaktor.secrets.MemoryKeychainBackend
import dev.shibasis.reaktor.secrets.Secret
import dev.shibasis.reaktor.secrets.SecretRef
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class DesktopKeyVaultDelegationTest {
    @Test
    fun desktopTouchIdDelegateUnlocksDesktopKeychainVaultSecret() = runTest {
        val backend = MemoryKeychainBackend()
        val vault = DesktopKeychainVault("dev.reaktor.desktop", backend)
        val ref = SecretRef.keychain("dev.reaktor.desktop", "release-signing-key")
        val handle = KeyProtectionPolicy(KeyProtection.StrongBiometry).toHandle(ref)
        vault.writeSecret(handle, Secret("p256-signing-seed".encodeToByteArray()))

        val touchId = DesktopUnlock(
            probeKind = { UnlockKind.Fingerprint },
            prompt = { _, _ -> Unlock.Unlocked },
        )
        val delegate = BiometricKeyUnlockDelegate(touchId, nowMillis = { 99_000L })

        val released = assertIs<ProtectedSecretRead.Released>(
            delegate.unlockAndRead(vault, handle, "Touch ID", "Sign artifact"),
        )
        assertEquals(Secret.REDACTED, released.secret.toString())
        assertFalse("p256-signing-seed" in released.secret.toString())
        assertEquals("p256-signing-seed", released.secret.reveal { it.decodeToString() })
        assertEquals(KeyProtection.StrongBiometry, released.attestation.protection)
    }
}
