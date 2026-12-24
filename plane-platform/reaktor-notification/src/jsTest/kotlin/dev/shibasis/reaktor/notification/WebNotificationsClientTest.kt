package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.adapters.NotificationPermissionState
import dev.shibasis.reaktor.core.adapters.WebPermissionAdapter
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WebNotificationsClientTest {
    @Test
    fun capabilitiesPermissionsLocalSchedulingConversationClearAndBadgeWorkInBrowser() = runTest {
        assertFalse(WebNotificationsClient.isSupported(js("({ isSecureContext: false })")))

        val state = js(
            """
            (function () {
                var s = { created: [], closed: [], badges: [], clearedBadge: 0, focused: 0, timers: {}, nextTimer: 1, clearedTimers: [] };
                function FakeNotification(title, options) {
                    this.title = title;
                    this.options = options;
                    this.onclick = null;
                    this.onclose = null;
                    this.close = function () {
                        s.closed.push(title);
                        if (this.onclose) this.onclose();
                    };
                    s.created.push(this);
                }
                FakeNotification.permission = 'default';
                FakeNotification.requestPermission = function () {
                    FakeNotification.permission = 'granted';
                    return Promise.resolve('granted');
                };
                s.scope = {
                    isSecureContext: true,
                    Notification: FakeNotification,
                    focus: function () { s.focused++; },
                    setTimeout: function (fn) {
                        var id = s.nextTimer++;
                        s.timers[id] = fn;
                        return id;
                    },
                    clearTimeout: function (id) {
                        s.clearedTimers.push(id);
                        delete s.timers[id];
                    },
                    navigator: {
                        setAppBadge: function (n) { s.badges.push(n); return Promise.resolve(); },
                        clearAppBadge: function () { s.clearedBadge++; return Promise.resolve(); }
                    }
                };
                return s;
            })()
            """,
        )

        assertTrue(WebNotificationsClient.isSupported(state.scope))
        val permissions = WebPermissionAdapter(state.scope)
        val client = WebNotificationsClient(state.scope, permissions, defaultIcon = "/icon.png")

        val caps = client.getPlatformCapabilities()
        assertEquals(NotificationPlatform.Js, caps.platform)
        assertTrue(NotificationPresentationFeature.Badge in caps.presentationFeatures)
        assertFalse(NotificationSchedulingFeature.RemotePush in caps.schedulingFeatures)
        assertNull(client.getDeviceToken())

        assertEquals(NotificationPermissionState.NotDetermined, client.getPermissions().state)
        assertEquals(NotificationPermissionState.Granted, client.requestPermissions().state)

        val responses = mutableListOf<NotificationResponseEvent>()
        val handle = client.addResponseListener { responses += it }

        client.scheduleLocal(
            LocalNotificationRequest(
                id = "msg-1",
                categoryId = "chat",
                content = NotificationContent(
                    title = "Maya",
                    body = "See you at 7",
                    conversation = NotificationConversation(id = "room-42"),
                    badge = 3,
                    data = mapOf("chatId" to "room-42"),
                ),
                route = NotificationRoute.OpenPath("/chats/room-42"),
            ),
        )
        assertEquals(1, state.created.length)
        assertEquals("/icon.png", state.created[0].options.icon)
        assertEquals("room-42", state.created[0].options.tag)
        assertEquals(1, state.badges.length)
        assertEquals(3, state.badges[0])

        client.scheduleLocal(
            LocalNotificationRequest(
                id = "delayed-1",
                categoryId = "chat",
                content = NotificationContent(title = "Reminder", body = "Later"),
                trigger = NotificationTrigger.TimeInterval(30.seconds),
            ),
        )
        assertTrue("delayed-1" in client.getState().pendingLocalIds)
        client.cancelScheduled(listOf("delayed-1"))
        assertFalse("delayed-1" in client.getState().pendingLocalIds)
        assertEquals(1, state.clearedTimers.length)

        client.clearConversation("room-42")
        assertEquals(1, state.closed.length)
        assertTrue(client.getState().deliveredIds.isEmpty())

        client.setBadge(0)
        assertEquals(1, state.clearedBadge)
        handle.remove()
    }

    @Test
    fun deniedOrMissingBrowserNotificationApiDegradesWithoutThrowing() = runTest {
        val unavailableScope = js("({ isSecureContext: true })")
        val unavailableClient = WebNotificationsClient(unavailableScope, WebPermissionAdapter(unavailableScope))
        assertEquals(NotificationPermissionState.Unavailable, unavailableClient.getPermissions().state)
        assertEquals("n-1", unavailableClient.scheduleLocal(
            LocalNotificationRequest("n-1", "system", NotificationContent("Hi", "Body")),
        ).value)
        assertTrue(unavailableClient.getState().deliveredIds.isEmpty())
    }

    @Test
    fun delayedNotificationRechecksPermissionAndPrefAndSkipsBadgeOrReceivedWhenDeliveryFails() = runTest {
        val state = js(
            """
            (function () {
                var s = { created: 0, badges: 0, timers: [], shouldThrow: false };
                function FakeNotification(title, options) {
                    if (s.shouldThrow) throw new TypeError('Illegal constructor');
                    s.created++;
                    this.title = title;
                    this.options = options;
                    this.close = function () {};
                }
                FakeNotification.permission = 'granted';
                s.Notification = FakeNotification;
                s.scope = {
                    isSecureContext: true,
                    Notification: FakeNotification,
                    setTimeout: function (fn) {
                        s.timers.push(fn);
                        return s.timers.length;
                    },
                    clearTimeout: function () {},
                    navigator: {
                        setAppBadge: function () { s.badges++; return Promise.resolve(); }
                    }
                };
                return s;
            })()
            """,
        )
        val client = WebNotificationsClient(state.scope, WebPermissionAdapter(state.scope))
        val received = mutableListOf<NotificationEnvelope>()
        val handle = client.addReceivedListener { received += it }

        client.scheduleLocal(
            LocalNotificationRequest(
                id = "delayed-revoked",
                categoryId = "chat",
                content = NotificationContent("Maya", "Ping", badge = 1),
                trigger = NotificationTrigger.TimeInterval(10.seconds),
            ),
        )
        state.Notification.permission = "denied"
        state.timers[0]()
        js("Promise.resolve()").unsafeCast<Promise<Any?>>().await()
        assertEquals(0, state.created)
        assertEquals(0, state.badges)
        assertTrue(received.isEmpty())

        state.Notification.permission = "granted"
        client.scheduleLocal(
            LocalNotificationRequest(
                id = "delayed-muted",
                categoryId = "chat",
                content = NotificationContent("Maya", "Muted", badge = 2),
                trigger = NotificationTrigger.TimeInterval(10.seconds),
            ),
        )
        client.updatePreferences(UpdateNotificationPreferences("chat", enabled = false))
        state.timers[1]()
        js("Promise.resolve()").unsafeCast<Promise<Any?>>().await()
        assertEquals(0, state.created)
        assertEquals(0, state.badges)
        assertTrue(received.isEmpty())

        client.updatePreferences(UpdateNotificationPreferences("chat", enabled = true))
        state.shouldThrow = true
        client.scheduleLocal(
            LocalNotificationRequest(
                id = "failed-delivery",
                categoryId = "chat",
                content = NotificationContent("Maya", "No SW", badge = 4),
            ),
        )
        assertEquals(0, state.created)
        assertEquals(0, state.badges)
        assertTrue(received.isEmpty())
        handle.remove()
    }
}
