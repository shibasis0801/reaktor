package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.Response
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.js.JsExport

@JsExport
@Serializable
data class NotificationEndpointInput(
    val platform: String = "",
    val provider: String = "",
    val token: String = "",
    val projectId: String? = null,
    val deviceId: String? = null,
    val appId: String? = null,
    val appVersion: String? = null,
    val locale: String? = null,
    val permissionState: String? = null,
    val capabilities: List<String> = emptyList(),
)

@JsExport
@Serializable
data class NotificationEndpointRecord(
    val id: String,
    val userId: String,
    val platform: String,
    val provider: String,
    val tokenTail: String,
    val projectId: String? = null,
    val deviceId: String? = null,
    val permissionState: String? = null,
    val enabled: Boolean = true,
    val updatedAt: String = "",
)

@JsExport
@Serializable
data class NotificationPreferenceRecord(
    val userId: String,
    val categoryId: String,
    val enabled: Boolean,
    val updatedAt: String = "",
)

@JsExport
@Serializable
data class NotificationDeliveryRecord(
    val id: String,
    val userId: String,
    val endpointId: String,
    val status: String,
    val title: String,
    val body: String,
    val dryRun: Boolean = true,
    val createdAt: String = "",
)

@JsExport
@Serializable
data class NotificationInboxRecord(
    val id: String,
    val categoryId: String,
    val title: String,
    val body: String,
    val link: String = "",
    val createdAt: String = "",
    val readAt: String? = null,
    val kind: String? = null,
)

object NotificationDeliveryStatuses {
    const val Queued = "queued"
    const val DryRunAccepted = "dry_run_accepted"
    const val Sent = "sent"
    const val UnsupportedProvider = "unsupported_provider"
    const val MissingProjectId = "missing_project_id"
}

@Serializable
data class NotificationDispatchPayload(
    val deliveryId: String,
    val notificationId: String,
    val endpointId: String,
    val userId: String,
    val platform: String,
    val provider: String,
    val token: String,
    val projectId: String? = null,
    val title: String,
    val body: String,
    val categoryId: String,
    val dryRun: Boolean,
    val type: String = "reaktor.notification.delivery",
    val route: NotificationRoute = NotificationRoute.None,
    val data: Map<String, String> = emptyMap(),
    val sender: NotificationPerson? = null,
    val conversation: NotificationConversation? = null,
    val capabilities: List<String> = emptyList(),
    val badge: Int? = null,
) : Request()

@Serializable
data class NotificationDispatchResult(
    val deliveryId: String,
    val notificationId: String,
    val endpointId: String,
    val status: String,
    val dispatched: Boolean,
    val dryRun: Boolean,
    @Transient override val statusCode: StatusCode = StatusCode.OK,
) : Response()

@Serializable
data class NotificationDispatchState(
    val deliveryId: String,
    val notificationId: String,
    val endpointId: String,
    val status: String,
    val dispatched: Boolean,
    val dryRun: Boolean,
    val title: String,
    val categoryId: String,
    val updatedAt: String,
)

@Serializable
data class NotificationDispatchStateSnapshot(
    val state: NotificationDispatchState? = null,
) : Response()

@Serializable
class NotificationDispatchStateRequest : Request()

fun NotificationDispatchPayload.envelope(): NotificationEnvelope =
    NotificationEnvelope(
        id = notificationId,
        type = type,
        categoryId = categoryId,
        content = NotificationContent(
            title = title,
            body = body,
            threadId = conversation?.id,
            sender = sender,
            conversation = conversation,
            badge = badge,
        ),
        route = route,
        correlationId = deliveryId,
        data = data.filter { (key, value) ->
            key != SealedNotice.DataKey || NotificationPresentationFeature.SealedNotices.capabilityName in capabilities && SealedNotice.decode(value) != null
        } + ("delivery_id" to deliveryId),
    )

fun NotificationDispatchPayload.providerData(): Map<String, String> =
    envelope().toDataMap()

val NotificationDispatchPayload.drawsItself: Boolean
    get() = platform.equals(NotificationPlatform.Android.name, ignoreCase = true) &&
        NotificationPresentationFeature.DataMessages.capabilityName in capabilities

fun NotificationDispatchPayload.fcmRequestBody(): String {
    val initial = buildFcmMessageJson()
    if (initial.encodeToByteArray().size <= MaxFcmPayloadBytes) return initial

    val unsealed = if (SealedNotice.DataKey in data) copy(data = data - SealedNotice.DataKey) else this
    val withoutSealed = if (unsealed !== this) unsealed.buildFcmMessageJson() else initial
    if (withoutSealed.encodeToByteArray().size <= MaxFcmPayloadBytes) return withoutSealed

    val shortened = unsealed.copy(
        title = unsealed.title.truncateChars(TruncatedTitleLength),
        body = unsealed.body.truncateChars(TruncatedBodyLength),
    )
    val withShortText = shortened.buildFcmMessageJson()
    if (withShortText.encodeToByteArray().size <= MaxFcmPayloadBytes) return withShortText

    val minimal = shortened.copy(
        body = shortened.body.truncateChars(MinimalBodyLength),
        data = shortened.data.filterKeys { it in EssentialDataKeys },
    )
    return minimal.buildFcmMessageJson()
}

