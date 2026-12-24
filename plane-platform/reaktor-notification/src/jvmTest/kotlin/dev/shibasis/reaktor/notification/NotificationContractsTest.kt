package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.adapters.Permission
import dev.shibasis.reaktor.core.adapters.PermissionAdapter
import dev.shibasis.reaktor.core.adapters.PermissionResult
import dev.shibasis.reaktor.core.adapters.NotificationPermissionState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class NotificationContractsTest {
    @Test
    fun immediateTriggerNeverRepeats() {
        assertFalse(NotificationTrigger.Immediate.isRepeating)
    }

    @Test
    fun timeIntervalRepeatsOnlyWithAPositiveDelay() {
        assertTrue(NotificationTrigger.TimeInterval(1.hours, repeats = true).isRepeating)
        assertFalse(NotificationTrigger.TimeInterval(1.hours, repeats = false).isRepeating)
        // A zero delay would re-fire in a tight loop, so it is refused whatever the flag says.
        assertFalse(NotificationTrigger.TimeInterval(Duration.ZERO, repeats = true).isRepeating)
    }

    @Test
    fun recurringCalendarTriggerRepeats() {
        assertTrue(NotificationTrigger.Calendar(hour = 18, minute = 30, repeats = true).isRepeating)
        assertFalse(NotificationTrigger.Calendar(hour = 18, minute = 30, repeats = false).isRepeating)
    }

    @Test
    fun calendarTriggerPinnedToADateNeverRepeats() {
        // An absolute date has exactly one valid firing time; repeating it would fire immediately.
        assertFalse(
            NotificationTrigger.Calendar(
                year = 2026,
                month = 8,
                day = 4,
                hour = 18,
                minute = 30,
                repeats = true,
            ).isRepeating,
        )
        assertFalse(NotificationTrigger.Calendar(day = 4, hour = 18, repeats = true).isRepeating)
    }

    private fun dailyGymNudge(notBeforeMillis: Long? = null) = LocalNotificationRequest(
        id = "reminder-gym",
        categoryId = "gym",
        content = NotificationContent(title = "Time to train", body = "Log your sets."),
        trigger = NotificationTrigger.Calendar(hour = 18, minute = 30, repeats = true),
        notBeforeMillis = notBeforeMillis,
    )

    @Test
    fun withoutAFloorAFiringResolvesFromNow() {
        assertEquals(1_000L, dailyGymNudge().earliestFrom(1_000L))
    }

    @Test
    fun aFutureFloorHoldsTheFiringBack() {
        // The point of the floor: today's 18:30 is skipped, tomorrow's is not.
        assertEquals(9_000L, dailyGymNudge(notBeforeMillis = 9_000L).earliestFrom(1_000L))
    }

    @Test
    fun anExpiredFloorIsInert() {
        // Self-clearing, so a request that has already been held once re-arms with no cleanup.
        assertEquals(5_000L, dailyGymNudge(notBeforeMillis = 2_000L).earliestFrom(5_000L))
    }

    @Test
    fun aFloorSurvivesSerialisation() {
        // The Android scheduler persists pending alarms to disk to survive reboots, so a floor
        // that did not round-trip would quietly come back as tonight's firing.
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val restored = json.decodeFromString<LocalNotificationRequest>(
            json.encodeToString(dailyGymNudge(notBeforeMillis = 9_000L)),
        )
        assertEquals(9_000L, restored.notBeforeMillis)
    }

    @Test
    fun aScheduledRequestIsExactUnlessItSaysOtherwise() {
        // The default decides whether every reminder in every app built on this arrives when it
        // said it would. Android's plain `set` batches to roughly an hour, so a default of
        // Approximate would make "18:30" mean "some time before 19:30" for callers who never
        // thought to ask.
        assertEquals(NotificationPrecision.Exact, dailyGymNudge().precision)
    }

    @Test
    fun precisionSurvivesSerialisation() {
        // Pending alarms are persisted and re-armed after a reboot. Precision that did not
        // round-trip would come back as the default and silently re-tighten an alarm the caller
        // had deliberately left loose.
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val loose = dailyGymNudge().copy(precision = NotificationPrecision.Approximate)
        val restored = json.decodeFromString<LocalNotificationRequest>(json.encodeToString(loose))
        assertEquals(NotificationPrecision.Approximate, restored.precision)
    }

    @Test
    fun aHeldRequestStillCountsAsRepeating() {
        // Suppressing one occurrence must not look like cancelling the recurrence.
        assertTrue(dailyGymNudge(notBeforeMillis = 9_000L).trigger.isRepeating)
    }

    @Test
    fun actionsDismissTheirNotificationUnlessTheyOptOut() {
        // Android cannot rely on auto-cancel for buttons, so the common contract has to carry the
        // intent: a plain button clears the notification, a snooze or reply can keep it.
        assertTrue(NotificationActionSpec(id = "not_today", title = "Not today").dismissesNotification)
        assertFalse(
            NotificationActionSpec(
                id = "snooze",
                title = "Snooze",
                dismissesNotification = false,
            ).dismissesNotification,
        )
    }

    @Test
    fun envelopeRoundTripsThroughProviderDataMap() {
        val envelope = NotificationEnvelope(
            id = "n-1",
            type = "chat.mention",
            categoryId = "messages",
            content = NotificationContent(
                title = "Mention",
                body = "Open notification",
                subtitle = "Chat",
            ),
            route = NotificationRoute.GraphAction("reaktor.notification.open", """{"notificationId":"c1"}"""),
            correlationId = "corr-1",
            data = mapOf("chatId" to "c1"),
        )

        val decoded = NotificationEnvelope.fromDataMap(envelope.toDataMap())

        assertEquals(envelope.id, decoded.id)
        assertEquals(envelope.type, decoded.type)
        assertEquals(envelope.categoryId, decoded.categoryId)
        assertEquals(envelope.content.title, decoded.content.title)
        assertEquals(envelope.content.body, decoded.content.body)
        assertEquals(envelope.route, decoded.route)
        assertEquals("c1", decoded.data["chatId"])
    }

    @Test
    fun dispatchPayloadBuildsEnvelopeBackedProviderData() {
        val payload = NotificationDispatchPayload(
            deliveryId = "delivery-1",
            notificationId = "notification-1",
            endpointId = "endpoint-1",
            userId = "user-1",
            platform = "android",
            provider = "fcm",
            token = "token-1",
            title = "Title",
            body = "Body",
            categoryId = "system",
            dryRun = true,
        )

        val data = payload.providerData()
        val fcmBody = payload.fcmRequestBody()
        val result = payload.dispatchResult(
            status = NotificationDeliveryStatuses.DryRunAccepted,
            dispatched = false,
            dryRun = true,
        )

        assertEquals("notification-1", data["reaktor_notification_id"])
        assertEquals("reaktor.notification.delivery", data["reaktor_notification_type"])
        assertEquals("delivery-1", data["reaktor_correlation_id"])
        assertEquals("delivery-1", data["data_delivery_id"])
        assertEquals("none", data["reaktor_route_type"])
        assertTrue(fcmBody.contains("\"token\":\"token-1\""))
        assertTrue(fcmBody.contains("\"data\""))
        assertTrue(fcmBody.contains("\"android\""))
        assertTrue(fcmBody.contains("\"priority\":\"HIGH\""))
        assertTrue(fcmBody.contains("\"channel_id\":\"system\""))
        assertFalse(fcmBody.contains("\"apns\""))
        val iosBody = payload.copy(platform = "ios").fcmRequestBody()
        assertFalse(iosBody.contains("\"android\""))
        assertTrue(iosBody.contains("\"apns\""))
        assertTrue(iosBody.contains("\"apns-priority\":\"10\""))
        assertTrue(iosBody.contains("\"thread-id\":\"system\""))
        assertEquals("delivery-1", result.deliveryId)
        assertEquals(NotificationDeliveryStatuses.DryRunAccepted, result.status)
    }

    @Test
    fun conversationRoundTripsThroughProviderDataMap() {
        val envelope = NotificationEnvelope(
            id = "n-2",
            type = "chat.message",
            categoryId = "messages",
            content = NotificationContent(
                title = "Maya",
                body = "Dinner at eight",
                imageUrl = "https://example.com/photo.jpg",
                sender = NotificationPerson("u-1", "Maya", "https://example.com/maya.jpg"),
                conversation = NotificationConversation("c-1", "Friday Table", group = true),
            ),
        )

        val decoded = NotificationEnvelope.fromDataMap(envelope.toDataMap())

        assertEquals(envelope.content.sender, decoded.content.sender)
        assertEquals(envelope.content.conversation, decoded.content.conversation)
        assertEquals(envelope.content.imageUrl, decoded.content.imageUrl)
    }

    @Test
    fun androidClientsThatDrawThemselvesGetDataOnlyPushes() {
        val message = conversationPayload("android", listOf(NotificationPresentationFeature.DataMessages.capabilityName)).fcmMessage()

        assertFalse("notification" in message)
        assertFalse("notification" in message.getValue("android").jsonObject)
        assertEquals("https://example.com/maya.jpg", message.getValue("data").jsonObject["reaktor_sender_photo"]?.jsonPrimitive?.content)
    }

    @Test
    fun olderAndroidClientsKeepTheNotificationBlock() {
        val message = conversationPayload("android", listOf(NotificationPresentationFeature.Conversation.capabilityName)).fcmMessage()

        assertTrue("notification" in message)
        assertTrue("notification" in message.getValue("android").jsonObject)
    }

    @Test
    fun iosConversationPushesWakeTheServiceExtension() {
        val apns = conversationPayload("ios", emptyList()).fcmMessage().getValue("apns").jsonObject
        val aps = apns.getValue("payload").jsonObject.getValue("aps").jsonObject

        assertEquals("1", aps["mutable-content"]?.jsonPrimitive?.content)
        assertEquals("c-1", aps["thread-id"]?.jsonPrimitive?.content)
        assertEquals("alert", apns.getValue("headers").jsonObject["apns-push-type"]?.jsonPrimitive?.content)
    }

    @Test
    fun aKnownBadgeReachesTheIconAndTheDataMap() {
        val message = conversationPayload("ios", emptyList()).copy(badge = 4).fcmMessage()
        val aps = message.getValue("apns").jsonObject.getValue("payload").jsonObject.getValue("aps").jsonObject

        assertEquals("4", aps["badge"]?.jsonPrimitive?.content)
        assertEquals("4", message.getValue("data").jsonObject["reaktor_badge"]?.jsonPrimitive?.content)
        assertFalse("badge" in conversationPayload("ios", emptyList()).fcmMessage().getValue("apns").jsonObject.getValue("payload").jsonObject.getValue("aps").jsonObject)
    }

    @Test
    fun aClearMessageKeepsItsTypeAndConversation() {
        val payload = conversationPayload("android", listOf(NotificationPresentationFeature.DataMessages.capabilityName)).copy(type = NotificationEnvelope.ClearType)
        val envelope = NotificationEnvelope.fromDataMap(payload.providerData())

        assertEquals(NotificationEnvelope.ClearType, envelope.type)
        assertEquals("c-1", envelope.content.conversation?.id)
        assertFalse("notification" in payload.fcmMessage())
    }

    @Test
    fun sealedNoticesAreBoundedAndOnlyReachCapableEndpoints() {
        val notice = sealedNotice()
        val encoded = assertNotNull(notice.encode())
        val oversized = oversizedNotice(notice, encoded)
        val key = "data_${SealedNotice.DataKey}"
        val capable = sealedPayload("android", encoded)
        val feature = NotificationPresentationFeature.SealedNotices
        assertEquals("presentation:SealedNotices", feature.capabilityName)
        assertEquals(notice, SealedNotice.decode(encoded))
        assertNull(notice.copy(ciphertext = "x".repeat(2500)).encode())
        assertNull(notice.copy(senderUserId = "").encode())
        assertEquals(encoded, capable.providerData()[key])
        assertFalse(key in capable.copy(capabilities = emptyList()).providerData())
        assertFalse(key in capable.copy(capabilities = listOf(feature.name)).providerData())
        for (invalid in listOf("{", encoded.replace("device-1", ""), oversized)) {
            val data = capable.copy(data = mapOf(SealedNotice.DataKey to invalid)).providerData()
            assertFalse(key in data)
            assertEquals("New message", data["reaktor_body"])
        }
    }

    @Test
    fun androidReadsFlatFcmDataAndKeepsGenericBodyForInvalidNotices() {
        val notice = sealedNotice()
        val encoded = assertNotNull(notice.encode())
        val message = sealedPayload("android", encoded).fcmMessage()
        val data = message.getValue("data").jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertFalse("notification" in message)
        assertEquals(notice, SealedNotice.fromPushData(data))
        assertEquals(notice, SealedNotice.fromPushData(mapOf(SealedNotice.DataKey to encoded)))
        for (invalid in listOf("{", oversizedNotice(notice, encoded))) {
            val rejected = data + ("data_${SealedNotice.DataKey}" to invalid)
            assertNull(SealedNotice.fromPushData(rejected + (SealedNotice.DataKey to encoded)))
            assertEquals("New message", NotificationEnvelope.fromDataMap(rejected).content.body)
        }
    }

    @Test
    fun iosServiceExtensionReadsFlatUserInfoAndKeepsGenericAlertForInvalidNotices() {
        val notice = sealedNotice()
        val encoded = assertNotNull(notice.encode())
        val message = sealedPayload("ios", encoded).fcmMessage()
        val apns = message.getValue("apns").jsonObject.getValue("payload").jsonObject.getValue("aps").jsonObject
        val userInfo = mutableMapOf<Any?, Any?>("aps" to apns)
        message.getValue("data").jsonObject.forEach { (key, value) -> userInfo[key] = value.jsonPrimitive.content }
        assertEquals("1", apns.getValue("mutable-content").jsonPrimitive.content)
        assertEquals(notice, SealedNotice.fromPushData(userInfo))
        val key = "data_${SealedNotice.DataKey}"
        for (invalid in listOf("{", oversizedNotice(notice, encoded), 42)) {
            assertNull(SealedNotice.fromPushData(userInfo + (key to invalid)))
        }
        assertNull(SealedNotice.fromPushData(userInfo - key))
        assertEquals("New message", apns.getValue("alert").jsonObject.getValue("body").jsonPrimitive.content)
        assertEquals("New message", message.getValue("notification").jsonObject.getValue("body").jsonPrimitive.content)
    }

    @Test
    fun iosSealedPushesWithoutSenderWakeTheServiceExtension() {
        val notice = sealedNotice()
        val message = sealedPayload("ios", assertNotNull(notice.encode())).copy(sender = null).fcmMessage()
        val data = message.getValue("data").jsonObject.mapValues { it.value.jsonPrimitive.content }
        val aps = message.getValue("apns").jsonObject.getValue("payload").jsonObject.getValue("aps").jsonObject

        assertEquals(notice, SealedNotice.fromPushData(data))
        assertEquals(JsonPrimitive(1), aps["mutable-content"])
    }

    @Test
    fun anOversizedProviderPayloadKeepsTheGenericNotification() {
        val notice = sealedNotice().copy(ciphertext = "x".repeat(1800))
        val payload = sealedPayload("ios", assertNotNull(notice.encode())).let {
            it.copy(data = it.data + ("padding" to "z".repeat(1600)))
        }
        val key = "data_${SealedNotice.DataKey}"
        assertTrue(key in payload.providerData())
        val encoded = payload.fcmRequestBody()
        val message = Json.parseToJsonElement(encoded).jsonObject.getValue("message").jsonObject
        val data = message.getValue("data").jsonObject
        val apns = message.getValue("apns").jsonObject.getValue("payload").jsonObject.getValue("aps").jsonObject
        assertFalse(key in data)
        assertEquals("New message", data["reaktor_body"]?.jsonPrimitive?.content)
        assertEquals("1", apns.getValue("mutable-content").jsonPrimitive.content)
        assertEquals("New message", apns.getValue("alert").jsonObject.getValue("body").jsonPrimitive.content)
        assertTrue(encoded.encodeToByteArray().size <= 4096)
    }

    private fun sealedNotice() =
        SealedNotice("c-1", "m-1", 2, "u-1", "device-1", "ZW52ZWxvcGU=", "aGVhZGVy", "Y29tbWl0bWVudA==", "Y2lwaGVydGV4dA==")

    private fun oversizedNotice(notice: SealedNotice, encoded: String): String =
        encoded.replace(notice.ciphertext, "é".repeat(1300))

    private fun sealedPayload(platform: String, encoded: String) = conversationPayload(
        platform,
        listOf(NotificationPresentationFeature.DataMessages.capabilityName, NotificationPresentationFeature.SealedNotices.capabilityName),
    ).copy(body = "New message", data = mapOf(SealedNotice.DataKey to encoded))

    private fun conversationPayload(platform: String, capabilities: List<String>) = NotificationDispatchPayload(
        deliveryId = "delivery-2",
        notificationId = "notification-2",
        endpointId = "endpoint-2",
        userId = "user-2",
        platform = platform,
        provider = "fcm",
        token = "token-2",
        title = "Maya",
        body = "Dinner at eight",
        categoryId = "messages",
        dryRun = false,
        sender = NotificationPerson("u-1", "Maya", "https://example.com/maya.jpg"),
        conversation = NotificationConversation("c-1"),
        capabilities = capabilities,
    )

    private fun NotificationDispatchPayload.fcmMessage(): JsonObject =
        Json.parseToJsonElement(fcmRequestBody()).jsonObject.getValue("message").jsonObject

    @Test
    fun inMemoryClientSupportsFirstSliceOperations() {
        runBlocking {
            val client = InMemoryNotificationsClient(NotificationPlatform.Android)
            client.registerCategories(DefaultNotificationCategories)

            val permission = client.requestPermissions()
            val token = client.getDeviceToken()
            val endpoint = client.registerRemoteEndpoint("user-1")
            val localId = client.scheduleLocal(
                LocalNotificationRequest(
                    id = "local-1",
                    categoryId = "messages",
                    content = NotificationContent("Title", "Body"),
                    route = NotificationRoute.OpenPath("/chats/dev"),
                ),
            )

            assertEquals(NotificationPermissionState.Granted, permission.state)
            assertNotNull(token)
            assertTrue(endpoint.registered)
            assertEquals("local-1", localId.value)
            assertEquals("local-1", client.lastLocal?.id)
        }
    }

    @Test
    fun notificationAdapterUsesCorePermissionAdapter() {
        runBlocking {
            val client = InMemoryNotificationsClient(NotificationPlatform.Android)
            val permissionAdapter = client.permissionAdapter

            assertFalse((client as Any) is PermissionAdapter<*>)
            assertTrue(permissionAdapter.request(Permission.NOTIFICATIONS))
            assertEquals(
                PermissionResult.Granted,
                permissionAdapter.requestOptional(Permission.NOTIFICATIONS)[Permission.NOTIFICATIONS],
            )
        }
    }

    @Test
    fun devHarnessTracksNotificationFlow() {
        runBlocking {
            val client = InMemoryNotificationsClient(NotificationPlatform.Ios)
            val harness = BaseNotificationDevHarness(client, NotificationPlatform.Ios)

            harness.registerDefaultCategories()
            harness.requestPermission()
            harness.refreshToken()
            harness.sendLocal()
            harness.injectRemoteEnvelope()
            val finalState = harness.simulateTap()

            assertEquals(NotificationPermissionState.Granted, finalState.permission.state)
            assertEquals(5, finalState.categories.size)
            assertNotNull(finalState.token)
            assertNotNull(finalState.lastLocalNotificationId)
            assertNotNull(finalState.lastReceived)
            assertNotNull(finalState.lastResponse)
        }
    }
}
