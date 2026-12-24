package dev.shibasis.reaktor.crypto

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature

internal object SigningEngines {
    fun edFactory(): KeyFactory = KeyFactory.getInstance("Ed25519")

    fun edGenerator(): KeyPairGenerator = KeyPairGenerator.getInstance("Ed25519")

    fun signature(algorithm: SignatureAlgorithm): Signature = when (algorithm) {
        SignatureAlgorithm.ED25519 -> Signature.getInstance("Ed25519")
        SignatureAlgorithm.ES256 -> Signature.getInstance("SHA256withECDSAinP1363Format")
    }
}