private fun NotificationDispatchPayload.buildFcmMessageJson(): String {
    val providerData = providerData()
    val isAndroid = platform.equals(NotificationPlatform.Android.name, ignoreCase = true)
    val isIos = platform.equals(NotificationPlatform.Ios.name, ignoreCase = true)
    val isClear = type == NotificationEnvelope.ClearType
    val dataObject = buildJsonObject {
        providerData.forEach { (key, value) -> put(key, value) }
    }
    val message = buildJsonObject {
        put("token", token)
        if (!drawsItself && !isClear) {
            put(
                "notification",
                buildJsonObject {
                    put("title", title)
                    put("body", body)
                },
            )
        }
        put("data", dataObject)
        if (!isIos) putAndroidBlock(this@buildFcmMessageJson, isClear)
        if (!isAndroid) putApnsBlock(this@buildFcmMessageJson, isClear, providerData)
    }
    return buildJsonObject { put("message", message) }.toString()
}

private fun JsonObjectBuilder.putAndroidBlock(payload: NotificationDispatchPayload, isClear: Boolean) {
    val android = buildJsonObject {
        if (isClear) {
            put("priority", "NORMAL")
            put("ttl", ClearAndroidTtl)
            payload.conversation?.id?.takeIf { it.isNotBlank() }?.let {
                put("collapse_key", "clear:$it")
            }
        } else {
            put("priority", "HIGH")
            if (!payload.drawsItself) {
                put(
                    "notification",
                    buildJsonObject {
                        put("channel_id", payload.categoryId)
                        put("tag", payload.notificationId)
                        put("notification_priority", "PRIORITY_HIGH")
                        put("default_sound", true)
                    },
                )
            }
        }
    }
    put("android", android)
}

private fun JsonObjectBuilder.putApnsBlock(
    payload: NotificationDispatchPayload,
    isClear: Boolean,
    providerData: Map<String, String>,
) {
    val nowSeconds = Clock.nowEpochMillis() / 1000L
    put(
        "apns",
        buildJsonObject {
            if (isClear) putApnsClear(payload, nowSeconds) else putApnsAlert(payload, nowSeconds, providerData)
        },
    )
}

private fun JsonObjectBuilder.putApnsClear(payload: NotificationDispatchPayload, nowSeconds: Long) {
    val headers = buildJsonObject {
        put("apns-push-type", "background")
        put("apns-priority", "5")
        put("apns-expiration", (nowSeconds + ClearExpirationSeconds).toString())
        payload.conversation?.id?.takeIf { it.isNotBlank() }?.let {
            put("apns-collapse-id", "clear:$it".take(MaxApnsCollapseIdLength))
        }
    }
    val aps = buildJsonObject {
        put("content-available", 1)
        payload.badge?.let { put("badge", it) }
    }
    put("headers", headers)
    put("payload", buildJsonObject { put("aps", aps) })
}

private fun JsonObjectBuilder.putApnsAlert(
    payload: NotificationDispatchPayload,
    nowSeconds: Long,
    providerData: Map<String, String>,
) {
    val groupSubtitle = payload.conversation
        ?.takeIf { it.group }
        ?.title
        ?.takeIf { it.isNotBlank() && it != payload.title }
    val headers = buildJsonObject {
        put("apns-priority", "10")
        put("apns-push-type", "alert")
        put("apns-collapse-id", payload.notificationId.take(MaxApnsCollapseIdLength))
        put("apns-expiration", (nowSeconds + AlertExpirationSeconds).toString())
    }
    val alert = buildJsonObject {
        put("title", payload.title)
        groupSubtitle?.let { put("subtitle", it) }
        put("body", payload.body)
    }
    val aps = buildJsonObject {
        put("alert", alert)
        put("category", payload.categoryId)
        put("thread-id", payload.conversation?.id ?: payload.data["chatId"] ?: payload.categoryId)
        put("sound", "default")
        put("interruption-level", "active")
        payload.badge?.let { put("badge", it) }
        if (payload.sender != null || "data_${SealedNotice.DataKey}" in providerData) {
            put("mutable-content", 1)
        }
    }
    put("headers", headers)
    put("payload", buildJsonObject { put("aps", aps) })
}

private const val MaxFcmPayloadBytes = 4096
private const val ClearAndroidTtl = "300s"
private const val ClearExpirationSeconds = 300L
private const val AlertExpirationSeconds = 86_400L
private const val MaxApnsCollapseIdLength = 64
private const val TruncatedTitleLength = 120
private const val TruncatedBodyLength = 256
private const val MinimalBodyLength = 120
private val EssentialDataKeys = setOf("chatId", "link", "inboxId", "delivery_id")

private fun String.truncateChars(limit: Int): String =
    if (length <= limit) this else take((limit - 1).coerceAtLeast(1)) + "…"

fun NotificationDispatchPayload.dispatchResult(
    status: String,
    dispatched: Boolean,
    dryRun: Boolean,
): NotificationDispatchResult =
    NotificationDispatchResult(
        deliveryId = deliveryId,
        notificationId = notificationId,
        endpointId = endpointId,
        status = status,
        dispatched = dispatched,
        dryRun = dryRun,
    )

fun NotificationDispatchResult.toState(
    payload: NotificationDispatchPayload,
    updatedAt: String,
): NotificationDispatchState =
    NotificationDispatchState(
        deliveryId = deliveryId,
        notificationId = notificationId,
        endpointId = endpointId,
        status = status,
        dispatched = dispatched,
        dryRun = dryRun,
        title = payload.title,
        categoryId = payload.categoryId,
        updatedAt = updatedAt,
    )
