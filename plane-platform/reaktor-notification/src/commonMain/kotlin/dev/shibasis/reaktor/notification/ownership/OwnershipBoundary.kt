package dev.shibasis.reaktor.notification.ownership

import dev.shibasis.reaktor.notification.ApprovalPushPayload
import dev.shibasis.reaktor.notification.NoticePreviews
import dev.shibasis.reaktor.notification.NotificationDispatchPayload
import dev.shibasis.reaktor.notification.NotificationPlatform
import dev.shibasis.reaktor.notification.NotificationPlatformCapabilities
import dev.shibasis.reaktor.notification.NotificationPresentationFeature
import dev.shibasis.reaktor.notification.NotificationSchedulingFeature
import dev.shibasis.reaktor.notification.NotificationsClient
import dev.shibasis.reaktor.notification.SealedNotice
import dev.shibasis.reaktor.notification.capabilityName
import kotlinx.serialization.Serializable

/**
 * Distinct ownership slices across the split notification modules:
 * - [LocalCore]: `:reaktor-notification` (local scheduling, channels, contracts, zero Firebase/MLS)
 * - [RemotePushTransport]: `:reaktor-notification-fcm` (or custom push transport)
 * - [SealedE2eePreviews]: `:reaktor-notification-sealed` (isolated E2EE opening via `:reaktor-security`)
 * - [ListenerAccess]: `:reaktor-notification-listener` (Android NotificationListenerService)
 * - [ServiceExtension]: `:reaktor-notification-service` (iOS Notification Service Extension)
 * - [ApprovalWake]: strictly content-free wake routing for mandatory production approval gates
 */
@Serializable
enum class DeliveryOwnershipSlice {
    LocalCore,
    RemotePushTransport,
    SealedE2eePreviews,
    ListenerAccess,
    ServiceExtension,
    ApprovalWake,
}

@Serializable
data class OwnershipProfile(
    val platform: NotificationPlatform,
    val remotePushInstalled: Boolean,
    val remotePushProvider: String? = null,
    val sealedPreviewsInstalled: Boolean = false,
    val listenerInstalled: Boolean = false,
    val approvalWakeSupported: Boolean = true,
) {
    init {
        require(!remotePushInstalled || remotePushProvider == null || remotePushProvider.isNotBlank()) {
            "remotePushProvider cannot be blank when specified"
        }
    }

    val linksNativeSecurityCrypto: Boolean
        get() = sealedPreviewsInstalled

    val activeSlices: Set<DeliveryOwnershipSlice>
        get() = buildSet {
            add(DeliveryOwnershipSlice.LocalCore)
            if (remotePushInstalled) add(DeliveryOwnershipSlice.RemotePushTransport)
            if (sealedPreviewsInstalled) add(DeliveryOwnershipSlice.SealedE2eePreviews)
            if (listenerInstalled) add(DeliveryOwnershipSlice.ListenerAccess)
            if (approvalWakeSupported) add(DeliveryOwnershipSlice.ApprovalWake)
        }

    /**
     * Verifies that advertised [NotificationPlatformCapabilities] never claim optional ownership
     * slices (remote push or sealed E2EE previews) that are not actually installed.
     */
    fun admits(capabilities: NotificationPlatformCapabilities): Boolean {
        val remoteOk = remotePushInstalled ||
            NotificationSchedulingFeature.RemotePush !in capabilities.schedulingFeatures
        val sealedOk = sealedPreviewsInstalled ||
            NotificationPresentationFeature.SealedNotices !in capabilities.presentationFeatures
        return remoteOk && sealedOk
    }

    companion object {
        fun fromClient(
            client: NotificationsClient,
            capabilities: NotificationPlatformCapabilities,
            remotePushProvider: String? = null,
            listenerInstalled: Boolean = false,
        ): OwnershipProfile = OwnershipProfile(
            platform = capabilities.platform,
            remotePushInstalled = NotificationSchedulingFeature.RemotePush in capabilities.schedulingFeatures,
            remotePushProvider = remotePushProvider,
            sealedPreviewsInstalled = client.sealedPreviews != null,
            listenerInstalled = listenerInstalled,
        )
    }
}

/**
 * Crypto-free enforcement boundary keeping `:reaktor-notification` strictly isolated from E2EE
 * native libraries (`:reaktor-security` / `:reaktor-notification-sealed`) while guaranteeing
 * fail-closed preview defaults and preventing unencrypted approval challenge smuggling on push wires.
 */
object IsolatedE2eePolicy {
    fun inactivePreviews(): NoticePreviews = HiddenOnlyPreviews

    fun isSafeSealedDispatch(payload: NotificationDispatchPayload): Boolean {
        if (ApprovalPushPayload.DATA_KEY in payload.data) return false
        val rawNotice = payload.data[SealedNotice.DataKey] ?: return true
        if (NotificationPresentationFeature.SealedNotices.capabilityName !in payload.capabilities) return false
        if (SealedNotice.decode(rawNotice) == null) return false
        return rawNotice !in payload.body && rawNotice !in payload.title
    }

    fun sanitizeDispatch(payload: NotificationDispatchPayload): NotificationDispatchPayload {
        val withoutChallenges = payload.data - ApprovalPushPayload.DATA_KEY
        val rawNotice = withoutChallenges[SealedNotice.DataKey]
        val keepSealed = rawNotice != null &&
            NotificationPresentationFeature.SealedNotices.capabilityName in payload.capabilities &&
            SealedNotice.decode(rawNotice) != null
        val cleanedData = if (keepSealed) withoutChallenges else withoutChallenges - SealedNotice.DataKey
        return if (cleanedData == payload.data) payload else payload.copy(data = cleanedData)
    }
}

private object HiddenOnlyPreviews : NoticePreviews {
    override suspend fun open(notice: SealedNotice, body: (SealedNotice, ByteArray) -> String?): String? = null

    override suspend fun hidden(): Boolean = true

    override suspend fun setHidden(hidden: Boolean) = Unit

    override suspend fun clear() = Unit
}
