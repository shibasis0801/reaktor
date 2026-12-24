package dev.shibasis.reaktor.crypto

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

internal object JcaSigning {
    fun generateKeyPair(algorithm: SignatureAlgorithm, random: SecureRandom): SigningKeyPair {
        val generator = when (algorithm) {
            SignatureAlgorithm.ED25519 -> SigningEngines.edGenerator()

            SignatureAlgorithm.ES256 -> KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"), random)
            }
        }
        val pair = generator.generateKeyPair()
        return algorithm.encodedPair(pair.public.encoded, pair.private.encoded)
    }

    fun sign(
        algorithm: SignatureAlgorithm,
        privateKey: PrivateKey,
        message: ByteArray,
        random: SecureRandom,
    ): SignatureBytes {
        val pkcs8 = algorithm.pkcs8(privateKey.bytes)
        val key = keyFactory(algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val signer = SigningEngines.signature(algorithm)
        signer.initSign(key, random)
        signer.update(message)
        return algorithm.canonicalSignature(signer.sign())
    }

    fun verify(
        algorithm: SignatureAlgorithm,
        publicKey: PublicKey,
        message: ByteArray,
        signature: SignatureBytes,
    ): Boolean {
        if (!algorithm.accepts(signature.bytes)) return false
        return try {
            val spki = algorithm.spki(publicKey.bytes)
            val key = keyFactory(algorithm).generatePublic(X509EncodedKeySpec(spki))
            val verifier = SigningEngines.signature(algorithm)
            verifier.initVerify(key)
            verifier.update(message)
            verifier.verify(signature.bytes)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun keyFactory(algorithm: SignatureAlgorithm): KeyFactory = when (algorithm) {
        SignatureAlgorithm.ED25519 -> SigningEngines.edFactory()
        SignatureAlgorithm.ES256 -> KeyFactory.getInstance("EC")
    }
}
