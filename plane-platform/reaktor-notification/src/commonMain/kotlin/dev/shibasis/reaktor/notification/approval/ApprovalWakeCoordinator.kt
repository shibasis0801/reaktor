package dev.shibasis.reaktor.notification.approval

import dev.shibasis.reaktor.notification.ApprovalPresenceReceipt
import dev.shibasis.reaktor.notification.ApprovalPushPayload
import dev.shibasis.reaktor.notification.ApprovalReceiptVerifier
import dev.shibasis.reaktor.notification.ApprovalRejectionCode
import dev.shibasis.reaktor.notification.ApprovalSignatureVerifier
import dev.shibasis.reaktor.notification.ApprovalVerificationResult
import dev.shibasis.reaktor.notification.decodeBase64UrlStrict
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/**
 * Hardware-signed ES256 denial receipt proving an explicit paired-device rejection of an approval challenge.
 */
@Serializable
data class ApprovalDenialReceipt(
    val challengeId: String,
    val revision: Long,
    val deviceId: String,
    val keyId: String,
    val reason: String,
    val attestedAtEpochMillis: Long,
    val signatureBase64Url: String,
) {
    fun canonicalSigningBytes(): ByteArray {
        val parts = listOf(
            lengthPrefixed(challengeId),
            littleEndian64(revision),
            lengthPrefixed(deviceId),
            lengthPrefixed(keyId),
            lengthPrefixed(reason),
            littleEndian64(attestedAtEpochMillis),
        )
        val domain = SIGNING_DOMAIN.encodeToByteArray()
        val out = ByteArray(domain.size + parts.sumOf { it.size })
        domain.copyInto(out)
        var cursor = domain.size
        for (part in parts) {
            part.copyInto(out, cursor)
            cursor += part.size
        }
        return out
    }

    companion object {
        const val SIGNING_DOMAIN: String = "reaktor.approval.deny.es256.v1"
    }
}

sealed interface ApprovalWakeDecision {
    data object Approve : ApprovalWakeDecision

    data class Deny(val reason: String) : ApprovalWakeDecision
}

sealed interface ApprovalRetrievalResult {
    data class Retrieved(val challenge: ApprovalPushPayload) : ApprovalRetrievalResult

    data object NotFound : ApprovalRetrievalResult

    data object Expired : ApprovalRetrievalResult

    data class Unauthorized(val reason: String) : ApprovalRetrievalResult

    data class Unavailable(val reason: String) : ApprovalRetrievalResult
}

sealed interface ApprovalSignedDecision {
    data class Approved(val receipt: ApprovalPresenceReceipt) : ApprovalSignedDecision

    data class Denied(val receipt: ApprovalDenialReceipt) : ApprovalSignedDecision

    data object Cancelled : ApprovalSignedDecision

    data class Failed(val reason: String) : ApprovalSignedDecision
}

sealed interface ApprovalSubmitOutcome {
    data object Confirmed : ApprovalSubmitOutcome

    data class Rejected(val reason: String) : ApprovalSubmitOutcome

    data class OutcomeUnknown(val reason: String) : ApprovalSubmitOutcome
}

sealed interface ApprovalWakeOutcome {
    data class Settled(val decision: ApprovalSignedDecision) : ApprovalWakeOutcome

    data object IgnoredNonCritical : ApprovalWakeOutcome

    data object RejectedReplay : ApprovalWakeOutcome

    data object Expired : ApprovalWakeOutcome

    data object Cancelled : ApprovalWakeOutcome

    data class Rejected(val reason: String) : ApprovalWakeOutcome

    data class OutcomeUnknown(val reason: String) : ApprovalWakeOutcome
}

fun interface ApprovalChallengeRetriever {
    suspend fun fetchChallenge(wake: ApprovalWakePush): ApprovalRetrievalResult
}

fun interface ApprovalDecisionSigner {
    suspend fun sign(challenge: ApprovalPushPayload, decision: ApprovalWakeDecision): ApprovalSignedDecision
}

fun interface ApprovalDecisionSubmitter {
    suspend fun submit(hostId: String, decision: ApprovalSignedDecision): ApprovalSubmitOutcome
}

/**
 * Bounded lock-free replay guard tracking settled `wakeId`s and `(challengeId, nonce)` pairs
 * across extension or app process invocations.
 */
class ApprovalWakeReplayGuard(private val maxEntries: Int = 256) {
    private val settled = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val settledChallenges = MutableStateFlow<Map<String, Long>>(emptyMap())

    fun isSettled(wakeId: String, nowEpochMillis: Long): Boolean {
        val expiry = settled.value[wakeId] ?: return false
        return expiry > nowEpochMillis
    }

