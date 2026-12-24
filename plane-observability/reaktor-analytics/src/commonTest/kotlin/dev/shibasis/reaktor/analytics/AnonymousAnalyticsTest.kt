package dev.shibasis.reaktor.analytics

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class AnonymousAnalyticsTest {
    private val app = AnalyticsApp(name = "example", contracts = emptySet(), properties = emptySet(),
        preAuthEvents = setOf(AnalyticsEvents.FIRST_OPEN), anonymousProperties = emptySet())
    private val now = 1_800_000_000_000L
    private fun batch() = AnonymousAnalyticsBatch(Uuid.random().toString(), now - 1000,
        listOf(AnonymousAnalyticsEvent(Uuid.random().toString(), AnalyticsEvents.FIRST_OPEN, now - 1000, "session")))

    @Test fun onlyRandomInstallIdsAndNamedBoundedProductEventsReachCanonicalRows() {
        val input = batch()
        val row = app.validatedAnonymousEvents(input, "dev", now).single()
        assertNull(row.userId)
        assertNull(row.span)
        assertEquals("dev", row.environment)
        assertEquals(input.anonymousId, (row.props[AnonymousIdProperty] as JsonPrimitive).content)
        assertEquals(now.toString(), row.props[ReceivedAtProperty].toString())
        for (id in listOf("device-id", Uuid.random().toString().replaceRange(14, 15, "1"), "")) {
            assertFailsWith<IllegalArgumentException> { app.validatedAnonymousEvents(input.copy(anonymousId = id), "dev", now) }
        }
    }

    @Test fun strictPublicShapeRejectsAuthorityFieldsAndUnknownDefinitions() {
        val input = batch()
        val encoded = Json.encodeToString(AnonymousAnalyticsBatch.serializer(), input)
        val value = Json.parseToJsonElement(encoded).jsonObject
        for (field in listOf("userId", "personId", "span", "graphDefinition", "environment", "unknown")) {
            val invalid = JsonObject(value + (field to JsonPrimitive("forged"))).toString()
            assertTrue(runCatching { app.decodeAnonymousBatch(invalid, "dev", now) }.isFailure)
        }
        val event = input.events.single()
        val eventJson = Json.encodeToString(AnonymousAnalyticsEvent.serializer(), event).dropLast(1) + ",\"userId\":\"forged\"}"
        val invalid = encoded.replace(Json.encodeToString(AnonymousAnalyticsEvent.serializer(), event), eventJson)
        assertTrue(runCatching { app.decodeAnonymousBatch(invalid, "dev", now) }.isFailure)
    }

    @Test fun unknownNamesUnsafePropertiesOversizeAndTimeBoundsAreRejectedAsABatch() {
        val input = batch()
        val event = input.events.single()
        val invalid = listOf(
            input.copy(events = List(51) { event.copy(id = Uuid.random().toString()) }),
            input.copy(events = listOf(event, event)),
            input.copy(firstOpenMillis = now + 1),
            input.copy(events = listOf(event.copy(ts = input.firstOpenMillis - 1))),
            input.copy(events = listOf(event.copy(ts = now + 1))),
            input.copy(events = listOf(event.copy(name = AnalyticsEvents.CLIENT_SERVICE_SPAN))),
            input.copy(events = listOf(event.copy(name = "message_sent"))),
            input.copy(events = listOf(event.copy(props = mapOf("person_id" to JsonPrimitive("forged"))))),
            input.copy(events = listOf(event.copy(screen = "x".repeat(2049)))),
        )
        invalid.forEach { value -> assertFailsWith<IllegalArgumentException> { app.validatedAnonymousEvents(value, "dev", now) } }
        assertFailsWith<IllegalArgumentException> { app.decodeAnonymousBatch(" ".repeat(AnonymousBodyLimit + 1), "dev", now) }
    }

    @Test fun linkAuthorityComesOnlyFromAnAuthenticatedRequestAndIsNeverAmbiguous() {
        val input = AnonymousAnalyticsLink(Uuid.random().toString(), Uuid.random().toString())
        assertFailsWith<IllegalArgumentException> { anonymousIdentityLinkEvent(input, null, "person", "dev", now, emptySet()) }
        assertFailsWith<IllegalArgumentException> { anonymousIdentityLinkEvent(input, "principal", null, "dev", now, emptySet()) }
        assertFailsWith<IllegalArgumentException> { anonymousIdentityLinkEvent(input, "principal", "person", "dev", now, setOf("other")) }
        assertFailsWith<IllegalArgumentException> { anonymousIdentityLinkEvent(input, "principal", "person", "dev", now, setOf("person", "other")) }
        val first = anonymousIdentityLinkEvent(input, "principal", "person", "dev", now, emptySet())
        val retry = anonymousIdentityLinkEvent(input, "principal", "person", "dev", now, setOf("person"))
        assertEquals(first, retry)
        assertEquals(input.id, first.id)
    }

    @Test
    fun authenticatedProductBatchesCannotForgeAnonymousAssociations() {
        val person = kotlin.uuid.Uuid.random().toString()
        val event = app.validatedAnonymousEvents(batch(), "dev", now).first().copy(userId = person)
        kotlin.test.assertFailsWith<IllegalArgumentException> { app.validatedEvents(listOf(event), "dev", person, now) }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            app.validatedEvents(listOf(event.copy(name = AnalyticsEvents.IDENTITY_LINK, props = emptyMap())), "dev", person, now)
        }
        kotlin.test.assertEquals(1, app.validatedEvents(listOf(event.copy(props = emptyMap())), "dev", person, now).size)
    }
}
