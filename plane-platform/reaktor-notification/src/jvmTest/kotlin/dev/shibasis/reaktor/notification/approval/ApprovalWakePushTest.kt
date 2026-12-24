package dev.shibasis.reaktor.notification.approval

import dev.shibasis.reaktor.notification.ApprovalPresenceReceipt
import dev.shibasis.reaktor.notification.ApprovalPushPayload
import dev.shibasis.reaktor.notification.ApprovalSignatureVerifier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApprovalWakePushTest {
    private val sampleDigest = "a".repeat(64)
    private val sampleWake = ApprovalWakePush(
        wakeId = "wake_0123456789abcdef0123456789abcdef",
        hostId = "host-studio-01",
        deviceId = "device:primary",
        expiresAtEpochMillis = 5_000L,
        critical = true,
    )

    @Test
    fun wakePushBuildsStrictlyContentFreeFcmAndApnsPayloads() {
        val fcmAndroid = sampleWake.toFcmWakeMessageJson("fcm-token-123", ApprovalWakePlatform.Android, 2_000L)
        val fcmIos = sampleWake.toFcmWakeMessageJson("apns-token-123", ApprovalWakePlatform.Ios, 2_000L)
        val apnsDirect = sampleWake.toApnsWakePayload(nowEpochMillis = 2_000L, silent = false)
        val apnsSilent = sampleWake.toApnsWakePayload(nowEpochMillis = 2_000L, silent = true)

        val androidMsg = Json.parseToJsonElement(fcmAndroid).jsonObject.getValue("message").jsonObject
        assertNull(androidMsg["notification"], "Android wake push must be data-only")
        val data = androidMsg.getValue("data").jsonObject
        assertTrue(ApprovalWakePush.isContentFreeDataMap(data.mapValues { it.value.jsonPrimitive.content }))
        assertEquals(sampleWake, ApprovalWakePush.fromPushData(data.mapValues { it.value.jsonPrimitive.content }))
        assertEquals("HIGH", androidMsg.getValue("android").jsonObject.getValue("priority").jsonPrimitive.content)

        for (wire in listOf(fcmAndroid, fcmIos, apnsDirect.bodyJson, apnsSilent.bodyJson)) {
            assertFalse("planDigest" in wire, "Plan digest must never leak into wake push")
            assertFalse("nonce" in wire, "Challenge nonce must never leak into wake push")
            assertFalse("summary" in wire, "Approval summary must never leak into wake push")
            assertFalse("approval_challenge" in wire, "Full challenge must never leak into wake push")
        }
        assertEquals("alert", apnsDirect.headers["apns-push-type"])
        assertEquals("10", apnsDirect.headers["apns-priority"])
        assertEquals("background", apnsSilent.headers["apns-push-type"])
        assertEquals("5", apnsSilent.headers["apns-priority"])
    }

    @Test
    fun wakeParserRejectsNonContentFreeNonCriticalAndMalformedData() {
        val tainted = sampleWake.toWakeDataMap() + ("summary" to "Drop production table")
        assertFalse(ApprovalWakePush.isContentFreeDataMap(tainted))
        assertNull(ApprovalWakePush.fromPushData(tainted))

        val routine = sampleWake.copy(critical = false)
        assertFalse(routine.isValid())
        assertNull(routine.encode())

        val routineMap = sampleWake.toWakeDataMap() + (ApprovalWakePush.KEY_CRITICAL to "false")
        assertNull(ApprovalWakePush.fromPushData(routineMap))

        val shortWake = sampleWake.copy(wakeId = "short")
        assertFalse(shortWake.isValid())
    }

    @Test
    fun handlerPerformsAuthenticatedRetrievalSignedApprovalAndReplayProtection() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        var now = 2_000L
        var submittedCount = 0
        val guard = ApprovalWakeReplayGuard()
        val handler = ApprovalWakeHandler(
            expectedDeviceId = "device:primary",
            replayGuard = guard,
            retriever = { ApprovalRetrievalResult.Retrieved(challenge) },
            signer = { ch, decision ->
                when (decision) {
                    ApprovalWakeDecision.Approve -> ApprovalSignedDecision.Approved(signApproval(ch, keys, now))
                    is ApprovalWakeDecision.Deny -> ApprovalSignedDecision.Denied(signDenial(ch, keys, decision.reason, now))
                }
            },
            signatureVerifier = jcaVerifier(keys),
            submitter = { _, _ ->
                submittedCount += 1
                ApprovalSubmitOutcome.Confirmed
            },
            nowMillis = { now },
        )

        val first = handler.handlePushData(sampleWake.toWakeDataMap(), ApprovalWakeDecision.Approve)
        assertIs<ApprovalWakeOutcome.Settled>(first)
        assertEquals(1, submittedCount)

        val replay = handler.handlePushData(sampleWake.toWakeDataMap(), ApprovalWakeDecision.Approve)
        assertEquals(ApprovalWakeOutcome.RejectedReplay, replay)
        assertEquals(1, submittedCount)
    }

    @Test
    fun handlerSupportsSignedDenialRejectsRoutineAndDoesNotSettleOnOutcomeUnknown() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        var now = 2_000L
        var submitOutcome: ApprovalSubmitOutcome = ApprovalSubmitOutcome.OutcomeUnknown("Link dropped")
        val guard = ApprovalWakeReplayGuard()
        val handler = ApprovalWakeHandler(
            expectedDeviceId = "device:primary",
            replayGuard = guard,
            retriever = { ApprovalRetrievalResult.Retrieved(challenge) },
            signer = { ch, decision ->
                when (decision) {
                    ApprovalWakeDecision.Approve -> ApprovalSignedDecision.Approved(signApproval(ch, keys, now))
                    is ApprovalWakeDecision.Deny -> ApprovalSignedDecision.Denied(signDenial(ch, keys, decision.reason, now))
                }
            },
            signatureVerifier = jcaVerifier(keys),
            submitter = { _, _ -> submitOutcome },
            nowMillis = { now },
        )

        val routineMap = sampleWake.toWakeDataMap() + (ApprovalWakePush.KEY_CRITICAL to "false")
        assertEquals(ApprovalWakeOutcome.IgnoredNonCritical, handler.handlePushData(routineMap, ApprovalWakeDecision.Approve))

        val unknown = handler.handleWake(sampleWake, ApprovalWakeDecision.Deny("Operator declined"))
        assertIs<ApprovalWakeOutcome.OutcomeUnknown>(unknown)
        assertFalse(guard.isSettled(sampleWake.wakeId, now), "OutcomeUnknown must never settle wakeId")

        submitOutcome = ApprovalSubmitOutcome.Confirmed
        val denied = handler.handleWake(sampleWake, ApprovalWakeDecision.Deny("Operator declined"))
        val settled = assertIs<ApprovalWakeOutcome.Settled>(denied)
        assertIs<ApprovalSignedDecision.Denied>(settled.decision)
        assertTrue(guard.isSettled(sampleWake.wakeId, now))

        now = 6_000L
        assertEquals(ApprovalWakeOutcome.Expired, handler.handleWake(sampleWake, ApprovalWakeDecision.Approve))
    }

    @Test
    fun handlerRejectsWrongDeviceAndForgedSignatureBeforeSubmission() = runBlocking {
        val trustedKeys = generateP256KeyPair()
        val attackerKeys = generateP256KeyPair()
        val challenge = sampleChallenge()
        var submitted = false
        val handler = ApprovalWakeHandler(
            expectedDeviceId = "device:primary",
            replayGuard = ApprovalWakeReplayGuard(),
            retriever = { ApprovalRetrievalResult.Retrieved(challenge) },
            signer = { ch, _ -> ApprovalSignedDecision.Approved(signApproval(ch, attackerKeys, 2_000L)) },
            signatureVerifier = jcaVerifier(trustedKeys),
            submitter = { _, _ ->
                submitted = true
                ApprovalSubmitOutcome.Confirmed
            },
            nowMillis = { 2_000L },
        )

        val wrongDevice = handler.handleWake(sampleWake.copy(deviceId = "device:other"), ApprovalWakeDecision.Approve)
        assertIs<ApprovalWakeOutcome.Rejected>(wrongDevice)
        val forged = handler.handleWake(sampleWake, ApprovalWakeDecision.Approve)
        assertIs<ApprovalWakeOutcome.Rejected>(forged)
        assertFalse(submitted, "Forged signature must never be submitted")
    }

    private fun sampleChallenge(): ApprovalPushPayload = ApprovalPushPayload(
        challengeId = "chl-prod-99",
        revision = 12L,
        planDigest = "sha256:$sampleDigest",
        nonce = "nonce-0123456789abcdef",
        expiresAtEpochMillis = 5_000L,
        summary = "Apply production schema migration",
        requireBiometricPresence = true,
        expectedDeviceId = "device:primary",
    )

    private fun generateP256KeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private fun signApproval(challenge: ApprovalPushPayload, keys: KeyPair, at: Long): ApprovalPresenceReceipt {
        val draft = ApprovalPresenceReceipt(
            challengeId = challenge.challengeId,
            revision = challenge.revision,
            planDigest = challenge.canonicalPlanDigest,
            nonce = challenge.nonce,
            deviceId = "device:primary",
            keyId = "key-approval-1",
            biometricPresent = true,
            attestedAtEpochMillis = at,
            signatureBase64Url = "",
        )
        return draft.copy(signatureBase64Url = sign(draft.canonicalSigningBytes(), keys))
    }

    private fun signDenial(
        challenge: ApprovalPushPayload,
        keys: KeyPair,
        reason: String,
        at: Long,
    ): ApprovalDenialReceipt {
        val draft = ApprovalDenialReceipt(
            challengeId = challenge.challengeId,
            revision = challenge.revision,
            deviceId = "device:primary",
            keyId = "key-approval-1",
            reason = reason,
            attestedAtEpochMillis = at,
            signatureBase64Url = "",
        )
        return draft.copy(signatureBase64Url = sign(draft.canonicalSigningBytes(), keys))
    }

    private fun sign(payload: ByteArray, keys: KeyPair): String = Signature.getInstance("SHA256withECDSAinP1363Format").run {
        initSign(keys.private)
        update(payload)
        Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
    }

    private fun jcaVerifier(keys: KeyPair): ApprovalSignatureVerifier =
        ApprovalSignatureVerifier { _, _, payload, sigB64 ->
            val raw = runCatching { Base64.getUrlDecoder().decode(sigB64) }.getOrNull() ?: return@ApprovalSignatureVerifier false
            runCatching {
                Signature.getInstance("SHA256withECDSAinP1363Format").apply {
                    initVerify(keys.public)
                    update(payload)
                }.verify(raw)
            }.getOrDefault(false)
        }
}
