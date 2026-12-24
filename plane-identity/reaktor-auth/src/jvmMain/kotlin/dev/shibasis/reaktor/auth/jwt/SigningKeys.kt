package dev.shibasis.reaktor.auth.jwt

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSSigner
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Holds asymmetric ES256 (EC P-256) signing keys for Reaktor-issued access tokens and publishes
 * the public JWKS for local/edge verification.
 *
 * Ephemeral key generation is refused by default; callers must supply a configured private P-256
 * JWK or explicitly opt into [allowEphemeral] in local/dev/test mode only.
 */
class SigningKeys(
    private val ecJwkJson: String,
    private val ecJwkPrevJson: String,
    private val allowEphemeral: Boolean = false,
) {
    private val log = LoggerFactory.getLogger(SigningKeys::class.java)

    val algorithm: JWSAlgorithm = JWSAlgorithm.ES256

    private val current: ECKey = resolveCurrentKey()

    private val previous: ECKey? =
        ecJwkPrevJson.takeIf { it.isNotBlank() }?.let { parseConfiguredKey(it, requirePrivate = false) }

    val kid: String get() = current.keyID

    val signer: JWSSigner = ECDSASigner(current)

    fun publicJwkSet(): JWKSet =
        JWKSet(listOfNotNull<JWK>(current.toPublicJWK(), previous?.toPublicJWK()))

    private fun resolveCurrentKey(): ECKey {
        if (ecJwkJson.isNotBlank()) return parseConfiguredKey(ecJwkJson, requirePrivate = true)
        check(allowEphemeral) {
            "reaktor.jwt.ec-jwk is not configured and ephemeral signing keys are refused. " +
                "Supply a private P-256 EC JWK in production."
        }
        log.warn(
            "reaktor.jwt.ec-jwk is not set — generating an EPHEMERAL ES256 signing key (dev/test only).",
        )
        return ECKeyGenerator(Curve.P_256)
            .keyID("rk-${UUID.randomUUID().toString().take(8)}")
            .keyUse(KeyUse.SIGNATURE)
            .algorithm(algorithm)
            .generate()
    }

    private fun parseConfiguredKey(rawJson: String, requirePrivate: Boolean): ECKey {
        val parsed = ECKey.parse(rawJson)
        require(parsed.curve == Curve.P_256) { "Signing key must use P-256 curve" }
        require(!parsed.keyID.isNullOrBlank()) { "Signing key must declare a non-blank kid" }
        if (requirePrivate) require(parsed.isPrivate) { "Active signing key must include private key material" }
        return parsed
    }

    companion object {
        fun ephemeralForTesting(): SigningKeys = SigningKeys("", "", allowEphemeral = true)
    }
}
