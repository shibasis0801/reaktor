package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.auth.CredentialStore
import dev.shibasis.reaktor.auth.MacKeychainCredentialStore
import dev.shibasis.reaktor.secrets.DesktopKeychainBackend
import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.SecretAccessTier
import dev.shibasis.reaktor.secrets.SecretProvider
import dev.shibasis.reaktor.secrets.SecretRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Generic passwords provide device-only background storage. Hardware keys must use a signing provider. */
class MacOsKeychainBackend internal constructor(
    private val service: String,
    private val credentials: CredentialStore,
) : DesktopKeychainBackend {
    constructor(service: String) : this(service, MacKeychainCredentialStore(service))

    override val backendName = "macOS Keychain"
    private val known = ConcurrentHashMap.newKeySet<String>()

    private fun account(handle: KeyHandle): String {
        require(handle.ref.provider == SecretProvider.Keychain && handle.ref.namespace == service)
        require(handle == KeyHandle(handle.ref, SecretAccessTier.AfterFirstUnlock)) {
            "The credential store cannot enforce this protection"
        }
        return "vault-v2:${handle.vaultKey}"
    }

    override suspend fun handle(ref: SecretRef): KeyHandle? {
        val handle = KeyHandle(ref, SecretAccessTier.AfterFirstUnlock)
        val copy = read(handle) ?: return null
        copy.fill(0)
        return handle
    }

    override suspend fun read(handle: KeyHandle): ByteArray? = withContext(Dispatchers.IO) {
        credentials.read(account(handle))?.also { known.add(handle.vaultKey) }
    }

    override suspend fun write(handle: KeyHandle, value: ByteArray): Unit = withContext(Dispatchers.IO) {
        credentials.write(account(handle), value)
        known.add(handle.vaultKey)
    }

    override suspend fun delete(handle: KeyHandle): Unit = withContext(Dispatchers.IO) {
        credentials.delete(account(handle))
        known.remove(handle.vaultKey)
    }

    override suspend fun accounts(service: String): Set<String> {
        require(service == this.service)
        return known.toSet()
    }
}