    fun isChallengeSettled(challengeId: String, nonce: String, nowEpochMillis: Long): Boolean {
        val expiry = settledChallenges.value[challengeKey(challengeId, nonce)] ?: return false
        return expiry > nowEpochMillis
    }

    fun markSettled(wakeId: String, expiresAtEpochMillis: Long, nowEpochMillis: Long) {
        recordEntry(settled, wakeId, expiresAtEpochMillis, nowEpochMillis)
    }

    fun markChallengeSettled(
        challengeId: String,
        nonce: String,
        expiresAtEpochMillis: Long,
        nowEpochMillis: Long,
    ) {
        recordEntry(settledChallenges, challengeKey(challengeId, nonce), expiresAtEpochMillis, nowEpochMillis)
    }

    private fun recordEntry(
        store: MutableStateFlow<Map<String, Long>>,
        key: String,
        expiresAtEpochMillis: Long,
        nowEpochMillis: Long,
    ) {
        store.update { current ->
            val active = current.filterValues { it > nowEpochMillis }
            val bounded = if (active.size >= maxEntries) {
                active.entries.sortedBy { it.value }.drop(active.size - maxEntries + 1)
                    .associate { it.key to it.value }
            } else {
                active
            }
            bounded + (key to expiresAtEpochMillis.coerceAtLeast(nowEpochMillis + 1L))
        }
    }

    private fun challengeKey(challengeId: String, nonce: String): String = "$challengeId\u0000$nonce"
}

/**
 * Extension-safe orchestrator for content-free approval wake pushes:
 * validates the opaque wake, enforces replay/expiry/device checks, fetches the authoritative
 * [ApprovalPushPayload] over the authenticated channel, verifies the locally signed ES256 decision,
 * submits it to the host, and settles replay state only on host confirmation.
 */
