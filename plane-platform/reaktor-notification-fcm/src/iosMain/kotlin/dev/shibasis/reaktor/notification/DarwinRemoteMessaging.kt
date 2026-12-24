package dev.shibasis.reaktor.notification

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.framework.AppLaunchHandler
import dev.shibasis.reaktor.core.framework.AppleFirebaseRuntime
import dev.shibasis.reaktor.core.framework.Dispatch
import dev.shibasis.reaktor.core.framework.RemoteNotificationHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSUserDefaults
import platform.Foundation.base64EncodedStringWithOptions
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundFetchResult
import platform.UIKit.registerForRemoteNotifications
import platform.UserNotifications.UNNotification
import platform.UserNotifications.UNNotificationPresentationOptionBanner
import platform.UserNotifications.UNNotificationPresentationOptionList
import platform.UserNotifications.UNNotificationPresentationOptionSound
import platform.UserNotifications.UNNotificationPresentationOptions
import platform.UserNotifications.UNNotificationResponse
import platform.UserNotifications.UNUserNotificationCenter
import platform.UserNotifications.UNUserNotificationCenterDelegateProtocol
import platform.darwin.NSObject
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform

object DarwinRemoteMessaging : AppLaunchHandler, RemoteNotificationHandler {
    private const val ApnsBindingKey = "reaktor.fcm.apns_binding"
    private const val ResponseTimeoutMillis = 25_000L
    private var configured = false
    private var started = false
    private var apnsReady = false
    private var forgetting = false
    private var fetchAfterForget = false
    private var pendingApnsToken: NSData? = null
    private val messaging get() = AppleRemoteMessagingRuntime.current()

    private val notificationCenterDelegate =
        object : NSObject(), UNUserNotificationCenterDelegateProtocol {
            override fun userNotificationCenter(
                center: UNUserNotificationCenter,
                openSettingsForNotification: UNNotification?,
            ) {
                Logger.i { "Notification settings opened" }
            }

            override fun userNotificationCenter(
                center: UNUserNotificationCenter,
                didReceiveNotificationResponse: UNNotificationResponse,
                withCompletionHandler: () -> Unit,
            ) {
                val client = IosNotificationsRuntime.current()
                if (client == null) {
                    withCompletionHandler()
                    return
                }
                Dispatch.Default.launch {
                    try {
                        withTimeoutOrNull(ResponseTimeoutMillis) {
                            client.handleResponse(didReceiveNotificationResponse)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Logger.w(error) { "Notification response handling failed" }
                    } finally {
                        Dispatch.Main.launch { withCompletionHandler() }
                    }
                }
            }

            override fun userNotificationCenter(
                center: UNUserNotificationCenter,
                willPresentNotification: UNNotification,
                withCompletionHandler: (UNNotificationPresentationOptions) -> Unit,
            ) {
                val options = IosNotificationsRuntime.current()?.willPresent(willPresentNotification)
                    ?: (UNNotificationPresentationOptionBanner or
                        UNNotificationPresentationOptionSound or
                        UNNotificationPresentationOptionList)
                withCompletionHandler(options)
            }
        }

    /** [AppLaunchHandler]: configure Firebase + the messaging transport at launch. */
    override fun didFinishLaunching(application: UIApplication) {
        configure()
        start()
    }

    private fun configure() {
        if (configured) return
        UNUserNotificationCenter.currentNotificationCenter().delegate = notificationCenterDelegate
        AppleFirebaseRuntime.configure()
        messaging.autoInit(false)
        messaging.attachDelegate()
        AppleRemoteMessagingRuntime.observeToken { token ->
            Dispatch.Main.launch {
                if (apnsReady && !forgetting) IosNotificationsRuntime.current()?.recordFcmToken(token)
            }
        }
        IosNotificationsRuntime.installRemoteTransportStarter { Dispatch.Main.launch { start() } }
        IosNotificationsRuntime.installRemoteTokenForgetter {
            Dispatch.Main.launch { forgetToken() }
        }
        configured = true
    }

    private fun forgetToken() {
        if (forgetting) return
        forgetting = true
        NSUserDefaults.standardUserDefaults.removeObjectForKey(ApnsBindingKey)
        messaging.deleteToken { error ->
            if (error != null) Logger.w { "Could not delete the FCM token: ${error.localizedDescription}" }
            Dispatch.Main.launch {
                forgetting = false
                val queued = pendingApnsToken
                pendingApnsToken = null
                when {
                    queued != null -> didRegisterForRemoteNotifications(queued)
                    fetchAfterForget -> {
                        fetchAfterForget = false
                        fetchToken()
                    }
                }
            }
        }
    }

