package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.crypto.crypto
import java.security.MessageDigest
import java.util.Base64

/**
 * RFC 7636 PKCE S256 verifier/challenge pair. [toString] redacts [verifier].
 */
data class PkcePair(
    val verifier: String,
    val challenge: String,
    val method: String = PkceS256.METHOD,
) {
    init {
        require(PkceS256.isValidVerifier(verifier)) {
            "PKCE verifier must be 43..128 RFC 7636 unreserved characters"
        }
        require(method == PkceS256.METHOD) { "Only PKCE method '${PkceS256.METHOD}' is permitted" }
        require(challenge.length == PkceS256.CHALLENGE_LENGTH) { "Invalid S256 challenge length" }
    }

    override fun toString(): String = "PkcePair(verifier=[REDACTED], challenge=$challenge, method=$method)"
}

/**
 * Generates and verifies RFC 7636 PKCE `S256` code verifiers and challenges.
 */
object PkceS256 {
    const val METHOD: String = "S256"
    const val CHALLENGE_LENGTH: Int = 43
    private const val MIN_ENTROPY_BYTES: Int = 32
    private const val MAX_ENTROPY_BYTES: Int = 96
    private const val DEFAULT_ENTROPY_BYTES: Int = 48
    private val VERIFIER_REGEX = Regex("^[A-Za-z0-9._~-]{43,128}$")
    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    fun isValidVerifier(verifier: String): Boolean = VERIFIER_REGEX.matches(verifier)

    suspend fun generate(entropyBytes: Int = DEFAULT_ENTROPY_BYTES): PkcePair {
        require(entropyBytes in MIN_ENTROPY_BYTES..MAX_ENTROPY_BYTES) {
            "PKCE entropy must be in $MIN_ENTROPY_BYTES..$MAX_ENTROPY_BYTES bytes"
        }
        val verifier = encoder.encodeToString(crypto().randomBytes(entropyBytes))
        return fromVerifier(verifier)
    }

    suspend fun fromVerifier(verifier: String): PkcePair {
        require(isValidVerifier(verifier)) {
            "PKCE verifier must be 43..128 RFC 7636 unreserved characters"
        }
        val digest = crypto().sha256(verifier.encodeToByteArray())
        return PkcePair(verifier = verifier, challenge = encoder.encodeToString(digest), method = METHOD)
    }

    suspend fun verify(verifier: String, expectedChallenge: String): Boolean {
        if (!isValidVerifier(verifier) || expectedChallenge.length != CHALLENGE_LENGTH) return false
        val derived = fromVerifier(verifier).challenge
        return MessageDigest.isEqual(derived.encodeToByteArray(), expectedChallenge.encodeToByteArray())
    }
}
