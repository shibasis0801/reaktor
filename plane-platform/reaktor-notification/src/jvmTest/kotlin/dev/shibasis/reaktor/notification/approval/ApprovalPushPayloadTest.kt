package dev.shibasis.reaktor.notification.approval

import dev.shibasis.reaktor.notification.ApprovalPresenceReceipt
import dev.shibasis.reaktor.notification.ApprovalPushPayload
import dev.shibasis.reaktor.notification.ApprovalReceiptVerifier
import dev.shibasis.reaktor.notification.ApprovalRejectionCode
import dev.shibasis.reaktor.notification.ApprovalSignatureVerifier
import dev.shibasis.reaktor.notification.ApprovalVerificationResult
import dev.shibasis.reaktor.notification.decodeBase64UrlStrict
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApprovalPushPayloadTest {
    private val sampleDigest = "a".repeat(64)
    private val otherDigest = "b".repeat(64)

    @Test
    fun payloadEncodesDecodesFromPushDataAndRejectsInvalidShapes() {
        val payload = sampleChallenge()
        val encoded = assertNotNull(payload.encode())
        assertEquals(payload, ApprovalPushPayload.decode(encoded))
        val prefixed = mapOf("data_${ApprovalPushPayload.DATA_KEY}" to encoded)
        assertEquals(payload, ApprovalPushPayload.fromPushData(prefixed))
        assertEquals(payload, ApprovalPushPayload.fromPushData(mapOf(ApprovalPushPayload.DATA_KEY to encoded)))

        assertNull(payload.copy(planDigest = "not-a-sha256").encode())
        assertNull(payload.copy(nonce = "short").encode())
        assertNull(payload.copy(revision = 0L).encode())
        assertNull(payload.copy(expectedAlgorithm = "HS256").encode())
        assertNull(payload.copy(summary = "x".repeat(600)).encode())
        assertNull(ApprovalPushPayload.decode("{bad"))
    }

    @Test
    fun receiptVerifierAcceptsValidEs256BiometricPresenceReceipt() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val receipt = signReceipt(challenge, keys, attestedAt = 1_500L)

        val result = ApprovalReceiptVerifier.verify(
            challenge = challenge,
            receipt = receipt,
            nowEpochMillis = 1_600L,
            signatureVerifier = jcaVerifier(keys),
        )
        assertEquals(ApprovalVerificationResult.Verified, result)
    }

    @Test
    fun receiptVerifierRejectsExpiredAndMismatchedBindings() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val valid = signReceipt(challenge, keys, attestedAt = 1_500L)
        val verifier = jcaVerifier(keys)

        val expired = ApprovalReceiptVerifier.verify(challenge, valid, nowEpochMillis = 2_500L, verifier)
        assertEquals(ApprovalRejectionCode.Expired, assertIs<ApprovalVerificationResult.Rejected>(expired).code)

        val wrongDigest = ApprovalReceiptVerifier.verify(
            challenge = challenge,
            receipt = valid.copy(planDigest = otherDigest),
            nowEpochMillis = 1_600L,
            signatureVerifier = verifier,
        )
        assertEquals(
            ApprovalRejectionCode.PlanDigestMismatch,
            assertIs<ApprovalVerificationResult.Rejected>(wrongDigest).code,
        )

        val wrongRevision = ApprovalReceiptVerifier.verify(
            challenge = challenge,
            receipt = valid.copy(revision = 99L),
            nowEpochMillis = 1_600L,
            signatureVerifier = verifier,
        )
        assertEquals(
            ApprovalRejectionCode.RevisionMismatch,
            assertIs<ApprovalVerificationResult.Rejected>(wrongRevision).code,
        )
    }

    @Test
    fun receiptVerifierRejectsMissingBiometricWrongDeviceAndForgedSignature() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val valid = signReceipt(challenge, keys, attestedAt = 1_500L)
        val verifier = jcaVerifier(keys)

        val noBiometric = ApprovalReceiptVerifier.verify(
            challenge = challenge,
            receipt = valid.copy(biometricPresent = false),
            nowEpochMillis = 1_600L,
            signatureVerifier = verifier,
        )
        assertEquals(
            ApprovalRejectionCode.BiometricPresenceRequired,
            assertIs<ApprovalVerificationResult.Rejected>(noBiometric).code,
        )

        val wrongDevice = ApprovalReceiptVerifier.verify(
            challenge = challenge,
            receipt = valid.copy(deviceId = "device:other"),
            nowEpochMillis = 1_600L,
            signatureVerifier = verifier,
        )
        assertEquals(
            ApprovalRejectionCode.DeviceMismatch,
            assertIs<ApprovalVerificationResult.Rejected>(wrongDevice).code,
        )

        val otherKeys = generateP256KeyPair()
        val forged = signReceipt(challenge, otherKeys, attestedAt = 1_500L)
        val badSig = ApprovalReceiptVerifier.verify(challenge, forged, nowEpochMillis = 1_600L, verifier)
        assertEquals(
            ApprovalRejectionCode.InvalidSignature,
            assertIs<ApprovalVerificationResult.Rejected>(badSig).code,
        )
    }

    @Test
    fun theSignedBytesAreTheMobilePresencePayloadByteForByte() {
        val receipt = unsignedReceipt(sampleChallenge(), attestedAt = 1_500L)
        val signed = receipt.canonicalSigningBytes()

        assertContentEquals(mobilePresenceBytes(receipt, "sha256:$sampleDigest"), signed)
        assertEquals(191, signed.size)
        assertEquals(
            "93c9da851fbe3ee243794204b220a72bc18c43f6a9ba1d71091eaeee21867208",
            MessageDigest.getInstance("SHA-256").digest(signed).joinToString("") { "%02x".format(it) },
        )
        for (spelling in listOf(sampleDigest, "SHA256:${sampleDigest.uppercase()}", "  sha256:$sampleDigest ")) {
            assertContentEquals(signed, receipt.copy(planDigest = spelling).canonicalSigningBytes(), spelling)
        }
        val unicode = receipt.copy(challengeId = "chl-ünï-✓", keyId = "")
        assertContentEquals(mobilePresenceBytes(unicode, "sha256:$sampleDigest"), unicode.canonicalSigningBytes())
    }

    @Test
    fun aMobileSignedReceiptVerifiesHereAndAReaktorSignedOneVerifiesOnTheMobileBytes() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val unsigned = unsignedReceipt(challenge, attestedAt = 1_500L)
        val mobileBytes = mobilePresenceBytes(unsigned, "sha256:$sampleDigest")

        val mobileSigned = unsigned.copy(signatureBase64Url = sign(mobileBytes, keys))
        assertEquals(
            ApprovalVerificationResult.Verified,
            ApprovalReceiptVerifier.verify(challenge, mobileSigned, nowEpochMillis = 1_600L, jcaVerifier(keys)),
        )

        val reaktorSigned = signReceipt(challenge, keys, attestedAt = 1_500L)
        val signature = assertNotNull(decodeBase64UrlStrict(reaktorSigned.signatureBase64Url))
        assertEquals(ApprovalPresenceReceipt.ES256_SIGNATURE_BYTES, signature.size)
        assertTrue(
            Signature.getInstance(P1363).run {
                initVerify(keys.public)
                update(mobileBytes)
                verify(signature)
            },
        )
    }

    @Test
    fun onlyAStrictUnpaddedSixtyFourByteSignatureReachesTheVerifier() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val valid = signReceipt(challenge, keys, attestedAt = 1_500L)
        var consulted = 0
        val lenient = ApprovalSignatureVerifier { _, _, _, _ ->
            consulted += 1
            true
        }
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(valid.canonicalSigningBytes())
            Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
        }

        val malformed = listOf(
            "",
            valid.signatureBase64Url + "==",
            valid.signatureBase64Url.dropLast(1),
            " " + valid.signatureBase64Url,
            withNonZeroTrailingBits(valid.signatureBase64Url),
            Base64.getEncoder().withoutPadding().encodeToString(ByteArray(64) { 0xFB.toByte() }),
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(63)),
            der,
        )
        for (signature in malformed) {
            val result = ApprovalReceiptVerifier.verify(
                challenge,
                valid.copy(signatureBase64Url = signature),
                nowEpochMillis = 1_600L,
                lenient,
            )
            assertEquals(
                ApprovalRejectionCode.InvalidSignature,
                assertIs<ApprovalVerificationResult.Rejected>(result, signature).code,
            )
        }
        assertEquals(0, consulted)
        assertEquals(
            ApprovalVerificationResult.Verified,
            ApprovalReceiptVerifier.verify(challenge, valid, nowEpochMillis = 1_600L, lenient),
        )
        assertEquals(1, consulted)
    }

    @Test
    fun strictBase64UrlAcceptsExactlyOneSpellingPerByteString() {
        assertContentEquals(byteArrayOf(0xFB.toByte(), 0xFF.toByte()), decodeBase64UrlStrict("-_8"))
        assertContentEquals(ByteArray(0), decodeBase64UrlStrict(""))
        for (rejected in listOf("+/8", "-_8=", "-_9", "A", "-_ 8", "-_8\n", "AAAAA")) {
            assertNull(decodeBase64UrlStrict(rejected), rejected)
        }
        val random = Random(7)
        repeat(256) { size ->
            val bytes = random.nextBytes(size % 97)
            assertContentEquals(
                bytes,
                decodeBase64UrlStrict(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)),
            )
        }
    }

    private fun mobilePresenceBytes(receipt: ApprovalPresenceReceipt, digest: String): ByteArray {
        val texts = listOf(receipt.challengeId, digest, receipt.nonce, receipt.deviceId, receipt.keyId)
            .map { it.toByteArray(Charsets.UTF_8) }
        val domain = "hangar.presence.es256.v1".toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.allocate(domain.size + 2 * Long.SIZE_BYTES + texts.sumOf { Int.SIZE_BYTES + it.size })
            .order(ByteOrder.LITTLE_ENDIAN)
        fun text(bytes: ByteArray) = buffer.putInt(bytes.size).put(bytes)
        buffer.put(domain)
        text(texts[0]).putLong(receipt.revision)
        texts.drop(1).forEach(::text)
        buffer.putLong(receipt.attestedAtEpochMillis)
        assertEquals(0, buffer.remaining())
        return buffer.array()
    }

    private fun withNonZeroTrailingBits(encoded: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        return encoded.dropLast(1) + alphabet[alphabet.indexOf(encoded.last()) or 1]
    }

    private fun sampleChallenge(): ApprovalPushPayload = ApprovalPushPayload(
        challengeId = "chl-release-42",
        revision = 17L,
        planDigest = "sha256:$sampleDigest",
        nonce = "nonce-0123456789abcdef",
        expiresAtEpochMillis = 2_000L,
        summary = "Promote release plan #17 after dry-run passed",
        requireBiometricPresence = true,
        expectedDeviceId = "device:primary",
    )

    private fun generateP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    private fun unsignedReceipt(challenge: ApprovalPushPayload, attestedAt: Long) = ApprovalPresenceReceipt(
        challengeId = challenge.challengeId,
        revision = challenge.revision,
        planDigest = challenge.canonicalPlanDigest,
        nonce = challenge.nonce,
        deviceId = "device:primary",
        keyId = "key-p256-1",
        biometricPresent = true,
        attestedAtEpochMillis = attestedAt,
        signatureBase64Url = "",
    )

    private fun signReceipt(
        challenge: ApprovalPushPayload,
        keys: KeyPair,
        attestedAt: Long,
    ): ApprovalPresenceReceipt {
        val unsigned = unsignedReceipt(challenge, attestedAt)
        return unsigned.copy(signatureBase64Url = sign(unsigned.canonicalSigningBytes(), keys))
    }

    private fun sign(payload: ByteArray, keys: KeyPair): String = Signature.getInstance(P1363).run {
        initSign(keys.private)
        update(payload)
        Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
    }

    private fun jcaVerifier(keys: KeyPair): ApprovalSignatureVerifier =
        ApprovalSignatureVerifier { _, _, payload, sigB64 ->
            try {
                val raw = Base64.getUrlDecoder().decode(sigB64)
                Signature.getInstance(P1363).apply {
                    initVerify(keys.public)
                    update(payload)
                }.verify(raw)
            } catch (_: GeneralSecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        }

    private companion object {
        const val P1363 = "SHA256withECDSAinP1363Format"
    }
}
