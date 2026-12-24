package dev.shibasis.reaktor.auth.db

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Mobile hosts install an OS-protected store before creating their auth graph. */
interface AuthSecretStore {
    suspend fun read(): String?
    suspend fun write(value: String)
}

var Feature.AuthSecrets by CreateSlot<AuthSecretStore>()

@Serializable
data class AuthSecrets(
    val context: AuthContext? = null,
    val accessToken: String? = null,
    val expiresAt: Long? = null,
    val refreshToken: String? = null,
) {
    fun isEmpty(): Boolean = context == null && accessToken == null && expiresAt == null && refreshToken == null

    override fun toString(): String =
        "AuthSecrets(principal=${context?.principal?.id}, expiresAt=$expiresAt, credentials=<redacted>)"
}

/**
 * One storage boundary for adapters, graph hydration and development fixtures.
 * Protected hosts never write credentials back to the general object database.
 */
class AuthObjectStore(
    private val database: ObjectDatabase,
    private val secrets: AuthSecretStore? = Feature.AuthSecrets,
) {
    private val store = database.store("auth")

    suspend fun readSession(): AuthSecrets? = read().takeUnless(AuthSecrets::isEmpty)

    suspend fun getContext(): AuthContext? = read().context
    suspend fun setContext(context: AuthContext) = update { it.copy(context = context) }

    suspend fun getAccessToken(): String? = read().accessToken
    suspend fun setAccessToken(token: String) = update { it.copy(accessToken = token) }

    suspend fun getAccessTokenExpiresAtEpochMillis(): Long? = read().expiresAt
    suspend fun setAccessTokenExpiresAtEpochMillis(epochMillis: Long) = update { it.copy(expiresAt = epochMillis) }
    suspend fun clearAccessTokenExpiresAtEpochMillis() = update { it.copy(expiresAt = null) }

    suspend fun getRefreshToken(): String? = read().refreshToken
    suspend fun setRefreshToken(token: String) = update { it.copy(refreshToken = token) }

    /** A fresh login can replace an unreadable old record without decrypting it first. */
    suspend fun setSession(context: AuthContext, accessToken: String, refreshToken: String?, expiresAt: Long?) =
        mutex.withLock { write(AuthSecrets(context, accessToken, expiresAt, refreshToken)) }

    suspend fun setTokens(accessToken: String, refreshToken: String?, expiresAt: Long?) = update {
        it.copy(accessToken = accessToken, refreshToken = refreshToken ?: it.refreshToken, expiresAt = expiresAt)
    }

    internal suspend fun setTokensPreservingInMemory(
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long?,
    ): Boolean = mutex.withLock {
        val current = readLocked()
        val next = current.copy(
            accessToken = accessToken,
            refreshToken = refreshToken ?: current.refreshToken,
            expiresAt = expiresAt,
        )
        var failure: Throwable? = null
        repeat(2) { attempt ->
            try {
                write(next)
                return@withLock true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                failure = error
                if (attempt == 0) delay(50L)
            }
        }
        if (secrets != null) {
            cachedSecretStore = secrets
            cachedSecrets = next
            cacheLoaded = true
        }
        Logger.e(failure) { "Failed to persist rotated auth tokens after retry; retaining rotated session in memory" }
        false
    }

    suspend fun clear() = mutex.withLock { write(AuthSecrets()) }

    private suspend fun read(): AuthSecrets = mutex.withLock { readLocked() }

    private suspend fun update(change: (AuthSecrets) -> AuthSecrets) = mutex.withLock {
        write(change(readLocked()))
    }

    private suspend fun readLocked(): AuthSecrets {
        val protected = secrets ?: return readLegacy()
        if (cacheLoaded && cachedSecretStore === protected) {
            if (legacyClearedDatabase !== database) {
                store.clear()
                legacyClearedDatabase = database
            }
            return cachedSecrets ?: AuthSecrets()
        }
        return try {
            val encoded = protected.read()
            if (encoded != null) {
                val value = json.decodeFromString<AuthSecrets>(encoded)
                if (legacyClearedDatabase !== database) {
                    store.clear()
                    legacyClearedDatabase = database
                }
                cacheLocked(protected, value)
                value
            } else {
                val legacy = readLegacy()
                protected.write(json.encodeToString(AuthSecrets.serializer(), legacy))
                store.clear()
                legacyClearedDatabase = database
                cacheLocked(protected, legacy)
                legacy
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!isPermanentCorruption(error)) throw error
            Logger.w(error) { "Protected auth session is permanently unreadable; resetting local auth store" }
            val empty = AuthSecrets()
            runCatchingCancellable { protected.write(json.encodeToString(AuthSecrets.serializer(), empty)) }
            runCatchingCancellable { store.clear() }
            legacyClearedDatabase = database
            cacheLocked(protected, empty)
            empty
        }
    }

    private suspend fun readLegacy() = AuthSecrets(
        context = store.state<AuthContext>("context").refresh()?.value,
        accessToken = store.state<String>("access_token").refresh()?.value,
        expiresAt = store.state<Long>("access_token_expires_at_epoch_millis").refresh()?.value,
        refreshToken = store.state<String>("refresh_token").refresh()?.value,
    )

    private suspend fun write(value: AuthSecrets) {
        if (secrets != null) {
            try {
                secrets.write(json.encodeToString(AuthSecrets.serializer(), value))
                store.clear()
                legacyClearedDatabase = database
                cacheLocked(secrets, value)
            } catch (error: Throwable) {
                if (cachedSecretStore === secrets) {
                    cachedSecrets = null
                    cacheLoaded = false
                }
                throw error
            }
            return
        }
        legacyClearedDatabase = null
        value.context?.let { store.put("context", it) } ?: store.delete("context")
        value.accessToken?.let { store.put("access_token", it) } ?: store.delete("access_token")
        value.expiresAt?.let { store.put("access_token_expires_at_epoch_millis", it) }
            ?: store.delete("access_token_expires_at_epoch_millis")
        value.refreshToken?.let { store.put("refresh_token", it) } ?: store.delete("refresh_token")
    }

    private fun cacheLocked(secretStore: AuthSecretStore, value: AuthSecrets) {
        cachedSecretStore = secretStore
        cachedSecrets = value
        cacheLoaded = true
    }

    private fun isPermanentCorruption(error: Throwable): Boolean {
        var current: Throwable? = error
        repeat(4) {
            val item = current ?: return false
            val message = item.message.orEmpty()
            if (TransientLockMarkers.any { message.contains(it, ignoreCase = true) }) return false
            val name = item::class.simpleName.orEmpty()
            if (item is SerializationException || item is IllegalArgumentException) return true
            if (name in PermanentCryptoExceptions) return true
            if (PermanentCorruptionMarkers.any { message.contains(it, ignoreCase = true) }) return true
            current = item.cause
        }
        return false
    }

    private companion object {
        val mutex = Mutex()
        val json = Json { ignoreUnknownKeys = true }
        var cachedSecretStore: AuthSecretStore? = null
        var cachedSecrets: AuthSecrets? = null
        var cacheLoaded = false
        var legacyClearedDatabase: ObjectDatabase? = null
        val TransientLockMarkers = listOf("-25308", "InteractionNotAllowed", "UserNotAuthenticated")
        val PermanentCryptoExceptions = setOf(
            "AEADBadTagException",
            "BadPaddingException",
            "IllegalBlockSizeException",
            "KeyPermanentlyInvalidatedException",
            "InvalidKeyException",
            "UnrecoverableKeyException",
            "UnrecoverableEntryException",
        )
        val PermanentCorruptionMarkers = listOf(
            "Protected auth session key is unavailable",
            "Unsupported protected auth record",
            "Tag mismatch",
            "Key permanently invalidated",
        )
    }
}