    private fun start() {
        if (!started) {
            UNUserNotificationCenter.currentNotificationCenter().delegate = notificationCenterDelegate
            messaging.autoInit(true)
            started = true
        }
        UIApplication.sharedApplication.registerForRemoteNotifications()
    }

    /** [RemoteNotificationHandler]: APNs registration succeeded. */
    override fun didRegisterForRemoteNotifications(deviceToken: NSData) {
        Logger.i { "APNs device token received (${deviceToken.length} bytes)" }
        IosNotificationsRuntime.current()?.recordApnsToken(deviceToken)
        started = true
        apnsReady = true
        messaging.setApnsToken(deviceToken)
        if (forgetting) {
            pendingApnsToken = deviceToken
            fetchAfterForget = true
            return
        }
        val binding = apnsBinding(deviceToken)
        if (NSUserDefaults.standardUserDefaults.stringForKey(ApnsBindingKey) != binding) {
            resetTokenForBinding(deviceToken, binding)
            return
        }
        fetchToken()
    }

    private fun resetTokenForBinding(deviceToken: NSData, binding: String) {
        forgetting = true
        messaging.deleteToken { error ->
            Dispatch.Main.launch {
                forgetting = false
                val queued = pendingApnsToken
                pendingApnsToken = null
                if (queued != null) {
                    didRegisterForRemoteNotifications(queued)
                    return@launch
                }
                if (error != null) {
                    Logger.w { "Could not reset stale FCM token: ${error.localizedDescription}" }
                    return@launch
                }
                messaging.setApnsToken(deviceToken)
                fetchToken(bindingToPersist = binding)
            }
        }
    }

    fun didReceiveRemoteNotification(
        userInfo: Map<Any?, *>,
        fetchCompletionHandler: (UIBackgroundFetchResult) -> Unit,
    ) {
        val envelope = NotificationEnvelope.fromDataMap(userInfo.toPushDataMap())
        if (envelope.type != NotificationEnvelope.ClearType) {
            fetchCompletionHandler(UIBackgroundFetchResult.UIBackgroundFetchResultNoData)
            return
        }
        val client = IosNotificationsRuntime.current()
        val conversationId = envelope.content.conversation?.id
        val badge = envelope.content.badge
        if (client == null || (conversationId == null && badge == null)) {
            fetchCompletionHandler(UIBackgroundFetchResult.UIBackgroundFetchResultNoData)
            return
        }
        Dispatch.Default.launch {
            var result = UIBackgroundFetchResult.UIBackgroundFetchResultNoData
            try {
                withTimeoutOrNull(ResponseTimeoutMillis) {
                    conversationId?.let { client.clearConversation(it) }
                    badge?.let { client.setBadge(it) }
                    result = UIBackgroundFetchResult.UIBackgroundFetchResultNewData
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Logger.w(error) { "Silent remote notification handling failed" }
                result = UIBackgroundFetchResult.UIBackgroundFetchResultFailed
            } finally {
                Dispatch.Main.launch { fetchCompletionHandler(result) }
            }
        }
    }

    @OptIn(ExperimentalNativeApi::class)
    private fun apnsBinding(deviceToken: NSData): String {
        val env = if (Platform.isDebugBinary) "sandbox" else "prod"
        val token = deviceToken.base64EncodedStringWithOptions(0u)
        return "$env:$token"
    }

    private fun fetchToken(bindingToPersist: String? = null) {
        messaging.requestToken { token, error ->
            Dispatch.Main.launch {
                when {
                    error != null -> Logger.e(error.localizedDescription) { "Failed to fetch FCM token" }
                    token != null -> {
                        bindingToPersist?.let {
                            NSUserDefaults.standardUserDefaults.setObject(it, forKey = ApnsBindingKey)
                        }
                        IosNotificationsRuntime.current()?.recordFcmToken(token)
                        Logger.i { "FCM token available (${token.length} chars)" }
                    }
                    else -> {
                        IosNotificationsRuntime.current()?.recordFcmToken(null)
                        Logger.w { "FCM token fetch returned null token and null error" }
                    }
                }
            }
        }
    }

    /** [RemoteNotificationHandler]: APNs registration failed. */
    override fun didFailToRegisterForRemoteNotifications(error: NSError) {
        Logger.e(error.localizedDescription) { "Failed to register for APNs" }
    }
}

private fun Map<Any?, *>.toPushDataMap(): Map<String, String> = buildMap {
    for ((key, value) in this@toPushDataMap) {
        if (key != null && value != null) put(key.toString(), value.toString())
    }
}
