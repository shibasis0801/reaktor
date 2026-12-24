package dev.shibasis.reaktor.notification.ownership

import dev.shibasis.reaktor.notification.ApprovalPresenceReceipt
import dev.shibasis.reaktor.notification.ApprovalPushPayload
import dev.shibasis.reaktor.notification.ApprovalSignatureVerifier
import dev.shibasis.reaktor.notification.InMemoryNotificationsClient
import dev.shibasis.reaktor.notification.NotificationDispatchPayload
import dev.shibasis.reaktor.notification.NotificationPlatform
import dev.shibasis.reaktor.notification.NotificationPresentationFeature
import dev.shibasis.reaktor.notification.NotificationSchedulingFeature
import dev.shibasis.reaktor.notification.SealedNotice
import dev.shibasis.reaktor.notification.approval.ApprovalRetrievalResult
import dev.shibasis.reaktor.notification.approval.ApprovalSignedDecision
import dev.shibasis.reaktor.notification.approval.ApprovalSubmitOutcome
import dev.shibasis.reaktor.notification.approval.ApprovalWakeDecision
import dev.shibasis.reaktor.notification.approval.ApprovalWakeHandler
import dev.shibasis.reaktor.notification.approval.ApprovalWakeOutcome
import dev.shibasis.reaktor.notification.approval.ApprovalWakePush
import dev.shibasis.reaktor.notification.approval.ApprovalWakeReplayGuard
import dev.shibasis.reaktor.notification.capabilityName
import kotlinx.coroutines.runBlocking
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnershipAndIsolationTest {
    @Test
    fun localOnlyClientReportsSplitOwnershipWithoutRemotePushOrNativeCrypto() = runBlocking {
        val client = InMemoryNotificationsClient(NotificationPlatform.Android)
        val caps = client.getPlatformCapabilities()
        val profile = OwnershipProfile.fromClient(client, caps)

        assertFalse(profile.remotePushInstalled)
        assertFalse(profile.sealedPreviewsInstalled)
        assertFalse(profile.linksNativeSecurityCrypto)
        assertTrue(profile.admits(caps))
        assertEquals(
            setOf(DeliveryOwnershipSlice.LocalCore, DeliveryOwnershipSlice.ApprovalWake),
            profile.activeSlices,
        )

        val untruthfulRemote = caps.copy(
            schedulingFeatures = caps.schedulingFeatures + NotificationSchedulingFeature.RemotePush,
        )
        assertFalse(profile.admits(untruthfulRemote))

        val untruthfulSealed = caps.copy(
            presentationFeatures = caps.presentationFeatures + NotificationPresentationFeature.SealedNotices,
        )
        assertFalse(profile.admits(untruthfulSealed))
    }

    @Test
    fun isolatedE2eeBoundaryStaysFailClosedAndSanitizesPushPayloads() = runBlocking {
        val previews = IsolatedE2eePolicy.inactivePreviews()
        assertTrue(previews.hidden())
        previews.setHidden(false)
        assertTrue(previews.hidden())
        val notice = SealedNotice(
            conversationId = "c-1",
            messageId = "m-1",
            epoch = 1L,
            senderUserId = "u-1",
            senderDeviceId = "dev-1",
            envelope = "ZW52",
            header = "aGRy",
            commitment = "Y210",
            ciphertext = "Y3R4",
        )
        assertNull(previews.open(notice) { _, _ -> "never shown" })

        val encodedNotice = assertNotNull(notice.encode())
        val challenge = sampleChallenge()
        val tainted = sampleDispatch(
            capabilities = listOf(NotificationPresentationFeature.SealedNotices.capabilityName),
            data = mapOf(
                SealedNotice.DataKey to encodedNotice,
                ApprovalPushPayload.DATA_KEY to assertNotNull(challenge.encode()),
            ),
        )
        assertFalse(IsolatedE2eePolicy.isSafeSealedDispatch(tainted))
        val sanitized = IsolatedE2eePolicy.sanitizeDispatch(tainted)
        assertFalse(ApprovalPushPayload.DATA_KEY in sanitized.data)
        assertEquals(encodedNotice, sanitized.data[SealedNotice.DataKey])
        assertTrue(IsolatedE2eePolicy.isSafeSealedDispatch(sanitized))

        val incapable = sampleDispatch(
            capabilities = emptyList(),
            data = mapOf(SealedNotice.DataKey to encodedNotice),
        )
        assertFalse(IsolatedE2eePolicy.isSafeSealedDispatch(incapable))
        assertFalse(SealedNotice.DataKey in IsolatedE2eePolicy.sanitizeDispatch(incapable).data)
    }

    @Test
    fun approvalWakeProjectsContentFreeEnvelopeAndRejectsCrossWakeChallengeReplay() = runBlocking {
        val keys = generateP256KeyPair()
        val challenge = sampleChallenge()
        val guard = ApprovalWakeReplayGuard()
        val wakeA = ApprovalWakePush(
            wakeId = "wake_aaaa0123456789abcdef0123456789",
            hostId = "host-studio-01",
            deviceId = "device:primary",
            expiresAtEpochMillis = 5_000L,
        )
        val wakeB = wakeA.copy(wakeId = "wake_bbbb0123456789abcdef0123456789")

        val envelope = wakeA.toGenericEnvelope()
        assertEquals(ApprovalWakePush.GENERIC_ALERT_TITLE, envelope.content.title)
        assertEquals(ApprovalWakePush.GENERIC_ALERT_BODY, envelope.content.body)
        assertEquals(ApprovalWakePush.APPROVAL_CATEGORY_ID, envelope.categoryId)
        assertTrue(ApprovalWakePush.isContentFreeDataMap(envelope.data))

        var submits = 0
        val handler = ApprovalWakeHandler(
            expectedDeviceId = "device:primary",
            replayGuard = guard,
            retriever = { ApprovalRetrievalResult.Retrieved(challenge) },
            signer = { ch, _ -> ApprovalSignedDecision.Approved(signReceipt(ch, keys, 2_000L)) },
            signatureVerifier = jcaVerifier(keys),
            submitter = { _, _ ->
                submits += 1
                ApprovalSubmitOutcome.Confirmed
            },
            nowMillis = { 2_000L },
        )

        assertIs<ApprovalWakeOutcome.Settled>(handler.handleWake(wakeA, ApprovalWakeDecision.Approve))
        assertEquals(1, submits)
        assertEquals(ApprovalWakeOutcome.RejectedReplay, handler.handleWake(wakeB, ApprovalWakeDecision.Approve))
        assertEquals(1, submits)
    }

    @Test
    fun coreNotificationModuleDoesNotRequireSealedSecurityModuleAtRuntime() {
        val sealedLoaded = runCatching {
            Class.forName("dev.shibasis.reaktor.notification.SealedNoticePreviews")
        }.isSuccess
        assertFalse(sealedLoaded, ":reaktor-notification must stay isolated from :reaktor-notification-sealed")
    }

    private fun sampleDispatch(
        capabilities: List<String>,
        data: Map<String, String>,
    ): NotificationDispatchPayload = NotificationDispatchPayload(
        deliveryId = "del-1",
        notificationId = "notif-1",
        endpointId = "ep-1",
        userId = "user-1",
        platform = "android",
        provider = "fcm",
        token = "tok-1",
        title = "New message",
        body = "Open to view",
        categoryId = "messages",
        dryRun = false,
        data = data,
        capabilities = capabilities,
    )

    private fun sampleChallenge(): ApprovalPushPayload = ApprovalPushPayload(
        challengeId = "chl-prod-101",
        revision = 4L,
        planDigest = "sha256:${"c".repeat(64)}",
        nonce = "nonce-0123456789abcdef",
        expiresAtEpochMillis = 5_000L,
        summary = "Promote release",
        expectedDeviceId = "device:primary",
    )

    private fun generateP256KeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private fun signReceipt(challenge: ApprovalPushPayload, keys: KeyPair, at: Long): ApprovalPresenceReceipt {
        val draft = ApprovalPresenceReceipt(
            challengeId = challenge.challengeId,
            revision = challenge.revision,
            planDigest = challenge.canonicalPlanDigest,
            nonce = challenge.nonce,
            deviceId = "device:primary",
            keyId = "key-1",
            biometricPresent = true,
            attestedAtEpochMillis = at,
            signatureBase64Url = "",
        )
        val sig = Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initSign(keys.private)
            update(draft.canonicalSigningBytes())
            Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
        }
        return draft.copy(signatureBase64Url = sig)
    }

    private fun jcaVerifier(keys: KeyPair): ApprovalSignatureVerifier =
        ApprovalSignatureVerifier { _, _, payload, sigB64 ->
            try {
                val raw = Base64.getUrlDecoder().decode(sigB64)
                Signature.getInstance("SHA256withECDSAinP1363Format").apply {
                    initVerify(keys.public)
                    update(payload)
                }.verify(raw)
            } catch (_: Exception) {
                false
            }
        }
}
