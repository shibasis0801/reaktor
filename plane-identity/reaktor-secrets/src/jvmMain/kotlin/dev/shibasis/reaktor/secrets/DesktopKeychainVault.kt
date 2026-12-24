package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import java.util.concurrent.ConcurrentHashMap

/** Backends must compare the persisted handle and fetch its bytes in the same operation. */
interface DesktopKeychainBackend {
    val backendName: String

    suspend fun handle(ref: SecretRef): KeyHandle?

    suspend fun read(handle: KeyHandle): ByteArray?

    suspend fun write(handle: KeyHandle, value: ByteArray)

    suspend fun delete(handle: KeyHandle)

    suspend fun accounts(service: String): Set<String>
}

/** Session-only fixture for exercising unlock delegates without provisioning system credentials. */
class MemoryKeychainBackend(
    override val backendName: String = "In-memory desktop keychain",
) : DesktopKeychainBackend {
    private class Stored(val bytes: ByteArray, val handle: KeyHandle)

    private val store = ConcurrentHashMap<SecretRef, Stored>()

    override suspend fun handle(ref: SecretRef): KeyHandle? = store[ref]?.handle

    override suspend fun read(handle: KeyHandle): ByteArray? {
        var result: ByteArray? = null
        store.computeIfPresent(handle.ref) { _, record ->
            check(record.handle == handle) { "Key protection changed" }
            result = record.bytes.copyOf()
            record
        }
        return result
    }

    override suspend fun write(handle: KeyHandle, value: ByteArray) {
        store.compute(handle.ref) { _, previous ->
            check(previous == null || previous.handle == handle) { "Key protection changed" }
            previous?.bytes?.fill(0)
            Stored(value.copyOf(), handle)
        }
    }

    override suspend fun delete(handle: KeyHandle) {
        store.computeIfPresent(handle.ref) { _, record ->
            check(record.handle == handle) { "Key protection changed" }
            record.bytes.fill(0)
            null
        }
    }

    override suspend fun accounts(service: String): Set<String> =
        store.keys.filter { it.namespace == service }.mapTo(LinkedHashSet()) { it.uri }

    fun tierOf(service: String, account: String): SecretAccessTier? =
        SecretRef.parse(account).takeIf { it.namespace == service }?.let { store[it]?.handle?.tier }
}

/** The untyped DeviceVault API can only address background credentials. */
class DesktopKeychainVault(
    val serviceName: String,
    private val backend: DesktopKeychainBackend,
    private val defaultGate: suspend (SecretAccessTier, KeyHandle) -> Boolean = { _, _ -> false },
) : TieredVault {
    init {
        SecretRef.keychain(serviceName, "validation")
        require(serviceName.length <= 256)
    }

    override val backendName: String get() = backend.backendName

    private fun local(ref: SecretRef): SecretRef {
        require(ref.provider == SecretProvider.Keychain && ref.namespace == serviceName) {
            "Reference outside keychain service"
        }
        return ref
    }

    private fun resolve(key: String): SecretRef =
        if ("://" in key) local(SecretRef.parse(key)) else SecretRef.keychain(serviceName, key)

    private fun background(key: String) = KeyHandle(resolve(key), SecretAccessTier.AfterFirstUnlock)

    override suspend fun read(key: String): ByteArray? = backend.read(background(key))

    override suspend fun write(key: String, value: ByteArray) = backend.write(background(key), value)

    override suspend fun delete(key: String) = backend.delete(background(key))

    override suspend fun keys(): Set<String> = backend.accounts(serviceName)

    override suspend fun writeSecret(handle: KeyHandle, secret: Secret<ByteArray>) {
        local(handle.ref)
        require(handle.tier != SecretAccessTier.AppBound) { "App-bound keys are operation-only" }
        secret.reveal { backend.write(handle, it) }
    }

    override suspend fun readSecret(
        handle: KeyHandle,
        presenceGate: suspend (SecretAccessTier, KeyHandle) -> Boolean,
    ): Result<Secret<ByteArray>> = runCatchingCancellable {
        if (handle.tier == SecretAccessTier.AppBound || backend.handle(local(handle.ref)) != handle) {
            throw SecurityException("Key handle unavailable for byte access")
        }
        if (handle.tier.requiresInteractivePresence && !presenceGate(handle.tier, handle)) {
            throw SecurityException("Interactive presence denied")
        }
        Secret(backend.read(handle) ?: throw NoSuchElementException("Keychain record unavailable"))
    }

    suspend fun readSecretWithDefaultGate(handle: KeyHandle): Result<Secret<ByteArray>> =
        readSecret(handle, defaultGate)

    override suspend fun handleOf(vaultKey: String): KeyHandle? = backend.handle(resolve(vaultKey))
}
