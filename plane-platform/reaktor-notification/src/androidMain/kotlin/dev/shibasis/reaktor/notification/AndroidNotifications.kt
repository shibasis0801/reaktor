package dev.shibasis.reaktor.notification

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import dev.shibasis.reaktor.core.adapters.AndroidPermissionAdapter
import dev.shibasis.reaktor.core.adapters.NotificationPermissionOptions
import dev.shibasis.reaktor.core.adapters.NotificationPermissionStatus
import dev.shibasis.reaktor.core.framework.Dispatch
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.notification.approval.ApprovalWakePush
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** A token arrived from a transport the config never named — possible, but worth not calling FCM. */
private const val PROVIDER_UNKNOWN = "unknown"

/** No transport is installed at all, which is the normal state for a local-only app. */
private const val PROVIDER_NONE = "none"

data class AndroidNotificationsConfig(
    val fcmProjectId: String? = null,
    val defaultSmallIconName: String? = null,
    val smallIconResId: Int? = null,
    val autoDisplayRemoteMessages: Boolean = true,
    /**
     * How remote push reaches this app, or null for local notifications only.
     *
     * Supplied by a transport module — `FcmPushTransport` from `reaktor-notification-fcm`.
     * See [AndroidPushTransport] for why it is not linked in by default.
     */
    val pushTransport: AndroidPushTransport? = null,
    val selfName: String = "You",
    val categories: List<NotificationCategorySpec> = emptyList(),
    /** `AndroidSealedNoticePreviews(...)` from `:reaktor-notification-sealed`, or null for no previews. */
    val sealedPreviews: NoticePreviews? = null,
    val sealedPreviewBody: ((SealedNotice, ByteArray) -> String?)? = null,
)

