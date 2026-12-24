package dev.shibasis.reaktor.core.adapters

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise

class WebPermissionAdapter(
    private val scope: dynamic = js("globalThis"),
) : PermissionAdapter<Unit>(Unit) {

    override suspend fun request(vararg permissions: String): Boolean =
        requestOptional(*permissions).values.all { it == PermissionResult.Granted }

    override suspend fun requestOptional(vararg permissions: String): Map<String, PermissionResult> =
        permissions.associateWith { permission -> requestSingle(permission) }

    override suspend fun getNotificationPermissionStatus(
        options: NotificationPermissionOptions,
    ): NotificationPermissionStatus {
        val notification = notificationConstructor()
            ?: return unavailableNotificationStatus("Browser notifications are unavailable in this runtime")
        if (!isSecureContext()) {
            return unavailableNotificationStatus("Browser notifications require a secure context")
        }
        val state = runCatching { notification.permission as? String }.getOrNull()
        return statusFromBrowserNotification(state)
    }

    override suspend fun requestNotificationPermission(
        options: NotificationPermissionOptions,
    ): NotificationPermissionStatus {
        val current = getNotificationPermissionStatus(options)
        if (current.state == NotificationPermissionState.Granted ||
            current.state == NotificationPermissionState.Denied ||
            current.state == NotificationPermissionState.Unavailable
        ) {
            return current
        }
        val notification = notificationConstructor()
            ?: return unavailableNotificationStatus("Browser notifications are unavailable in this runtime")
        val requested = requestBrowserNotificationPermission(notification)
            ?: return unavailableNotificationStatus("Browser notification permission request failed")
        return statusFromBrowserNotification(requested)
    }

    private suspend fun requestSingle(permission: String): PermissionResult = when (permission) {
        Permission.NOTIFICATIONS -> requestNotificationPermission().toPermissionResult()
        Permission.CAMERA -> requestMediaPermission("camera", video = true, audio = false)
        Permission.MICROPHONE -> requestMediaPermission("microphone", video = false, audio = true)
        Permission.GALLERY, Permission.STORAGE -> PermissionResult.Granted
        Permission.LOCATION -> queryLocationPermission()
        else -> PermissionResult.Denied.Unknown(Error("Unsupported browser permission: $permission"))
    }

    private suspend fun requestMediaPermission(
        permissionName: String,
        video: Boolean,
        audio: Boolean,
    ): PermissionResult {
        if (!isSecureContext()) {
            return PermissionResult.Denied.Unknown(Error("$permissionName requires a secure context"))
        }
        when (queryPermissionsApi(permissionName)) {
            "granted" -> return PermissionResult.Granted
            "denied" -> return PermissionResult.Denied.Forever
        }
        val mediaDevices = scope.navigator?.mediaDevices
        if (mediaDevices == null || jsTypeOf(mediaDevices.getUserMedia) != "function") {
            return PermissionResult.Denied.Unknown(Error("navigator.mediaDevices.getUserMedia is unavailable"))
        }
        val constraints: dynamic = js("({})")
        constraints.video = video
        constraints.audio = audio
        return try {
            val stream = awaitMediaStream(mediaDevices.getUserMedia(constraints))
            stopTracks(stream)
            PermissionResult.Granted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            mapMediaPermissionError(error)
        }
    }

    private suspend fun awaitMediaStream(promise: dynamic): dynamic = suspendCancellableCoroutine { cont ->
        var cancelled = false
        cont.invokeOnCancellation { cancelled = true }
        promise.unsafeCast<Promise<dynamic>>().then<Unit>(
            onFulfilled = { stream ->
                if (cancelled || !cont.isActive) {
                    stopTracks(stream)
                } else {
                    cont.resume(stream)
                }
            },
            onRejected = { error ->
                if (!cancelled && cont.isActive) {
                    cont.resumeWithException(error)
                }
            },
        )
    }

    private suspend fun queryLocationPermission(): PermissionResult {
        if (scope.navigator?.geolocation == null) {
            return PermissionResult.Denied.Unknown(Error("Browser geolocation is unavailable"))
        }
        return when (queryPermissionsApi("geolocation")) {
            "granted" -> PermissionResult.Granted
            "denied" -> PermissionResult.Denied.Forever
            else -> PermissionResult.Denied.Once
        }
    }

    private suspend fun queryPermissionsApi(name: String): String? {
        val permissions = scope.navigator?.permissions
        if (permissions == null || jsTypeOf(permissions.query) != "function") return null
        return runCatching {
            val descriptor: dynamic = js("({})")
            descriptor.name = name
            val result = permissions.query(descriptor).unsafeCast<Promise<dynamic>>().await()
            result?.state as? String
        }.getOrNull()
    }

    private suspend fun requestBrowserNotificationPermission(notification: dynamic): String? {
        if (jsTypeOf(notification.requestPermission) != "function") {
            return runCatching { notification.permission as? String }.getOrNull()
        }
        return runCatching {
            suspendCancellableCoroutine<String?> { continuation ->
                var settled = false
                fun finish(value: String?) {
                    if (!settled) {
                        settled = true
                        if (continuation.isActive) continuation.resume(value)
                    }
                }
                try {
                    val returned = notification.requestPermission { result: dynamic ->
                        finish(result as? String)
                    }
                    if (returned != null && jsTypeOf(returned.then) == "function") {
                        returned.unsafeCast<Promise<dynamic>>().then<Unit>(
                            onFulfilled = { value -> finish(value as? String) },
                            onRejected = { _ -> finish(null) },
                        )
                    } else if (returned is String) {
                        finish(returned)
                    }
                } catch (_: Throwable) {
                    finish(null)
                }
            }
        }.getOrNull()
    }

    private fun notificationConstructor(): dynamic {
        val ctor = scope.Notification
        return if (ctor != null && ctor != undefined) ctor else null
    }

    private fun isSecureContext(): Boolean = scope.isSecureContext != false

    private fun statusFromBrowserNotification(state: String?): NotificationPermissionStatus = when (state) {
        "granted" -> NotificationPermissionStatus(
            platform = PermissionPlatform.Js,
            state = NotificationPermissionState.Granted,
            canRequest = false,
            appNotificationsEnabled = true,
        )
        "denied" -> NotificationPermissionStatus(
            platform = PermissionPlatform.Js,
            state = NotificationPermissionState.Denied,
            canRequest = false,
            appNotificationsEnabled = false,
        )
        "default" -> NotificationPermissionStatus(
            platform = PermissionPlatform.Js,
            state = NotificationPermissionState.NotDetermined,
            canRequest = true,
            appNotificationsEnabled = false,
        )
        else -> unavailableNotificationStatus("Unsupported browser notification state")
    }

    private fun unavailableNotificationStatus(detail: String) = NotificationPermissionStatus(
        platform = PermissionPlatform.Js,
        state = NotificationPermissionState.Unavailable,
        canRequest = false,
        appNotificationsEnabled = false,
        detail = detail,
    )

    private fun mapMediaPermissionError(error: Throwable): PermissionResult = when (error.asDynamic().name as? String) {
        "NotAllowedError", "PermissionDeniedError", "SecurityError" -> PermissionResult.Denied.Forever
        "NotFoundError", "DevicesNotFoundError" -> PermissionResult.Denied.Unknown(Error("Requested media device was not found"))
        else -> PermissionResult.Denied.Once
    }

    private fun stopTracks(stream: dynamic) {
        runCatching {
            val tracks = stream?.getTracks?.call(stream)
            val length = (tracks?.length as? Int) ?: 0
            for (index in 0 until length) {
                runCatching { tracks[index]?.stop() }
            }
        }
    }
}
