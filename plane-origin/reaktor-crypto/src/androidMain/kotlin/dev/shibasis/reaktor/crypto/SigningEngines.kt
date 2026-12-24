package dev.shibasis.reaktor.crypto

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature

/** The supported Android API range lacks uniform Ed25519 and P1363 providers. Keep this provider local. */
internal object SigningEngines {
    private val provider = BouncyCastleProvider()

    fun edFactory(): KeyFactory = KeyFactory.getInstance("Ed25519", provider)

    fun edGenerator(): KeyPairGenerator = KeyPairGenerator.getInstance("Ed25519", provider)

    fun signature(algorithm: SignatureAlgorithm): Signature = when (algorithm) {
        SignatureAlgorithm.ED25519 -> Signature.getInstance("Ed25519", provider)
        SignatureAlgorithm.ES256 -> Signature.getInstance("SHA256withPLAIN-ECDSA", provider)
    }
}
