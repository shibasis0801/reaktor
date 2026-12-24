package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.crypto.ED25519_PUBLIC_KEY_BYTES
import dev.shibasis.reaktor.crypto.ED25519_SIGNATURE_BYTES
import dev.shibasis.reaktor.crypto.PublicKey
import dev.shibasis.reaktor.crypto.SignatureAlgorithm
import dev.shibasis.reaktor.crypto.SignatureBytes
import dev.shibasis.reaktor.crypto.crypto
import kotlinx.atomicfu.atomic

/**
 * Public verification key pinned in the app build for zero-trust release inspection.
 *
 * No private keys or shared secrets need to ship in release builds when using `"ed25519"`:
 * only the public key bytes (X.509 SPKI DER or raw 32-byte Ed25519 key) are embedded.
 */
data class AuthPublicKey(
    val keyId: String,
    val algorithm: String = Ed25519,
    val keyBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthPublicKey) return false
        return keyId == other.keyId && algorithm == other.algorithm && keyBytes.contentEquals(other.keyBytes)
    }

    override fun hashCode(): Int = 31 * (31 * keyId.hashCode() + algorithm.hashCode()) + keyBytes.contentHashCode()

    companion object {
        const val Ed25519 = "ed25519"
        const val HmacSha256 = "hmac-sha256"
    }
}

/** Raised when the platform CSPRNG fails; auth tokens and nonces must never fall back to weak PRNGs. */
class EntropyUnavailableException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private val Ed25519SpkiPrefix = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
)

internal fun extractRawEd25519PublicKey(key: ByteArray): ByteArray? = when {
    key.size == ED25519_PUBLIC_KEY_BYTES -> key
    key.size == ED25519_PUBLIC_KEY_BYTES + Ed25519SpkiPrefix.size &&
        Ed25519SpkiPrefix.indices.all { key[it] == Ed25519SpkiPrefix[it] } ->
        key.copyOfRange(Ed25519SpkiPrefix.size, key.size)
    else -> null
}

