package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class KeyProtectionPolicyTest {
    private class StubTieredVault : TieredVault {
        override val backendName: String = "Stub tiered vault"
        private val bytes = LinkedHashMap<String, ByteArray>()
        private val handles = LinkedHashMap<String, KeyHandle>()

        override suspend fun read(key: String): ByteArray? = bytes[key]?.copyOf()

        override suspend fun write(key: String, value: ByteArray) {
            bytes[key] = value.copyOf()
        }

        override suspend fun delete(key: String) {
            bytes.remove(key)
            handles.remove(key)
        }

        override suspend fun keys(): Set<String> = bytes.keys.toSet()

        override suspend fun writeSecret(handle: KeyHandle, secret: Secret<ByteArray>) {
            handles[handle.vaultKey] = handle
            secret.reveal { raw -> bytes[handle.vaultKey] = raw.copyOf() }
        }

        override suspend fun readSecret(
            handle: KeyHandle,
            presenceGate: suspend (SecretAccessTier, KeyHandle) -> Boolean,
        ): Result<Secret<ByteArray>> {
            if (handle.tier.requiresInteractivePresence && !presenceGate(handle.tier, handle)) {
                return Result.failure(KeyAccessDeniedException("Presence denied"))
            }
            val payload = bytes[handle.vaultKey] ?: return Result.failure(NoSuchElementException("Missing"))
            return Result.success(Secret(payload.copyOf()))
        }

        override suspend fun handleOf(vaultKey: String): KeyHandle? = handles[vaultKey]
    }

    @Test
    fun keyAccessLifecycleStateMachineIsValid() {
        val exploration = KeyAccessLifecycle.assertValid()
        assertEquals(
            listOf(KeyAccessLifecycle.requestAccess, KeyAccessLifecycle.release, KeyAccessLifecycle.wipe),
            exploration.shortestPath(KeyAccessPhase.Wiped)?.map { it.move },
        )
        assertEquals(
            listOf(KeyAccessLifecycle.requestAccess, KeyAccessLifecycle.deny),
            exploration.shortestPath(KeyAccessPhase.Denied)?.map { it.move },
        )
    }

    @Test
    fun secretRedactsAndSupportsConstantTimeEqualityAndWipeForStringsBytesAndChars() = runTest {
        val textSecret = Secret("top-secret-token")
        assertEquals(Secret.REDACTED, textSecret.toString())
        assertFalse("top-secret-token" in textSecret.toString())
        assertEquals(Secret("top-secret-token"), textSecret)
        assertNotEquals(Secret("other"), textSecret)

        val charSecret = Secret(charArrayOf('a', 'b', 'c'))
        assertEquals(Secret.REDACTED, charSecret.toString())
        assertEquals(Secret(charArrayOf('a', 'b', 'c')), charSecret)
        charSecret.wipeChars()
        assertContentEquals(CharArray(3), charSecret.unsafeReveal())

        val store = InMemorySecretStore(defaultProjectId = "proj-x")
        store.addVersion("signing", "hmac-secret-value").getOrThrow()
        val fetched = store.getSecret(store.ref("signing")).getOrThrow()
        assertEquals(Secret.REDACTED, fetched.toString())
        assertEquals("hmac-secret-value", fetched.reveal { it })

        assertFailsWith<IllegalArgumentException> { SecretRef.keychain("../escape", "key") }
    }

    @Test
    fun keyProtectionLatticeAndPolicyInvariantsEnforceNonExportableBiometry() {
        assertTrue(KeyProtection.AfterFirstUnlock.isSatisfiedBy(KeyProtection.AfterFirstUnlock))
        assertTrue(KeyProtection.AfterFirstUnlock.isSatisfiedBy(KeyProtection.UserPresence))
        assertTrue(KeyProtection.AfterFirstUnlock.isSatisfiedBy(KeyProtection.StrongBiometry))
        assertFalse(KeyProtection.AfterFirstUnlock.isSatisfiedBy(KeyProtection.AppBound))

        assertFalse(KeyProtection.UserPresence.isSatisfiedBy(KeyProtection.AfterFirstUnlock))
        assertTrue(KeyProtection.UserPresence.isSatisfiedBy(KeyProtection.UserPresence))
        assertTrue(KeyProtection.UserPresence.isSatisfiedBy(KeyProtection.StrongBiometry))

        assertFalse(KeyProtection.StrongBiometry.isSatisfiedBy(KeyProtection.UserPresence))
        assertTrue(KeyProtection.StrongBiometry.isSatisfiedBy(KeyProtection.StrongBiometry))
        assertFalse(KeyProtection.StrongBiometry.allowsPasscodeFallback)

        assertFalse(KeyProtection.AppBound.isSatisfiedBy(KeyProtection.StrongBiometry))
        assertTrue(KeyProtection.AppBound.isSatisfiedBy(KeyProtection.AppBound))

        assertFailsWith<IllegalArgumentException> {
            KeyProtectionPolicy(protection = KeyProtection.StrongBiometry, exportable = true)
        }
        assertFailsWith<IllegalArgumentException> {
            KeyProtectionPolicy(protection = KeyProtection.AppBound, exportable = true)
        }
        assertFailsWith<IllegalArgumentException> {
            KeyProtectionPolicy(protection = KeyProtection.StrongBiometry, validityWindowSeconds = 120)
        }
    }

    @Test
    fun appBoundAttestationNeverExportsOperationKeys() = runTest {
        val vault = StubTieredVault()
        val appBoundRef = SecretRef.keystore("dev.reaktor.app", "device-enclave-key")
        val appBoundPolicy = KeyProtectionPolicy(KeyProtection.AppBound)
        vault.writeSecret(appBoundPolicy.toHandle(appBoundRef), Secret("enclave-bytes".encodeToByteArray()))

        val denied = vault.readProtectedSecret(
            ref = appBoundRef,
            policy = appBoundPolicy,
            attested = setOf(KeyProtection.StrongBiometry),
        )
        assertTrue(denied.isFailure)
        assertIs<KeyAccessDeniedException>(denied.exceptionOrNull())

        val attested = vault.readProtectedSecret(appBoundRef, appBoundPolicy, setOf(KeyProtection.AppBound))
        assertIs<KeyAccessDeniedException>(attested.exceptionOrNull())
    }

    @Test
    fun interactiveTierRequiresFreshGateAndExactStoredHandle() = runTest {
        val vault = StubTieredVault()
        val ref = SecretRef.keystore("app", "secret")
        val policy = KeyProtectionPolicy(KeyProtection.StrongBiometry)
        val handle = policy.toHandle(ref)
        vault.writeSecret(handle, Secret(byteArrayOf(9)))
        val claimed = setOf(KeyProtection.StrongBiometry)
        assertTrue(vault.readProtectedSecret(ref, policy, claimed).isFailure)
        val weaker = KeyProtectionPolicy(KeyProtection.AfterFirstUnlock)
        assertTrue(vault.readProtectedSecret(ref, weaker, claimed).isFailure)
        val admitted = vault.readProtectedSecret(ref, policy, emptySet()) { protection, requested ->
            protection == KeyProtection.StrongBiometry && requested == handle
        }.getOrThrow()
        assertContentEquals(byteArrayOf(9), admitted.unsafeReveal())
        admitted.wipe()
        assertContentEquals(byteArrayOf(0), admitted.unsafeReveal())
    }
}
