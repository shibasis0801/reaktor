package dev.shibasis.reaktor.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Clock

class AndroidPlatformSecretBox(private val keyAlias: String) : PlatformSecretBox {
    @Volatile
    private var cachedKey: SecretKey? = null

    private class SessionDataKey(
        val key: SecretKeySpec,
        val wrapIv: ByteArray,
        val wrapped: ByteArray,
    )

    @Volatile
    private var cachedSessionKey: SessionDataKey? = null
    private val unwrappedSessionKeys = LinkedHashMap<String, SecretKeySpec>(8, 0.75f, true)

    init { require(keyAlias.isNotBlank() && keyAlias.length <= 256) }

    private fun key(create: Boolean = true): SecretKey {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey?.let { return@synchronized it }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(keyAlias, null) as? SecretKey)?.let {
                cachedKey = it
                return@synchronized it
            }
            check(create && !store.containsAlias(keyAlias)) { "The protected root key is unavailable" }
            val generated = generateKey(strongBox = false)
            cachedKey = generated
            generated
        }
    }

    private fun generateKey(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
        if (Build.VERSION.SDK_INT >= 28) {
            spec.setUnlockedDeviceRequired(false)
            spec.setIsStrongBoxBacked(strongBox)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec.build())
            generateKey()
        }
    }

    private suspend fun <T> withKeystoreRetry(block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (isKeyInvalidated(error)) {
                    clearCachedKey()
                    throw error
                }
                if (attempt >= RetryDelaysMs.size || !isTransientKeystoreError(error)) {
                    throw error
                }
                clearCachedKey()
                delay(RetryDelaysMs[attempt])
                attempt++
            }
        }
    }

    private fun clearCachedKey() {
        synchronized(keyLock) {
            cachedKey = null
            cachedSessionKey = null
            unwrappedSessionKeys.clear()
        }
    }

    private fun sessionKeyWrapAad(): ByteArray = "reaktor-secret-box:v3:$keyAlias".encodeToByteArray()

    private fun cacheKey(wrapIv: ByteArray, wrapped: ByteArray): String =
        (wrapIv + wrapped).joinToString("") { byte ->
            val v = byte.toInt() and 0xff
            ((v ushr 4).toString(16)) + ((v and 0x0f).toString(16))
        }

    private suspend fun sessionDataKey(): SessionDataKey {
        cachedSessionKey?.let { return it }
        val raw = ByteArray(32).also(random::nextBytes)
        val (wrapIv, wrapped) = withKeystoreRetry {
            val wrap = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            require(wrap.iv.size == NonceSize)
            wrap.updateAAD(sessionKeyWrapAad())
            wrap.iv to wrap.doFinal(raw)
        }
        val spec = SecretKeySpec(raw, "AES")
        raw.fill(0)
        val entry = SessionDataKey(spec, wrapIv, wrapped)
        return synchronized(keyLock) {
            cachedSessionKey ?: entry.also {
                cachedSessionKey = it
                unwrappedSessionKeys[cacheKey(it.wrapIv, it.wrapped)] = it.key
            }
        }
    }

    private suspend fun unwrapSessionDataKey(wrapIv: ByteArray, wrapped: ByteArray): SecretKeySpec {
        val lookup = cacheKey(wrapIv, wrapped)
        synchronized(keyLock) { unwrappedSessionKeys[lookup] }?.let { return it }
        val raw = withKeystoreRetry {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, wrapIv))
                updateAAD(sessionKeyWrapAad())
            }.doFinal(wrapped)
        }
        val spec = SecretKeySpec(raw, "AES")
        raw.fill(0)
        return synchronized(keyLock) {
            while (unwrappedSessionKeys.size >= MaxCachedSessionKeys) {
                unwrappedSessionKeys.remove(unwrappedSessionKeys.keys.first())
            }
            unwrappedSessionKeys[lookup] = spec
            spec
        }
    }

    private fun isKeyInvalidated(error: Throwable): Boolean = causeChain(error).any { cause ->
        cause is InvalidKeyException ||
            cause is UnrecoverableKeyException ||
            cause::class.simpleName == "KeyPermanentlyInvalidatedException"
    }

    private fun isTransientKeystoreError(error: Throwable): Boolean = causeChain(error).any { cause ->
        cause is ProviderException
    }

    private fun causeChain(error: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = error
        repeat(6) {
            val next = current ?: return chain
            chain += next
            current = next.cause
        }
        return chain
    }

    override suspend fun seal(
        recordType: SecretRecordType,
        recordId: String,
        plaintext: ByteArray,
        aad: ByteArray,
        options: SecretAccessOptions,
    ): SealedSecret = withContext(Dispatchers.IO) {
        require(!options.requireUserPresence) { "This key is configured for background access" }
        require(plaintext.size <= 64 * 1024 * 1024)
        val nonce = ByteArray(NonceSize).also(random::nextBytes)
        val header = SealedSecret(
            3,
            SessionWrappedAlgorithm,
            keyAlias,
            nonce,
            byteArrayOf(),
            Clock.System.now().toEpochMilliseconds(),
        )
        val context = secretAad(recordType, recordId, aad, header)
        val session = sessionDataKey()
        val body = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, session.key, GCMParameterSpec(128, nonce))
            updateAAD(context)
        }.doFinal(plaintext)
        header.copy(ciphertext = session.wrapIv + session.wrapped + body)
    }

    override suspend fun open(
        recordType: SecretRecordType,
        recordId: String,
        sealed: SealedSecret,
        aad: ByteArray,
        options: SecretAccessOptions,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(!options.requireUserPresence) { "This key is configured for background access" }
        require(sealed.keyAlias == keyAlias && sealed.nonce.size == NonceSize)
        val context = secretAad(recordType, recordId, aad, sealed)
        if (sealed.version == 1) {
            require(sealed.algorithm == "AES-256-GCM" && sealed.ciphertext.size in 16..(64 * 1024 * 1024 + 16))
            return@withContext withKeystoreRetry {
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, sealed.nonce))
                    updateAAD(context)
                }.doFinal(sealed.ciphertext)
            }
        }
        if (sealed.version == 3) {
            require(sealed.algorithm == SessionWrappedAlgorithm)
            val minWrappedCiphertext = NonceSize + WrappedKeySize + 16
            val maxWrappedCiphertext = minWrappedCiphertext + 64 * 1024 * 1024
            require(sealed.ciphertext.size in minWrappedCiphertext..maxWrappedCiphertext)
            val wrapIv = sealed.ciphertext.copyOfRange(0, NonceSize)
            val wrapped = sealed.ciphertext.copyOfRange(NonceSize, NonceSize + WrappedKeySize)
            val dataKey = unwrapSessionDataKey(wrapIv, wrapped)
            return@withContext Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, sealed.nonce))
                updateAAD(context)
            }.doFinal(
                sealed.ciphertext,
                NonceSize + WrappedKeySize,
                sealed.ciphertext.size - NonceSize - WrappedKeySize,
            )
        }
        require(sealed.version == 2 && sealed.algorithm == WrappedAlgorithm)
        val minWrappedCiphertext = NonceSize + WrappedKeySize + 16
        val maxWrappedCiphertext = minWrappedCiphertext + 64 * 1024 * 1024
        require(sealed.ciphertext.size in minWrappedCiphertext..maxWrappedCiphertext)
        val dataKey = withKeystoreRetry {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(
                    Cipher.DECRYPT_MODE,
                    key(create = false),
                    GCMParameterSpec(128, sealed.ciphertext.copyOfRange(0, NonceSize)),
                )
                updateAAD(context)
            }.doFinal(sealed.ciphertext, NonceSize, WrappedKeySize)
        }
        try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(128, sealed.nonce))
                updateAAD(context)
            }.doFinal(
                sealed.ciphertext,
                NonceSize + WrappedKeySize,
                sealed.ciphertext.size - NonceSize - WrappedKeySize,
            )
        } finally {
            dataKey.fill(0)
        }
    }

    override suspend fun deleteRoot() = withContext(Dispatchers.IO) {
        synchronized(keyLock) {
            cachedKey = null
            cachedSessionKey = null
            unwrappedSessionKeys.clear()
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        }
    }

    private companion object {
        val keyLock = Any()
        val random = SecureRandom()
        val RetryDelaysMs = longArrayOf(40L, 100L)
        const val NonceSize = 12
        const val WrappedKeySize = 48
        const val MaxCachedSessionKeys = 8
        const val WrappedAlgorithm = "AES-256-GCM/WRAPPED-DATA-KEY"
        const val SessionWrappedAlgorithm = "AES-256-GCM/SESSION-WRAPPED-DATA-KEY"
    }
}

