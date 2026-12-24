package dev.shibasis.reaktor.notification.approval

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.notification.NotificationContent
import dev.shibasis.reaktor.notification.NotificationEnvelope
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class ApprovalWakePlatform { Android, Ios }

/**
 * Strictly content-free APNs/FCM wake signal for mandatory production approval gates.
 *
 * Carries only opaque routing identifiers (`wakeId`, `hostId`, `deviceId`) and an absolute expiry.
 * Challenge nonces, plan digests, summaries, commands, prompts, diffs, and secrets are NEVER placed
 * in push payloads — the mobile app or extension retrieves them strictly over an authenticated channel.
 */
@Serializable
data class ApprovalWakePush(
    val schemaVersion: Int = SCHEMA_VERSION,
    val wakeId: String,
    val hostId: String,
    val deviceId: String,
    val expiresAtEpochMillis: Long,
    val critical: Boolean = true,
) {
    fun isExpired(nowEpochMillis: Long): Boolean = nowEpochMillis >= expiresAtEpochMillis

    fun isValid(): Boolean =
        schemaVersion == SCHEMA_VERSION &&
            critical &&
            OPAQUE_ID_REGEX.matches(wakeId) &&
            wakeId.length in MIN_WAKE_ID_LENGTH..MAX_ID_LENGTH &&
            HOST_ID_REGEX.matches(hostId) &&
            hostId.length in 2..MAX_ID_LENGTH &&
            deviceId.isNotBlank() &&
            deviceId.length <= MAX_ID_LENGTH &&
            deviceId.none(Char::isISOControl) &&
            expiresAtEpochMillis > 0L

    fun encode(): String? = takeIf(ApprovalWakePush::isValid)
        ?.let { json.encodeToString(it) }
        ?.takeIf { it.encodeToByteArray().size <= MAX_WAKE_BYTES }

    fun toWakeDataMap(): Map<String, String> {
        require(isValid()) { "Refused to serialize an invalid or non-critical ApprovalWakePush" }
        return mapOf(
            KEY_VERSION to schemaVersion.toString(),
            KEY_KIND to WAKE_KIND,
            KEY_WAKE_ID to wakeId,
            KEY_HOST_ID to hostId,
            KEY_DEVICE_ID to deviceId,
            KEY_EXPIRES_AT to expiresAtEpochMillis.toString(),
            KEY_CRITICAL to "true",
        )
    }

    /** Projects this wake signal into a generic, content-free [NotificationEnvelope] for local notification UI. */
    fun toGenericEnvelope(): NotificationEnvelope {
        require(isValid()) { "Refused to project an invalid or non-critical ApprovalWakePush" }
        return NotificationEnvelope(
            id = wakeId,
            type = WAKE_KIND,
            categoryId = APPROVAL_CATEGORY_ID,
            content = NotificationContent(
                title = GENERIC_ALERT_TITLE,
                body = GENERIC_ALERT_BODY,
                threadId = hostId,
            ),
            correlationId = wakeId,
            data = toWakeDataMap(),
        )
    }

    /**
     * Builds an FCM HTTP v1 request JSON body delivering a strictly content-free wake push.
     * Android receives a high-priority data-only wake message; iOS receives a generic alert or
     * silent background wake carrying zero sensitive payload fields.
     */
    fun toFcmWakeMessageJson(
        deviceToken: String,
        platform: ApprovalWakePlatform,
        nowEpochMillis: Long,
        silentApns: Boolean = false,
    ): String {
        require(isValid()) { "Cannot send invalid ApprovalWakePush" }
        require(deviceToken.isNotBlank() && deviceToken.none(Char::isISOControl)) { "Invalid push token" }
        val remainingSeconds = ((expiresAtEpochMillis - nowEpochMillis) / 1000L).coerceAtLeast(1L)
        val data = toWakeDataMap()
        val message = buildJsonObject {
            put("token", deviceToken)
            put("data", buildJsonObject { data.forEach { (k, v) -> put(k, v) } })
            when (platform) {
                ApprovalWakePlatform.Android -> put(
                    "android",
                    buildJsonObject {
                        put("priority", "HIGH")
                        put("ttl", "${remainingSeconds}s")
                        put("collapse_key", collapseKey())
                    },
                )

                ApprovalWakePlatform.Ios -> put("apns", apnsEnvelope(nowEpochMillis, silentApns))
            }
        }
        return buildJsonObject { put("message", message) }.toString()
    }

    /** Builds a direct APNs JSON payload + header map with zero sensitive approval content. */
    fun toApnsWakePayload(nowEpochMillis: Long, silent: Boolean = false): ApnsWakePayload {
        require(isValid()) { "Cannot send invalid ApprovalWakePush" }
        val expirationEpochSeconds = (expiresAtEpochMillis / 1000L).coerceAtLeast(nowEpochMillis / 1000L + 1L)
        val headers = mapOf(
            "apns-push-type" to if (silent) "background" else "alert",
            "apns-priority" to if (silent) "5" else "10",
            "apns-expiration" to expirationEpochSeconds.toString(),
            "apns-collapse-id" to collapseKey(),
        )
        val aps = buildJsonObject {
            if (silent) {
                put("content-available", 1)
            } else {
                put(
                    "alert",
                    buildJsonObject {
                        put("title", GENERIC_ALERT_TITLE)
                        put("body", GENERIC_ALERT_BODY)
                    },
                )
                put("sound", "default")
                put("category", APPROVAL_CATEGORY_ID)
                put("interruption-level", "time-sensitive")
                put("mutable-content", 1)
            }
        }
        val body = buildJsonObject {
            put("aps", aps)
            toWakeDataMap().forEach { (k, v) -> put(k, v) }
        }.toString()
        return ApnsWakePayload(headers = headers, bodyJson = body)
    }

    private fun apnsEnvelope(nowEpochMillis: Long, silent: Boolean) = buildJsonObject {
        val apns = toApnsWakePayload(nowEpochMillis, silent)
        put("headers", buildJsonObject { apns.headers.forEach { (k, v) -> put(k, v) } })
        put("payload", json.parseToJsonElement(apns.bodyJson))
    }

    private fun collapseKey(): String = "approval:$wakeId".take(MAX_COLLAPSE_KEY_LENGTH)

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val WAKE_KIND: String = "reaktor.approval.wake.v1"
        const val APPROVAL_CATEGORY_ID: String = "reaktor.approval.gate"
        const val MAX_WAKE_BYTES: Int = 512
        const val GENERIC_ALERT_TITLE: String = "Approval required"
        const val GENERIC_ALERT_BODY: String = "Open on your paired device to review"

        const val KEY_VERSION: String = "reaktor_wake_v"
        const val KEY_KIND: String = "reaktor_wake_kind"
        const val KEY_WAKE_ID: String = "reaktor_wake_id"
        const val KEY_HOST_ID: String = "reaktor_host_id"
        const val KEY_DEVICE_ID: String = "reaktor_device_id"
        const val KEY_EXPIRES_AT: String = "reaktor_wake_exp"
        const val KEY_CRITICAL: String = "reaktor_wake_critical"

        val ALLOWED_DATA_KEYS: Set<String> = setOf(
            KEY_VERSION,
            KEY_KIND,
            KEY_WAKE_ID,
            KEY_HOST_ID,
            KEY_DEVICE_ID,
            KEY_EXPIRES_AT,
            KEY_CRITICAL,
        )

        private const val MIN_WAKE_ID_LENGTH: Int = 16
        private const val MAX_ID_LENGTH: Int = 128
        private const val MAX_COLLAPSE_KEY_LENGTH: Int = 64
        private val OPAQUE_ID_REGEX = Regex("^[A-Za-z0-9_-]+$")
        private val HOST_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")

        fun isContentFreeDataMap(data: Map<*, *>): Boolean =
            data.keys.all { key -> key is String && key in ALLOWED_DATA_KEYS }

        fun fromPushData(data: Map<*, *>): ApprovalWakePush? {
            if (data.isEmpty() || !isContentFreeDataMap(data)) return null
            val version = (data[KEY_VERSION] as? String)?.toIntOrNull() ?: return null
            val kind = data[KEY_KIND] as? String ?: return null
            if (kind != WAKE_KIND) return null
            val wakeId = data[KEY_WAKE_ID] as? String ?: return null
            val hostId = data[KEY_HOST_ID] as? String ?: return null
            val deviceId = data[KEY_DEVICE_ID] as? String ?: return null
            val expiresAt = (data[KEY_EXPIRES_AT] as? String)?.toLongOrNull() ?: return null
            val critical = (data[KEY_CRITICAL] as? String)?.toBooleanStrictOrNull() ?: return null
            return ApprovalWakePush(
                schemaVersion = version,
                wakeId = wakeId,
                hostId = hostId,
                deviceId = deviceId,
                expiresAtEpochMillis = expiresAt,
                critical = critical,
            ).takeIf(ApprovalWakePush::isValid)
        }

        fun decode(rawJson: String): ApprovalWakePush? = rawJson
            .takeIf { it.length <= MAX_WAKE_BYTES && it.encodeToByteArray().size <= MAX_WAKE_BYTES }
            ?.let { runCatching { json.decodeFromString<ApprovalWakePush>(it) }.getOrNull() }
            ?.takeIf(ApprovalWakePush::isValid)
    }
}

@Serializable
data class ApnsWakePayload(
    val headers: Map<String, String>,
    val bodyJson: String,
)
