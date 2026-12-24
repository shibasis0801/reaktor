package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.framework.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Bounded push-notification approval challenge binding a remote plan revision, its SHA-256 digest,
 * an anti-replay nonce, an absolute expiration timestamp, and expected ES256 biometric presence.
 */
@Serializable
data class ApprovalPushPayload(
    val challengeId: String,
    val revision: Long,
    val planDigest: String,
    val nonce: String,
    val expiresAtEpochMillis: Long,
    val summary: String,
    val requireBiometricPresence: Boolean = true,
    val expectedAlgorithm: String = ES256_ALGORITHM,
    val expectedDeviceId: String? = null,
) {
    val canonicalPlanDigest: String
        get() = normalizeApprovalDigest(planDigest)

    fun isExpired(nowEpochMillis: Long): Boolean = nowEpochMillis > expiresAtEpochMillis

    fun encode(): String? = takeIf { isValid() }
        ?.let { json.encodeToString(it) }
        ?.takeIf { it.encodeToByteArray().size <= MAXIMUM_BYTES }

    fun isValid(): Boolean {
        val idsOk = challengeId.isNotBlank() &&
            challengeId.length <= MAX_ID_LENGTH &&
            nonce.length in MIN_NONCE_LENGTH..MAX_ID_LENGTH &&
            summary.isNotBlank() &&
            summary.length <= MAX_SUMMARY_LENGTH
        val deviceOk = expectedDeviceId == null ||
            (expectedDeviceId.isNotBlank() && expectedDeviceId.length <= MAX_ID_LENGTH)
        return idsOk &&
            deviceOk &&
            revision >= 1L &&
            expiresAtEpochMillis > 0L &&
            expectedAlgorithm == ES256_ALGORITHM &&
            SHA256_HEX_REGEX.matches(canonicalPlanDigest)
    }

    companion object {
        const val DATA_KEY: String = "approval_challenge"
        const val ES256_ALGORITHM: String = "ES256"
        const val MAXIMUM_BYTES: Int = 3072
        private const val MIN_NONCE_LENGTH: Int = 16
        private const val MAX_ID_LENGTH: Int = 128
        private const val MAX_SUMMARY_LENGTH: Int = 512
        internal val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun fromPushData(data: Map<*, *>): ApprovalPushPayload? {
            val raw = data["data_$DATA_KEY"] ?: data[DATA_KEY]
            return (raw as? String)?.let(::decode)
        }

        fun decode(value: String): ApprovalPushPayload? = value
            .takeIf { it.length <= MAXIMUM_BYTES && it.encodeToByteArray().size <= MAXIMUM_BYTES }
            ?.let { runCatching { json.decodeFromString<ApprovalPushPayload>(it) }.getOrNull() }
            ?.takeIf { it.isValid() }
    }
}

/**
 * Hardware-attested ES256 biometric presence receipt answering an [ApprovalPushPayload].
 */
@Serializable
data class ApprovalPresenceReceipt(
    val challengeId: String,
    val revision: Long,
    val planDigest: String,
    val nonce: String,
    val deviceId: String,
    val keyId: String,
    val algorithm: String = ApprovalPushPayload.ES256_ALGORITHM,
    val biometricPresent: Boolean,
    val attestedAtEpochMillis: Long,
    val signatureBase64Url: String,
) {
    /**
     * The bytes the phone's hardware key signs, identical to the mobile presence payload: the domain, then each
     * text field as a little-endian 32-bit byte length and its UTF-8 bytes, with the revision and attestation time
     * as little-endian 64-bit integers. The algorithm and biometric flag are checked as bindings, not signed.
     */
    fun canonicalSigningBytes(): ByteArray {
        val parts = listOf(
            lengthPrefixed(challengeId),
            littleEndian(revision, Long.SIZE_BYTES),
            lengthPrefixed(presenceDigest(planDigest) ?: planDigest),
            lengthPrefixed(nonce),
            lengthPrefixed(deviceId),
            lengthPrefixed(keyId),
            littleEndian(attestedAtEpochMillis, Long.SIZE_BYTES),
        )
        val domain = SIGNING_DOMAIN.encodeToByteArray()
        val bytes = ByteArray(domain.size + parts.sumOf { it.size })
        domain.copyInto(bytes)
        var cursor = domain.size
        for (part in parts) {
            part.copyInto(bytes, cursor)
            cursor += part.size
        }
        return bytes
    }

    companion object {
        const val SIGNING_DOMAIN: String = "hangar.presence.es256.v1"
        const val ES256_SIGNATURE_BYTES: Int = 64
    }
}

private fun lengthPrefixed(text: String): ByteArray {
    val bytes = text.encodeToByteArray()
    return littleEndian(bytes.size.toLong(), Int.SIZE_BYTES) + bytes
}

private fun littleEndian(value: Long, width: Int): ByteArray =
    ByteArray(width) { index -> (value ushr (index * Byte.SIZE_BITS)).toByte() }

fun interface ApprovalSignatureVerifier {
    suspend fun verifyEs256(
        deviceId: String,
        keyId: String,
        payload: ByteArray,
        signatureBase64Url: String,
    ): Boolean
}

enum class ApprovalRejectionCode {
    Expired,
    AttestationAfterExpiry,
    ChallengeMismatch,
    RevisionMismatch,
    PlanDigestMismatch,
    NonceMismatch,
    AlgorithmMismatch,
    DeviceMismatch,
    BiometricPresenceRequired,
    InvalidSignature,
}

sealed interface ApprovalVerificationResult {
    data object Verified : ApprovalVerificationResult