class ApprovalWakeHandler(
    private val expectedDeviceId: String,
    private val replayGuard: ApprovalWakeReplayGuard,
    private val retriever: ApprovalChallengeRetriever,
    private val signer: ApprovalDecisionSigner,
    private val signatureVerifier: ApprovalSignatureVerifier,
    private val submitter: ApprovalDecisionSubmitter,
    private val nowMillis: () -> Long,
) {
    suspend fun handlePushData(
        pushData: Map<*, *>,
        decision: ApprovalWakeDecision,
    ): ApprovalWakeOutcome {
        if ((pushData[ApprovalWakePush.KEY_CRITICAL] as? String) == "false") {
            return ApprovalWakeOutcome.IgnoredNonCritical
        }
        val wake = ApprovalWakePush.fromPushData(pushData)
            ?: return ApprovalWakeOutcome.Rejected("Push data is malformed or not content-free")
        return handleWake(wake, decision)
    }

    suspend fun handleWake(
        wake: ApprovalWakePush,
        decision: ApprovalWakeDecision,
    ): ApprovalWakeOutcome {
        val now = nowMillis()
        if (!wake.critical) return ApprovalWakeOutcome.IgnoredNonCritical
        if (!wake.isValid()) return ApprovalWakeOutcome.Rejected("Invalid wake payload")
        if (wake.deviceId != expectedDeviceId) return ApprovalWakeOutcome.Rejected("Wake targets another device")
        if (wake.isExpired(now)) return ApprovalWakeOutcome.Expired
        if (replayGuard.isSettled(wake.wakeId, now)) return ApprovalWakeOutcome.RejectedReplay

        val fetched = retriever.fetchChallenge(wake)
        val challenge = (fetched as? ApprovalRetrievalResult.Retrieved)?.challenge?.takeIf {
            it.isValid() && !it.isExpired(now) &&
                (it.expectedDeviceId == null || it.expectedDeviceId == expectedDeviceId)
        } ?: return retrieveFailure(fetched, now)
        if (replayGuard.isChallengeSettled(challenge.challengeId, challenge.nonce, now)) {
            return ApprovalWakeOutcome.RejectedReplay
        }
        return signAndSubmit(wake, challenge, decision)
    }

    private fun retrieveFailure(fetched: ApprovalRetrievalResult, now: Long): ApprovalWakeOutcome =
        when (fetched) {
            ApprovalRetrievalResult.Expired -> ApprovalWakeOutcome.Expired
            ApprovalRetrievalResult.NotFound -> ApprovalWakeOutcome.Rejected("Challenge no longer pending on host")
            is ApprovalRetrievalResult.Unauthorized -> ApprovalWakeOutcome.Rejected(fetched.reason)
            is ApprovalRetrievalResult.Unavailable -> ApprovalWakeOutcome.OutcomeUnknown(fetched.reason)
            is ApprovalRetrievalResult.Retrieved -> {
                if (fetched.challenge.isExpired(now)) {
                    ApprovalWakeOutcome.Expired
                } else {
                    ApprovalWakeOutcome.Rejected("Retrieved challenge failed binding checks")
                }
            }
        }

    private suspend fun signAndSubmit(
        wake: ApprovalWakePush,
        challenge: ApprovalPushPayload,
        decision: ApprovalWakeDecision,
    ): ApprovalWakeOutcome {
        val signed = signer.sign(challenge, decision)
        val verificationFault = verifySignedDecision(challenge, signed)
        if (verificationFault != null) return verificationFault
        return when (val submitted = submitter.submit(wake.hostId, signed)) {
            ApprovalSubmitOutcome.Confirmed -> {
                val settledAt = nowMillis()
                val expiry = maxOf(wake.expiresAtEpochMillis, challenge.expiresAtEpochMillis)
                replayGuard.markSettled(wake.wakeId, expiry, settledAt)
                replayGuard.markChallengeSettled(challenge.challengeId, challenge.nonce, expiry, settledAt)
                ApprovalWakeOutcome.Settled(signed)
            }

            is ApprovalSubmitOutcome.Rejected -> ApprovalWakeOutcome.Rejected(submitted.reason)

            is ApprovalSubmitOutcome.OutcomeUnknown -> ApprovalWakeOutcome.OutcomeUnknown(submitted.reason)
        }
    }

    private suspend fun verifySignedDecision(
        challenge: ApprovalPushPayload,
        signed: ApprovalSignedDecision,
    ): ApprovalWakeOutcome? = when (signed) {
        ApprovalSignedDecision.Cancelled -> ApprovalWakeOutcome.Cancelled

        is ApprovalSignedDecision.Failed -> ApprovalWakeOutcome.Rejected(signed.reason)

        is ApprovalSignedDecision.Approved -> verifyApprovalReceipt(challenge, signed.receipt)

        is ApprovalSignedDecision.Denied -> verifyDenialReceipt(challenge, signed.receipt)
    }

    private suspend fun verifyApprovalReceipt(
        challenge: ApprovalPushPayload,
        receipt: ApprovalPresenceReceipt,
    ): ApprovalWakeOutcome? {
        val verdict = ApprovalReceiptVerifier.verify(challenge, receipt, nowMillis(), signatureVerifier)
        return when (verdict) {
            ApprovalVerificationResult.Verified -> null
            is ApprovalVerificationResult.Rejected -> {
                if (verdict.code == ApprovalRejectionCode.Expired) {
                    ApprovalWakeOutcome.Expired
                } else {
                    ApprovalWakeOutcome.Rejected(verdict.reason)
                }
            }
        }
    }

    private suspend fun verifyDenialReceipt(
        challenge: ApprovalPushPayload,
        receipt: ApprovalDenialReceipt,
    ): ApprovalWakeOutcome? {
        val now = nowMillis()
        if (challenge.isExpired(now) || receipt.attestedAtEpochMillis > challenge.expiresAtEpochMillis) {
            return ApprovalWakeOutcome.Expired
        }
        if (receipt.challengeId != challenge.challengeId || receipt.revision != challenge.revision) {
            return ApprovalWakeOutcome.Rejected("Denial receipt challenge binding mismatch")
        }
        if (receipt.deviceId != expectedDeviceId) {
            return ApprovalWakeOutcome.Rejected("Denial receipt device mismatch")
        }
        val sigBytes = decodeBase64UrlStrict(receipt.signatureBase64Url)
        if (sigBytes?.size != ApprovalPresenceReceipt.ES256_SIGNATURE_BYTES) {
            return ApprovalWakeOutcome.Rejected("Denial receipt requires a 64-byte ES256 signature")
        }
        val ok = signatureVerifier.verifyEs256(
            deviceId = receipt.deviceId,
            keyId = receipt.keyId,
            payload = receipt.canonicalSigningBytes(),
            signatureBase64Url = receipt.signatureBase64Url,
        )
        return if (ok) null else ApprovalWakeOutcome.Rejected("Denial receipt signature verification failed")
    }
}

private fun lengthPrefixed(text: String): ByteArray {
    val bytes = text.encodeToByteArray()
    val out = ByteArray(Int.SIZE_BYTES + bytes.size)
    for (i in 0 until Int.SIZE_BYTES) out[i] = (bytes.size ushr (i * Byte.SIZE_BITS)).toByte()
    bytes.copyInto(out, Int.SIZE_BYTES)
    return out
}

private fun littleEndian64(value: Long): ByteArray =
    ByteArray(Long.SIZE_BYTES) { index -> (value ushr (index * Byte.SIZE_BITS)).toByte() }