class AndroidNotificationsClient(
    context: Context,
    internal val config: AndroidNotificationsConfig = AndroidNotificationsConfig(),
) : NotificationAdapter<Context>(context.applicationContext, AndroidPermissionAdapter(context)) {
    override val sealedPreviews: NoticePreviews? get() = config.sealedPreviews
    private val appContext = context.applicationContext

    // Process-wide rather than per-instance. What delivers a notification response on Android is
    // a BroadcastReceiver, which is scoped to the process and reaches whichever client happens to
    // be installed when it fires — while listeners are registered once, by application code that
    // has no reason to run again. An Activity that builds a client in onCreate therefore silently
    // orphans every listener the moment it is recreated: the action fires, the notification is
    // dismissed, and nothing else happens. Two clients in one process are always the same app, so
    // sharing the hub is both the fix and the honest model.
    private val events = AndroidNotificationsRuntime.events
    private val channelRegistry = AndroidNotificationChannelRegistry(appContext)
    private val renderer = AndroidNotificationRenderer(appContext, channelRegistry, config)
    private val scheduler = AndroidNotificationScheduler(appContext)

    override val devHarness: AndroidNotificationDevHarness = AndroidNotificationDevHarness(this)

    private var categories: List<NotificationCategorySpec> = emptyList()
    private var cachedToken: DevicePushToken? = null
    private val tokens = MutableSharedFlow<DevicePushToken>(replay = 1, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var foregroundPresentation = ForegroundPresentationPolicy()
    private var badgeCount: Int? = null
    private val preferences = mutableMapOf<String, Boolean>()
    private val scheduledIds = mutableSetOf<String>()
    private val deliveredIds = mutableSetOf<String>()

    init {
        AndroidNotificationsRuntime.install(this)
        if (config.categories.isNotEmpty()) {
            categories = config.categories
            channelRegistry.register(config.categories)
        }
    }

    override suspend fun getPermissions(options: NotificationPermissionOptions): NotificationPermissionStatus =
        permissionAdapter.getNotificationPermissionStatus(options.withCategoryIds())

    override suspend fun requestPermissions(options: NotificationPermissionOptions): NotificationPermissionStatus {
        return permissionAdapter.requestNotificationPermission(options.withCategoryIds())
    }

    private fun NotificationPermissionOptions.withCategoryIds(): NotificationPermissionOptions =
        copy(categoryIds = categoryIds.ifEmpty { categories.map { it.id } })

    override suspend fun getPlatformCapabilities(): NotificationPlatformCapabilities =
        NotificationPlatformCapabilities(
            platform = NotificationPlatform.Android,
            authorizationModes = setOf(
                NotificationAuthorizationMode.RuntimePermission,
                NotificationAuthorizationMode.AppSettings,
                NotificationAuthorizationMode.ChannelSettings,
            ),
            presentationFeatures = setOf(
                NotificationPresentationFeature.Alert,
                NotificationPresentationFeature.Sound,
                NotificationPresentationFeature.Badge,
                NotificationPresentationFeature.ForegroundPresentation,
                NotificationPresentationFeature.Grouping,
                NotificationPresentationFeature.Conversation,
                NotificationPresentationFeature.RichMedia,
                NotificationPresentationFeature.Progress,
                NotificationPresentationFeature.DataMessages,
            ) + if (sealedPreviews != null && config.sealedPreviewBody != null) setOf(NotificationPresentationFeature.SealedNotices) else emptySet(),
            actionFeatures = setOf(
                NotificationActionFeature.Tap,
                NotificationActionFeature.ActionButton,
                NotificationActionFeature.Dismiss,
                NotificationActionFeature.DirectReply,
                NotificationActionFeature.TextInput,
            ),
            schedulingFeatures = setOf(
                NotificationSchedulingFeature.LocalImmediate,
                NotificationSchedulingFeature.LocalDelayed,
                NotificationSchedulingFeature.LocalCalendar,
                NotificationSchedulingFeature.BackgroundSync,
                NotificationSchedulingFeature.CancelScheduled,
                NotificationSchedulingFeature.DeliveredInbox,
            ) + if (config.pushTransport != null) {
                setOf(NotificationSchedulingFeature.RemotePush)
            } else {
                emptySet()
            } + if (scheduler.canScheduleExact()) {
                setOf(NotificationSchedulingFeature.ExactDelivery)
            } else {
                emptySet()
            },
            extensionFeatures = setOf(
                NotificationExtensionFeature.ForegroundService,
                NotificationExtensionFeature.FullScreenIntent,
                NotificationExtensionFeature.Bubble,
            ),
        )

    override suspend fun registerCategories(categories: List<NotificationCategorySpec>) {
        this.categories = categories
        channelRegistry.register(categories)
    }

    override val tokenChanges: Flow<DevicePushToken> = tokens.asSharedFlow()

    override suspend fun getDeviceToken(): DevicePushToken? {
        // No transport is the normal case for a local-only app, and it is not a failure: there is
        // simply no remote endpoint to name.
        val transport = config.pushTransport ?: return null
        return transport.token()?.let { remember(pushToken(it, transport.providerId)) }
    }

    fun recordNewToken(token: String) {
        remember(pushToken(token, config.pushTransport?.providerId ?: PROVIDER_UNKNOWN))
        devHarness.recordToken(cachedToken)
    }

    private fun remember(token: DevicePushToken): DevicePushToken {
        val changed = cachedToken?.value != token.value
        cachedToken = token
        if (changed) tokens.tryEmit(token)
        return token
    }

    private fun pushToken(value: String, provider: String) = DevicePushToken(
        provider = provider,
        value = value,
        projectId = config.fcmProjectId,
        deviceId = appContext.notificationDeviceId(),
    )

    override suspend fun registerRemoteEndpoint(userId: String?): RegisterEndpointResult {
        val token = cachedToken ?: getDeviceToken()
        val provider = token?.provider ?: config.pushTransport?.providerId
        return RegisterEndpointResult(
            endpointId = token?.value?.let { "android-$provider-${it.hashCode() and 0x7fffffff}" }
                ?: "android-${provider ?: PROVIDER_NONE}-unavailable",
            registered = token != null,
            detail = when {
                config.pushTransport == null ->
                    "No push transport installed — add reaktor-notification-fcm to receive remote push"
                token == null -> "No device token available"
                else -> "Local endpoint probe only"
            },
        )
    }

    override suspend fun unregisterRemoteEndpoint() {
        cachedToken = null
        runCatchingCancellable { config.pushTransport?.forget() }
    }

    override suspend fun updatePreferences(command: UpdateNotificationPreferences) {
        preferences[command.categoryId] = command.enabled
    }

    override suspend fun scheduleLocal(request: LocalNotificationRequest): LocalNotificationId {
        return if (request.shouldScheduleLater()) {
            scheduler.schedule(request)
            scheduledIds += request.id
            LocalNotificationId(request.id)
        } else {
            renderer.show(request)
            deliveredIds += request.id
            LocalNotificationId(request.id)
        }
    }

    override suspend fun getState(): NotificationRuntimeState =
        NotificationRuntimeState(
            platform = NotificationPlatform.Android,
            permission = getPermissions(),
            capabilities = getPlatformCapabilities(),
            categories = categories,
            pendingLocalIds = scheduledIds.toList(),
            deliveredIds = deliveredIds.toList(),
            badge = badgeCount,
            foregroundPresentation = foregroundPresentation,
            preferences = preferences.toMap(),
            detail = "activeNotifications=${activeNotificationIds().size}",
        )

    override suspend fun setForegroundPresentation(policy: ForegroundPresentationPolicy) {
        foregroundPresentation = policy
    }

    override suspend fun setBadge(count: Int?) {
        badgeCount = count?.coerceAtLeast(0)
    }

    override suspend fun clearDelivered(ids: List<String>) {
        val manager = appContext.getSystemService(NotificationManager::class.java)
        if (ids.isEmpty()) {
            manager.cancelAll()
            deliveredIds.clear()
        } else {
            ids.forEach { id ->
                val code = id.notificationRequestCode()
                manager.cancel(code)
                manager.cancel(ConversationTag, code)
            }
            deliveredIds.removeAll(ids.toSet())
        }
    }

    override suspend fun cancelScheduled(ids: List<String>) {
        val targetIds = if (ids.isEmpty()) scheduledIds.toList() else ids
        targetIds.forEach(scheduler::cancel)
        scheduledIds.removeAll(targetIds.toSet())
    }

    override suspend fun openSettings(target: NotificationSettingsTarget) {
        val intent = when (target) {
            NotificationSettingsTarget.App -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
            NotificationSettingsTarget.ExactAlarms ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .setData(Uri.fromParts("package", appContext.packageName, null))
                } else {
                    // Nothing to grant before Android 12 - exact alarms were simply allowed.
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
                }

            is NotificationSettingsTarget.Category ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, target.categoryId)
                } else {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
                }
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }

    override fun addReceivedListener(listener: suspend (NotificationEnvelope) -> Unit): ListenerHandle =
        events.addReceivedListener(listener)

    override fun addResponseListener(listener: suspend (NotificationResponseEvent) -> Unit): ListenerHandle =
        events.addResponseListener(listener)

    /**
     * A remote payload arrived, as the flat data map every push transport ultimately delivers.
     *
     * Taking the map rather than a transport's own message type is what keeps this module free of
     * Firebase — see [AndroidPushTransport].
     */
    fun handleRemoteMessage(data: Map<String, String>) {
        Dispatch.Default.launch { receiveRemoteMessage(data) }
    }

    suspend fun receiveRemoteMessage(data: Map<String, String>) {
        ApprovalWakePush.fromPushData(data)?.let { wake ->
            receiveApprovalWake(wake)
            return
        }
        val envelope = NotificationEnvelope.fromDataMap(data)
        if (envelope.type == NotificationEnvelope.ClearType) {
            envelope.content.conversation?.id?.let { renderer.clearConversation(it) }
            return
        }
        if (config.autoDisplayRemoteMessages) {
            val notice = SealedNotice.fromPushData(data)
            val formatter = config.sealedPreviewBody
            val decryptedBody = if (notice != null && formatter != null) {
                kotlinx.coroutines.withTimeoutOrNull(1500) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        sealedPreviews?.open(notice, formatter)
                    }
                }
            } else null
            val request = LocalNotificationRequest(
                id = envelope.id,
                categoryId = envelope.categoryId,
                content = if (decryptedBody != null) envelope.content.copy(body = decryptedBody) else envelope.content,
                route = envelope.route,
                android = AndroidNotificationOptions(actions = categories.firstOrNull { it.id == envelope.categoryId }?.actions.orEmpty()),
            )
            scheduleLocal(request)
        }
        events.emitReceived(envelope)
        devHarness.recordReceivedFromPlatform(envelope)
    }

    private suspend fun receiveApprovalWake(wake: ApprovalWakePush) {
        val envelope = wake.toGenericEnvelope()
        if (config.autoDisplayRemoteMessages) {
            scheduleLocal(
                LocalNotificationRequest(
                    id = envelope.id,
                    categoryId = envelope.categoryId,
                    content = envelope.content,
                    route = envelope.route,
                    priority = NotificationPriority.High,
                ),
            )
        }
        events.emitReceived(envelope)
        devHarness.recordReceivedFromPlatform(envelope)
    }

    override suspend fun clearConversation(id: String) {
        renderer.clearConversation(id)
    }

    fun handleLaunchIntent(intent: Intent?): Boolean {
        if (intent == null || !intent.hasExtra(EXTRA_NOTIFICATION_ID)) return false
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return false
        val response = responseEventFromIntent(intent)
        intent.removeExtra(EXTRA_NOTIFICATION_ID)
        if (!AndroidNotificationsRuntime.firstLaunch(response)) return false
        appContext.takeDown(intent)
        val event = response.copy(
            actionId = response.actionId ?: "open",
            source = if (response.actionId == null) NotificationEventSource.Tap else NotificationEventSource.Action,
        )
        Dispatch.Default.launch {
            events.emitResponse(event)
            devHarness.recordResponseFromPlatform(event)
        }
        return true
    }

    internal suspend fun deliverScheduled(request: LocalNotificationRequest) {
        renderer.show(request)
        deliveredIds += request.id
        // Alarms are one-shot, so a repeating request has to arm its own next occurrence.
        if (request.trigger.isRepeating) {
            scheduler.rearm(request)
        } else {
            scheduledIds -= request.id
            scheduler.forget(request.id)
        }
    }

    internal suspend fun handleActionIntent(intent: Intent) {
        val event = responseEventFromIntent(intent)
        // A swipe already removed the notification, and a dismissing action just cancelled it,
        // so neither is still delivered by the time the response lands.
        if (event.dismissed || intent.dismissesNotification()) {
            deliveredIds -= event.notificationId
        }
        events.emitResponse(event)
        devHarness.recordResponseFromPlatform(event)
    }

    internal suspend fun injectRemoteEnvelope(envelope: NotificationEnvelope): NotificationDevState {
        events.emitReceived(envelope)
        devHarness.recordReceivedFromPlatform(envelope)
        scheduleLocal(
            LocalNotificationRequest(
                id = envelope.id,
                categoryId = envelope.categoryId,
                content = envelope.content,
                route = envelope.route,
            ),
        )
        return devHarness.refresh()
    }

    internal suspend fun simulateTap(envelope: NotificationEnvelope): NotificationDevState {
        val event = NotificationResponseEvent(
            notificationId = envelope.id,
            categoryId = envelope.categoryId,
            route = envelope.route,
            actionId = "open",
            source = NotificationEventSource.Tap,
        )
        events.emitResponse(event)
        devHarness.recordResponseFromPlatform(event)
        return devHarness.refresh()
    }

    private fun activeNotificationIds(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            appContext.getSystemService(NotificationManager::class.java).activeNotifications.map { it.id.toString() }
        } else {
            deliveredIds.toList()
        }
}

private fun Context.notificationDeviceId(): String? =
    Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        ?.takeIf { it.isNotBlank() }