    data class Rejected(val code: ApprovalRejectionCode, val reason: String) : ApprovalVerificationResult
}

/**
 * Verifies that an [ApprovalPresenceReceipt] cryptographically binds the exact [ApprovalPushPayload]
 * challenge, revision, plan digest, nonce, expiration window, biometric presence, and ES256 signature.
 */
object ApprovalReceiptVerifier {
    suspend fun verify(
        challenge: ApprovalPushPayload,
        receipt: ApprovalPresenceReceipt,
        nowEpochMillis: Long,
        signatureVerifier: ApprovalSignatureVerifier,
    ): ApprovalVerificationResult {
        val bindingFailure = checkBindings(challenge, receipt, nowEpochMillis)
        if (bindingFailure != null) return bindingFailure
        if (decodeBase64UrlStrict(receipt.signatureBase64Url)?.size != ApprovalPresenceReceipt.ES256_SIGNATURE_BYTES) {
            return ApprovalVerificationResult.Rejected(
                ApprovalRejectionCode.InvalidSignature,
                "The signature must be a 64-byte ES256 r || s in unpadded Base64URL",
            )
        }
        val signatureOk = signatureVerifier.verifyEs256(
            deviceId = receipt.deviceId,
            keyId = receipt.keyId,
            payload = receipt.canonicalSigningBytes(),
            signatureBase64Url = receipt.signatureBase64Url,
        )
        return if (signatureOk) {
            ApprovalVerificationResult.Verified
        } else {
            ApprovalVerificationResult.Rejected(
                code = ApprovalRejectionCode.InvalidSignature,
                reason = "ES256 biometric presence signature verification failed",
            )
        }
    }

    private fun checkBindings(
        challenge: ApprovalPushPayload,
        receipt: ApprovalPresenceReceipt,
        nowEpochMillis: Long,
    ): ApprovalVerificationResult.Rejected? =
        checkTimeAndIdentity(challenge, receipt, nowEpochMillis)
            ?: checkPolicyBindings(challenge, receipt)

    private fun checkTimeAndIdentity(
        challenge: ApprovalPushPayload,
        receipt: ApprovalPresenceReceipt,
        nowEpochMillis: Long,
    ): ApprovalVerificationResult.Rejected? = when {
        challenge.isExpired(nowEpochMillis) ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.Expired, "Approval challenge expired")

        receipt.attestedAtEpochMillis > challenge.expiresAtEpochMillis ->
            ApprovalVerificationResult.Rejected(
                ApprovalRejectionCode.AttestationAfterExpiry,
                "Receipt attested after challenge expiry",
            )

        receipt.challengeId != challenge.challengeId ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.ChallengeMismatch, "Challenge ID mismatch")

        receipt.revision != challenge.revision ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.RevisionMismatch, "Revision mismatch")

        normalizeApprovalDigest(receipt.planDigest) != challenge.canonicalPlanDigest ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.PlanDigestMismatch, "Plan digest mismatch")

        receipt.nonce != challenge.nonce ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.NonceMismatch, "Nonce mismatch")

        else -> null
    }

    private fun checkPolicyBindings(
        challenge: ApprovalPushPayload,
        receipt: ApprovalPresenceReceipt,
    ): ApprovalVerificationResult.Rejected? = when {
        receipt.algorithm != challenge.expectedAlgorithm ->
            ApprovalVerificationResult.Rejected(
                ApprovalRejectionCode.AlgorithmMismatch,
                "Expected ${challenge.expectedAlgorithm} receipt algorithm",
            )

        challenge.expectedDeviceId != null && receipt.deviceId != challenge.expectedDeviceId ->
            ApprovalVerificationResult.Rejected(ApprovalRejectionCode.DeviceMismatch, "Unexpected signing device")

        challenge.requireBiometricPresence && !receipt.biometricPresent ->
            ApprovalVerificationResult.Rejected(
                ApprovalRejectionCode.BiometricPresenceRequired,
                "Biometric presence is mandatory for this challenge",
            )

        else -> null
    }
}

internal fun normalizeApprovalDigest(raw: String): String =
    raw.trim().lowercase().removePrefix("sha256:")

/** The mobile signer's digest form, `sha256:` and 64 lowercase hex digits, or null for anything else. */
internal fun presenceDigest(raw: String): String? {
    val hex = normalizeApprovalDigest(raw)
    return if (ApprovalPushPayload.SHA256_HEX_REGEX.matches(hex)) "sha256:$hex" else null
}

/**
 * Strict unpadded Base64URL: the URL-safe alphabet only, no padding or whitespace, and zero trailing bits, so each
 * byte string has exactly one accepted spelling. Returns null for anything else.
 */
internal fun decodeBase64UrlStrict(encoded: String): ByteArray? {
    if (encoded.length % 4 == 1) return null
    val bytes = ByteArray(encoded.length * 3 / 4)
    var buffer = 0
    var bits = 0
    var index = 0
    for (char in encoded) {
        buffer = (buffer shl 6) or (base64UrlValue(char) ?: return null)
        bits += 6
        if (bits >= 8) {
            bits -= 8
            bytes[index++] = (buffer ushr bits).toByte()
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    return if (buffer == 0) bytes else null
}

private fun base64UrlValue(char: Char): Int? = when (char) {
    in 'A'..'Z' -> char - 'A'
    in 'a'..'z' -> char - 'a' + 26
    in '0'..'9' -> char - '0' + 52
    '-' -> 62
    '_' -> 63
    else -> null
}
