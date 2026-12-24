package dev.shibasis.reaktor.secrets

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Multi-key credential vault backed by AndroidKeyStore AES-256-GCM.
 * Each key is encrypted with a fresh random IV and key-scoped AAD; the master key never leaves AndroidKeyStore.
 */
class AndroidKeystoreVault(
    context: Context,
    private val namespace: String = DEFAULT_NAMESPACE,
) : DeviceVault {
    override val backendName: String = "Android Keystore"

    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("reaktor_vault_$namespace", Context.MODE_PRIVATE)
    private val alias = "${app.packageName}.reaktor.vault.$namespace.v1"

    override suspend fun read(key: String): ByteArray? = withContext(Dispatchers.IO) {
        val encoded = preferences.getString(key, null) ?: return@withContext null
        val parts = encoded.split(':')
        require(parts.size == 3 && parts[0] == VERSION_PREFIX) { "Unsupported encrypted vault entry." }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            masterKey(create = false),
            GCMParameterSpec(GCM_TAG_BITS, Base64.decode(parts[1], Base64.NO_WRAP)),
        )
        cipher.updateAAD("$alias:$key".encodeToByteArray())
        cipher.doFinal(Base64.decode(parts[2], Base64.NO_WRAP))
    }

    override suspend fun write(key: String, value: ByteArray): Unit = withContext(Dispatchers.IO) {
        require(key.isNotBlank()) { "Vault key must not be blank." }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey(create = true))
        cipher.updateAAD("$alias:$key".encodeToByteArray())
        val encrypted = cipher.doFinal(value)
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(preferences.edit().putString(key, "$VERSION_PREFIX:$iv:$body").commit()) {
            "Could not save credential in Android Keystore vault."
        }
    }

    override suspend fun delete(key: String): Unit = withContext(Dispatchers.IO) {
        check(preferences.edit().remove(key).commit()) { "Could not delete credential from Android Keystore vault." }
    }

    override suspend fun keys(): Set<String> = withContext(Dispatchers.IO) {
        preferences.all.keys.toSet()
    }

    private fun masterKey(create: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "Android Keystore master key is missing." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(AES_KEY_BITS)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val DEFAULT_NAMESPACE = "default"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION_PREFIX = "v1"
        const val AES_KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}