/** Platform cryptographic primitives for challenge generation and Ed25519 verification via `reaktor-crypto`. */
internal expect fun secureRandomBytes(length: Int): ByteArray
internal expect fun verifyEd25519SignatureSync(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean

internal suspend fun verifyEd25519Signature(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
): Boolean {
    val raw = extractRawEd25519PublicKey(publicKey) ?: return false
    if (signature.size != ED25519_SIGNATURE_BYTES) return false
    return crypto().verify(SignatureAlgorithm.ED25519, PublicKey(raw), message, SignatureBytes(signature))
}

/**
 * Zero-trust challenge-response authenticator for `ReleaseSafe` (or authenticated debug) sessions.
 *
 * Enforces:
 * - Fresh 32-byte random nonce per connection
 * - Strict 2-second challenge deadline
 * - Brute-force lockout (3 consecutive failures lock out new attempts for 30 seconds)
 */
class DevToolsAuthenticator(
    private val agentId: String,
    private val mode: DevToolsMode,
    private val allowedKeys: List<AuthPublicKey>,
    private val nowMillis: () -> Long,
    private val challengeTtlMillis: Long = DefaultChallengeTtlMillis,
    private val lockoutMillis: Long = DefaultLockoutMillis,
    private val maxFailuresBeforeLockout: Int = DefaultMaxFailures,
) {
    private val consecutiveFailures = atomic(0)
    private val lockedUntilMillis = atomic(0L)

    val required: Boolean get() = allowedKeys.isNotEmpty()

    fun isLockedOut(): Boolean = nowMillis() < lockedUntilMillis.value

    fun issueChallenge(): CarrierFrame.AuthChallenge = issueChallenge(::secureRandomBytes)

    internal fun issueChallenge(entropy: (Int) -> ByteArray): CarrierFrame.AuthChallenge {
        val nonce = entropy(NONCE_BYTES)
        if (nonce.size != NONCE_BYTES) {
            throw EntropyUnavailableException("CSPRNG returned ${nonce.size} bytes, expected $NONCE_BYTES")
        }
        val expiresAt = nowMillis() + challengeTtlMillis
        return CarrierFrame.AuthChallenge(
            agentId = agentId,
            mode = mode,
            nonceHex = nonce.toHex(),
            expiresAtMillis = expiresAt,
        )
    }

    suspend fun verify(challenge: CarrierFrame.AuthChallenge, response: CarrierFrame.AuthResponse): AuthVerification {
        val now = nowMillis()
        if (now < lockedUntilMillis.value) {
            return AuthVerification(false, "Authenticator temporarily locked out after repeated failures")
        }
        if (now > challenge.expiresAtMillis) {
            return recordFailure("Authentication challenge expired")
        }
        val key = allowedKeys.firstOrNull { it.keyId == response.keyId }
            ?: return recordFailure("Unknown key '${response.keyId}'")
        val sigBytes = response.signatureHex.fromHexOrNull()
            ?: return recordFailure("Malformed signature encoding")
        val payload = canonicalChallengePayload(challenge).encodeToByteArray()
        val ok = when (key.algorithm.lowercase()) {
            AuthPublicKey.Ed25519 -> verifyEd25519Signature(key.keyBytes, payload, sigBytes)
            AuthPublicKey.HmacSha256 -> {
                val expected = DevToolsSha256.hmacSha256(key.keyBytes, payload)
                DevToolsSha256.constantTimeEquals(expected, sigBytes)
            }
            else -> false
        }
        if (!ok) return recordFailure("Signature verification failed")
        consecutiveFailures.value = 0
        return AuthVerification(true, "Authenticated as ${key.keyId}")
    }

    private fun recordFailure(reason: String): AuthVerification {
        val count = consecutiveFailures.incrementAndGet()
        if (count >= maxFailuresBeforeLockout) {
            lockedUntilMillis.value = nowMillis() + lockoutMillis
            consecutiveFailures.value = 0
        }
        return AuthVerification(false, reason)
    }

    companion object {
        private const val NONCE_BYTES = 32
        const val DefaultChallengeTtlMillis: Long = 2_000L
        const val DefaultLockoutMillis: Long = 30_000L
        const val DefaultMaxFailures: Int = 3
        const val DefaultWakeMaxSkewMillis: Long = 60_000L

        fun canonicalChallengePayload(challenge: CarrierFrame.AuthChallenge): String =
            "reaktor-devtools-auth-v1|${challenge.agentId}|${challenge.mode.name}|${challenge.nonceHex}|${challenge.expiresAtMillis}"

        fun canonicalWakePayload(applicationId: String, timestampMillis: Long): String =
            "reaktor-devtools-wake-v1|$applicationId|$timestampMillis"

        fun signHmacSha256(keyId: String, keyBytes: ByteArray, challenge: CarrierFrame.AuthChallenge): CarrierFrame.AuthResponse {
            val sig = DevToolsSha256.hmacSha256(keyBytes, canonicalChallengePayload(challenge).encodeToByteArray())
            return CarrierFrame.AuthResponse(keyId = keyId, signatureHex = sig.toHex())
        }

        /**
         * Verifies a signed wake token (delivered over Android `am broadcast` or iOS deep link)
         * against [allowedKeys] and [nowMillis] within [maxSkewMillis].
         */
        fun verifyWake(
            applicationId: String,
            timestampMillis: Long,
            keyId: String,
            signatureHex: String,
            allowedKeys: List<AuthPublicKey>,
            nowMillis: Long,
            maxSkewMillis: Long = DefaultWakeMaxSkewMillis,
        ): AuthVerification {
            if (allowedKeys.isEmpty()) {
                return AuthVerification(false, "No authorized public keys configured")
            }
            val skew = kotlin.math.abs(nowMillis - timestampMillis)
            if (skew > maxSkewMillis) {
                return AuthVerification(false, "Wake token expired or outside clock skew window")
            }
            val key = allowedKeys.firstOrNull { it.keyId == keyId }
                ?: return AuthVerification(false, "Unknown wake key '$keyId'")
            val sigBytes = signatureHex.trim().fromHexOrNull()
                ?: return AuthVerification(false, "Malformed wake signature encoding")
            val payload = canonicalWakePayload(applicationId, timestampMillis).encodeToByteArray()
            val ok = when (key.algorithm.lowercase()) {
                AuthPublicKey.Ed25519 -> verifyEd25519SignatureSync(key.keyBytes, payload, sigBytes)
                AuthPublicKey.HmacSha256 -> {
                    val expected = DevToolsSha256.hmacSha256(key.keyBytes, payload)
                    DevToolsSha256.constantTimeEquals(expected, sigBytes)
                }
                else -> false
            }
            return if (ok) AuthVerification(true, "Wake authorized for ${key.keyId}")
            else AuthVerification(false, "Wake signature verification failed")
        }

        /** Suspending wake verification backed by `reaktor-crypto` across all targets including JS WebCrypto. */
        suspend fun verifyWakeAsync(
            applicationId: String,
            timestampMillis: Long,
            keyId: String,
            signatureHex: String,
            allowedKeys: List<AuthPublicKey>,
            nowMillis: Long,
            maxSkewMillis: Long = DefaultWakeMaxSkewMillis,
        ): AuthVerification {
            if (allowedKeys.isEmpty()) {
                return AuthVerification(false, "No authorized public keys configured")
            }
            val skew = kotlin.math.abs(nowMillis - timestampMillis)
            if (skew > maxSkewMillis) {
                return AuthVerification(false, "Wake token expired or outside clock skew window")
            }
            val key = allowedKeys.firstOrNull { it.keyId == keyId }
                ?: return AuthVerification(false, "Unknown wake key '$keyId'")
            val sigBytes = signatureHex.trim().fromHexOrNull()
                ?: return AuthVerification(false, "Malformed wake signature encoding")
            val payload = canonicalWakePayload(applicationId, timestampMillis).encodeToByteArray()
            val ok = when (key.algorithm.lowercase()) {
                AuthPublicKey.Ed25519 -> verifyEd25519Signature(key.keyBytes, payload, sigBytes)
                AuthPublicKey.HmacSha256 -> {
                    val expected = DevToolsSha256.hmacSha256(key.keyBytes, payload)
                    DevToolsSha256.constantTimeEquals(expected, sigBytes)
                }
                else -> false
            }
            return if (ok) AuthVerification(true, "Wake authorized for ${key.keyId}")
            else AuthVerification(false, "Wake signature verification failed")
        }

        /**
         * Parses comma-separated pinned public keys of the form `keyId:hex` (or `keyId:ed25519:hex`).
         * Only public key bytes belong in this string; private keys must never be embedded in apps.
         */
        fun parsePinnedPublicKeys(spec: String): List<AuthPublicKey> =
            spec.split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)
                .mapNotNull { entry ->
                    val parts = entry.split(':')
                    val (keyId, alg, hex) = when (parts.size) {
                        2 -> Triple(parts[0].trim(), AuthPublicKey.Ed25519, parts[1].trim())
                        3 -> Triple(parts[0].trim(), parts[1].trim().lowercase(), parts[2].trim())
                        else -> return@mapNotNull null
                    }
                    if (keyId.isEmpty()) return@mapNotNull null
                    val bytes = hex.fromHexOrNull() ?: return@mapNotNull null
                    AuthPublicKey(keyId = keyId, algorithm = alg, keyBytes = bytes)
                }
    }
}

data class AuthVerification(
    val accepted: Boolean,
    val detail: String,
)

internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    val digits = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = digits[v ushr 4]
        chars[i * 2 + 1] = digits[v and 0x0F]
    }
    return chars.concatToString()
}

internal fun String.fromHexOrNull(): ByteArray? {
    if (length % 2 != 0) return null
    val out = ByteArray(length / 2)
    for (i in out.indices) {
        val hi = hexNibble(this[i * 2])
        val lo = hexNibble(this[i * 2 + 1])
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private fun hexNibble(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}
