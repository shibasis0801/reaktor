package dev.shibasis.reaktor.unlock

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UnlockAccessTierTest {
    private class FakeUnlock(
        private val unlockKind: UnlockKind,
        private val response: Unlock = Unlock.Unlocked,
    ) : DeviceUnlock {
        var askCount: Int = 0
            private set

        override fun kind(): UnlockKind = unlockKind

        override suspend fun ask(title: String, reason: String): Unlock {
            askCount++
            return response
        }

        override fun hideContents(hidden: Boolean) = Unit
    }

    @Test
    fun unlockKindSatisfiesAccessTiersStrictly() {
        assertTrue(UnlockKind.None.satisfies(UnlockAccessTier.AfterFirstUnlock))
        assertTrue(UnlockKind.None.satisfies(UnlockAccessTier.AppBound))
        assertFalse(UnlockKind.None.satisfies(UnlockAccessTier.UserPresence))
        assertFalse(UnlockKind.None.satisfies(UnlockAccessTier.StrongBiometry))

        assertTrue(UnlockKind.Credential.satisfies(UnlockAccessTier.UserPresence))
        assertFalse(UnlockKind.Credential.satisfies(UnlockAccessTier.StrongBiometry))

        assertTrue(UnlockKind.Face.satisfies(UnlockAccessTier.StrongBiometry))
        assertTrue(UnlockKind.Fingerprint.satisfies(UnlockAccessTier.StrongBiometry))
        assertTrue(UnlockKind.Biometric.satisfies(UnlockAccessTier.StrongBiometry))
    }

    @Test
    fun tieredUnlockGateRefusesCredentialDowngradeForStrongBiometry() = runTest {
        val pinOnly = FakeUnlock(UnlockKind.Credential)
        val gate = TieredUnlockGate(pinOnly, nowMillis = { 10_000L })

        val background = gate.request(UnlockAccessTier.AfterFirstUnlock, "Sync", "Background token")
        assertEquals(UnlockAccessTier.AfterFirstUnlock, assertIs<TierUnlockOutcome.Granted>(background).handle.tier)
        assertEquals(0, pinOnly.askCount)

        val appBound = gate.request(UnlockAccessTier.AppBound, "App", "App-bound key")
        assertEquals(UnlockAccessTier.AppBound, assertIs<TierUnlockOutcome.Granted>(appBound).handle.tier)
        assertEquals(0, pinOnly.askCount)

        val userPresence = gate.request(UnlockAccessTier.UserPresence, "Approve", "Confirm action")
        assertEquals(UnlockAccessTier.UserPresence, assertIs<TierUnlockOutcome.Granted>(userPresence).handle.tier)
        assertEquals(1, pinOnly.askCount)

        val strongRefused = gate.request(UnlockAccessTier.StrongBiometry, "Release", "Sign production release")
        assertIs<TierUnlockOutcome.Unavailable>(strongRefused)
        assertEquals(1, pinOnly.askCount)
    }

    @Test
    fun tieredUnlockGateGrantsStrongBiometryAndMapsCancelAndDenial() = runTest {
        val biometric = FakeUnlock(UnlockKind.Face, Unlock.Unlocked)
        val gate = TieredUnlockGate(biometric, nowMillis = { 42_000L })
        val granted = assertIs<TierUnlockOutcome.Granted>(
            gate.request(UnlockAccessTier.StrongBiometry, "Approve", "Sign digest"),
        )
        assertEquals(UnlockKind.Face, granted.handle.kind)
        assertEquals(42_000L, granted.handle.attestedAtMillis)

        val cancelled = TieredUnlockGate(FakeUnlock(UnlockKind.Biometric, Unlock.Cancelled), { 1L })
            .request(UnlockAccessTier.StrongBiometry, "Approve", "Sign")
        assertEquals(TierUnlockOutcome.Cancelled, cancelled)

        val denied = TieredUnlockGate(FakeUnlock(UnlockKind.Fingerprint, Unlock.Failed("Lockout")), { 1L })
            .request(UnlockAccessTier.UserPresence, "Approve", "Sign")
        assertEquals("Lockout", assertIs<TierUnlockOutcome.Denied>(denied).reason)
    }
}
