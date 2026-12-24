package dev.shibasis.reaktor.unlock

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DesktopUnlockTest {
    @Test
    fun desktopUnlockBridgesBiometricPromptAndHidesContents() = runTest {
        var promptCalls = 0
        val unlock = DesktopUnlock(
            probeKind = { UnlockKind.Fingerprint },
            prompt = { _, _ ->
                promptCalls++
                Unlock.Unlocked
            },
        )

        val gate = TieredUnlockGate(unlock, nowMillis = { 12_345L })
        val granted = assertIs<TierUnlockOutcome.Granted>(
            gate.request(UnlockAccessTier.StrongBiometry, "Touch ID", "Unlock signing key"),
        )
        assertEquals(UnlockAccessTier.StrongBiometry, granted.handle.tier)
        assertEquals(UnlockKind.Fingerprint, granted.handle.kind)
        assertEquals(1, promptCalls)

        unlock.hideContents(true)
        assertTrue(unlock.contentsHidden)
    }

    @Test
    fun headlessDesktopUnlockReturnsUnavailableWithoutPrompting() = runTest {
        var promptCalls = 0
        val unlock = DesktopUnlock(
            probeKind = { UnlockKind.None },
            prompt = { _, _ ->
                promptCalls++
                Unlock.Unlocked
            },
        )
        assertEquals(UnlockKind.None, unlock.kind())
        assertEquals(Unlock.Unavailable, unlock.ask("Unlock", "Session"))
        assertEquals(0, promptCalls)
    }
}
