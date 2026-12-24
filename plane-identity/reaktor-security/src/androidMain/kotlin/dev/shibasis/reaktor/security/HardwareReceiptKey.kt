package dev.shibasis.reaktor.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import dev.shibasis.reaktor.secrets.KeyHandle
import dev.shibasis.reaktor.secrets.SecretAccessTier
import dev.shibasis.reaktor.secrets.SecretProvider
import dev.shibasis.reaktor.secrets.SecretRef
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** Android 11+ ES256 signing. App-UID custody and per-use biometric custody have disjoint aliases. */
class HardwareReceiptKey(val handle: KeyHandle) {
    private val alias = "receipt:${handle.tier.name}:${handle.vaultKey}"
    private val biometric = handle.tier == SecretAccessTier.StrongBiometry

    init {
        require(handle.ref.provider == SecretProvider.Keystore && handle.ref.version != SecretRef.LATEST_VERSION)
        require(biometric || handle.tier == SecretAccessTier.AppBound)
        require(handle.hardwareBacked && !handle.exportable)
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Strong biometric key policy unavailable" }
    }

    /** Explicit enrollment only. A lost key needs a new version and a new public pin. */
    fun enroll(): PublicKey = synchronized(enrollmentLock) {
        check(!store().containsAlias(alias)) { "Receipt generation already provisioned" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(biometric)
        if (biometric) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            spec.setInvalidatedByBiometricEnrollment(true)
        }
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec.build())
            generateKeyPair()
        }
        requireHardware(pair.private)
        pair.public
    }

    suspend fun sign(
        pinned: PublicKey,
        message: ByteArray,
        authenticate: suspend (Signature) -> Signature? = { null },
    ): ByteArray {
        val payload = message.copyOf()
        val store = store()
        check(store.getCertificate(alias)?.publicKey?.encoded?.contentEquals(pinned.encoded) == true) {
            "Receipt key missing or changed"
        }
        val key = checkNotNull(store.getKey(alias, null) as? PrivateKey)
        requireHardware(key)
        val operation = Signature.getInstance(ALGORITHM).apply { initSign(key) }
        if (biometric) {
            check(authenticate(operation) === operation) { "Hardware presence denied" }
        }
        operation.update(payload)
        val signature = operation.sign()
        check(Signature.getInstance(ALGORITHM).run {
            initVerify(pinned)
            update(payload)
            verify(signature)
        }) { "Receipt signature verification failed" }
        return signature
    }

    private fun requireHardware(key: PrivateKey) {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val info = KeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java)
        check(key.encoded == null && info.isInsideSecureHardware && info.isUserAuthenticationRequired == biometric)
        check(info.keySize == 256 && info.origin == KeyProperties.ORIGIN_GENERATED)
        if (!biometric) return
        check(info.isUserAuthenticationRequirementEnforcedBySecureHardware)
        check(info.userAuthenticationType == KeyProperties.AUTH_BIOMETRIC_STRONG)
        check(info.userAuthenticationValidityDurationSeconds <= 0 && info.isInvalidatedByBiometricEnrollment)
    }

    private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private companion object {
        val enrollmentLock = Any()
        const val PROVIDER = "AndroidKeyStore"
        const val ALGORITHM = "SHA256withECDSA"
    }
}
