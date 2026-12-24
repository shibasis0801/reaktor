package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.adapters.PermissionAdapter
import dev.shibasis.reaktor.core.adapters.WebPermissionAdapter
import dev.shibasis.reaktor.core.adapters.canDeliverNotifications
import dev.shibasis.reaktor.core.web.TapSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlin.js.Date
import kotlin.js.Promise

class WebNotificationsClient internal constructor(
    private val scope: dynamic,
    permissionAdapter: PermissionAdapter<*>,
    private val defaultIcon: String? = null,
) : NotificationAdapter<Unit>(Unit, permissionAdapter) {
    constructor(
        permissionAdapter: PermissionAdapter<*> = WebPermissionAdapter(),
        defaultIcon: String? = null,
    ) : this(js("globalThis"), permissionAdapter, defaultIcon)

    private val events = NotificationEventHub()
    private val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var categories: List<NotificationCategorySpec> = emptyList()
    private var foregroundPresentation = ForegroundPresentationPolicy()
    private var badgeCount: Int? = null
    private val preferences = mutableMapOf<String, Boolean>()
    private val scheduledTimers = mutableMapOf<String, dynamic>()
    private val delivered = mutableMapOf<String, DeliveredEntry>()

    override suspend fun getPlatformCapabilities(): NotificationPlatformCapabilities {
        val presentation = buildSet {
            add(NotificationPresentationFeature.Alert)
            add(NotificationPresentationFeature.Grouping)
            add(NotificationPresentationFeature.RichMedia)
            if (supportsBadging()) add(NotificationPresentationFeature.Badge)
        }
        return NotificationPlatformCapabilities(
            platform = NotificationPlatform.Js,
            authorizationModes = setOf(NotificationAuthorizationMode.RuntimePermission),
            presentationFeatures = presentation,
            actionFeatures = setOf(
                NotificationActionFeature.Tap,
                NotificationActionFeature.Dismiss,
            ),
            schedulingFeatures = setOf(
                NotificationSchedulingFeature.LocalImmediate,
                NotificationSchedulingFeature.LocalDelayed,
                NotificationSchedulingFeature.CancelScheduled,
                NotificationSchedulingFeature.DeliveredInbox,
            ),
        )
    }

    override suspend fun registerCategories(categories: List<NotificationCategorySpec>) {
        this.categories = categories
    }

    override suspend fun getDeviceToken(): DevicePushToken? = null

    override suspend fun registerRemoteEndpoint(userId: String?): RegisterEndpointResult =
        RegisterEndpointResult(
            endpointId = "",
            registered = false,
            detail = "Web push transport is not configured",
        )

    override suspend fun unregisterRemoteEndpoint() = Unit

    override suspend fun updatePreferences(command: UpdateNotificationPreferences) {
        preferences[command.categoryId] = command.enabled
    }

    override suspend fun scheduleLocal(request: LocalNotificationRequest): LocalNotificationId {
        if (!getPermissions().canDeliverNotifications()) return LocalNotificationId(request.id)
        if (preferences[request.categoryId] == false) return LocalNotificationId(request.id)
        cancelScheduled(listOf(request.id))
        val delayMillis = computeDelayMillis(request)
        if (delayMillis <= 0L) {
            deliver(request)
        } else {
            val setTimeoutFn = scope.setTimeout
            if (jsTypeOf(setTimeoutFn) == "function") {
                val handle = setTimeoutFn({
                    scheduledTimers.remove(request.id)
                    coroutines.launch { deliver(request) }
                }, delayMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                scheduledTimers[request.id] = handle
            } else {
                deliver(request)
            }
        }
        return LocalNotificationId(request.id)
    }

    override suspend fun clearConversation(id: String) {
        val matching = delivered.entries.filter { it.value.conversationId == id || it.value.tag == id }.map { it.key }
        matching.forEach { key ->
            delivered.remove(key)?.let { entry -> runCatching { entry.notification?.close?.call(entry.notification) } }
        }
        closeServiceWorkerNotifications { notification ->
            (notification?.tag as? String) == id
        }
    }

    override suspend fun getState(): NotificationRuntimeState = NotificationRuntimeState(
        platform = NotificationPlatform.Js,
        permission = getPermissions(),
        capabilities = getPlatformCapabilities(),
        categories = categories,
        pendingLocalIds = scheduledTimers.keys.toList(),
        deliveredIds = delivered.keys.toList(),
        badge = badgeCount,
        foregroundPresentation = foregroundPresentation,
        preferences = preferences.toMap(),
    )

    override suspend fun setForegroundPresentation(policy: ForegroundPresentationPolicy) {
        foregroundPresentation = policy
    }

    override suspend fun setBadge(count: Int?) {
        val normalized = count?.coerceAtLeast(0)
        badgeCount = normalized
        val nav = scope.navigator ?: return
        runCatching {
            if (normalized != null && normalized > 0 && jsTypeOf(nav.setAppBadge) == "function") {
                nav.setAppBadge(normalized).unsafeCast<Promise<Any?>>().await()
            } else if ((normalized == null || normalized == 0) && jsTypeOf(nav.clearAppBadge) == "function") {
                nav.clearAppBadge().unsafeCast<Promise<Any?>>().await()
            }
        }
    }

    override suspend fun clearDelivered(ids: List<String>) {
        val targetIds = if (ids.isEmpty()) delivered.keys.toList() else ids
        val targetSet = targetIds.toSet()
        targetIds.forEach { key ->
            delivered.remove(key)?.let { entry -> runCatching { entry.notification?.close?.call(entry.notification) } }
        }
        closeServiceWorkerNotifications { notification ->
            ids.isEmpty() || (notification?.tag as? String) in targetSet
        }
    }

    override suspend fun cancelScheduled(ids: List<String>) {
        val targetIds = if (ids.isEmpty()) scheduledTimers.keys.toList() else ids
        val clearTimeoutFn = scope.clearTimeout
        targetIds.forEach { key ->
            val handle = scheduledTimers.remove(key)
            if (handle != null && jsTypeOf(clearTimeoutFn) == "function") {
                runCatching { clearTimeoutFn(handle) }
            }
        }
    }

    override suspend fun openSettings(target: NotificationSettingsTarget) {
        val doc = scope.document
        if (doc == null || doc == undefined) return
        if (doc.body == null && doc.documentElement == null) return
        val sheet = TapSheet.open(
            title = "Browser notifications",
            message = "Allow notifications for this site in your browser's address bar or site settings, then reload.",
            onDismiss = {},
        )
        sheet.button("Got it") { sheet.close() }
    }

    override fun addReceivedListener(listener: suspend (NotificationEnvelope) -> Unit): ListenerHandle =
        events.addReceivedListener(listener)

    override fun addResponseListener(listener: suspend (NotificationResponseEvent) -> Unit): ListenerHandle =
        events.addResponseListener(listener)

    private suspend fun deliver(request: LocalNotificationRequest) {
        if (!getPermissions().canDeliverNotifications()) return
        if (preferences[request.categoryId] == false) return
        val ctor = scope.Notification ?: return
        val tag = request.content.conversation?.id ?: request.content.threadId ?: request.id
        val options: dynamic = js("({})")
        options.body = request.content.body
        options.tag = tag
        (request.content.imageUrl ?: defaultIcon)?.let { options.icon = it }
        options.silent = request.content.sound is NotificationSound.Silent
        val dataObj: dynamic = js("({})")
        request.content.data.forEach { (k, v) -> dataObj[k] = v }
        dataObj["id"] = request.id
        dataObj["categoryId"] = request.categoryId
        options.data = dataObj

        val created = runCatching {
            js("(function (Ctor, t, o) { return new Ctor(t, o); })")(ctor, request.content.title, options)
        }.getOrNull()

        var showed = false
        if (created != null) {
            showed = true
            val entry = DeliveredEntry(
                notification = created,
                tag = tag,
                conversationId = request.content.conversation?.id,
            )
            delivered[request.id] = entry
            created.onclick = { _: dynamic ->
                runCatching { scope.focus?.call(scope) }
                delivered.remove(request.id)
                runCatching { created.close?.call(created) }
                coroutines.launch {
                    events.emitResponse(
                        NotificationResponseEvent(
                            notificationId = request.id,
                            categoryId = request.categoryId,
                            route = request.route,
                            dismissed = false,
                            data = request.content.data,
                            source = NotificationEventSource.Tap,
                        ),
                    )
                }
            }
            created.onclose = { _: dynamic ->
                if (delivered.remove(request.id) != null) {
                    coroutines.launch {
                        events.emitResponse(
                            NotificationResponseEvent(
                                notificationId = request.id,
                                categoryId = request.categoryId,
                                route = request.route,
                                dismissed = true,
                                data = request.content.data,
                                source = NotificationEventSource.Dismiss,
                            ),
                        )
                    }
                }
            }
        } else {
            showed = showViaServiceWorker(request.content.title, options)
            if (showed) {
                delivered[request.id] = DeliveredEntry(
                    notification = null,
                    tag = tag,
                    conversationId = request.content.conversation?.id,
                )
            }
        }
        if (!showed) return
        request.content.badge?.let { setBadge(it) }
        events.emitReceived(
            NotificationEnvelope(
                id = request.id,
                type = "local",
                categoryId = request.categoryId,
                content = request.content,
                route = request.route,
                data = request.content.data,
            ),
        )
    }

    private suspend fun showViaServiceWorker(title: String, options: dynamic): Boolean = runCatching {
        val sw = scope.navigator?.serviceWorker ?: return false
        val ready = sw.ready ?: return false
        val registration = ready.unsafeCast<Promise<dynamic>>().await()
        if (jsTypeOf(registration?.showNotification) != "function") return false
        registration.showNotification(title, options).unsafeCast<Promise<Any?>>().await()
        true
    }.getOrDefault(false)

    private suspend fun closeServiceWorkerNotifications(matches: (dynamic) -> Boolean) {
        runCatching {
            val sw = scope.navigator?.serviceWorker ?: return
            val ready = sw.ready ?: return
            val registration = ready.unsafeCast<Promise<dynamic>>().await()
            if (jsTypeOf(registration?.getNotifications) != "function") return
            val active = registration.getNotifications().unsafeCast<Promise<dynamic>>().await()
            val length = (active?.length as? Int) ?: 0
            for (index in 0 until length) {
                val item = active[index]
                if (matches(item)) runCatching { item.close?.call(item) }
            }
        }
    }

    private fun computeDelayMillis(request: LocalNotificationRequest): Long {
        val now = Date.now().toLong()
        val floorDelay = (request.earliestFrom(now) - now).coerceAtLeast(0L)
        val triggerDelay = when (val trigger = request.trigger) {
            NotificationTrigger.Immediate -> request.delay.inWholeMilliseconds.coerceAtLeast(0L)
            is NotificationTrigger.TimeInterval -> trigger.delay.inWholeMilliseconds.coerceAtLeast(0L)
            is NotificationTrigger.Calendar -> calendarDelayMillis(trigger, now)
        }
        return maxOf(floorDelay, triggerDelay)
    }

    private fun calendarDelayMillis(trigger: NotificationTrigger.Calendar, nowMillis: Long): Long {
        val now = Date(nowMillis.toDouble())
        val target = Date(
            year = trigger.year ?: now.getFullYear(),
            month = (trigger.month ?: (now.getMonth() + 1)) - 1,
            day = trigger.day ?: now.getDate(),
            hour = trigger.hour ?: now.getHours(),
            minute = trigger.minute ?: now.getMinutes(),
            second = trigger.second ?: 0,
        )
        return (target.getTime().toLong() - nowMillis).coerceAtLeast(0L)
    }

    private fun supportsBadging(): Boolean =
        jsTypeOf(scope.navigator?.setAppBadge) == "function" ||
            jsTypeOf(scope.navigator?.clearAppBadge) == "function"

    private class DeliveredEntry(
        val notification: dynamic,
        val tag: String,
        val conversationId: String?,
    )

    companion object {
        fun isSupported(scope: dynamic = js("globalThis")): Boolean = runCatching {
            scope.isSecureContext != false &&
                scope.Notification != null &&
                scope.Notification != undefined
        }.getOrDefault(false)
    }
}
