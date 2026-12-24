package dev.shibasis.reaktor.google.connect

import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectGeneralizedBrokerTest {
    private val google = FakeGoogle()
    private val store = MemoryGrantStore()
    private val clock = TestClock(Instant.ofEpochMilli(100_000L))
    private val sealer = GrantSealer(GoogleConnectorTest.SECRET)
    private val vault = SealedCapabilityVault(sealer)
    private val connector = GoogleConnector(google.client(), store, sealer, google.endpoints(), clock)
    private val provider = ConnectGoogleProvider(connector, clock)
    private val broker = ConnectToolBroker(provider, vault)
    private val aliceKey = GrantKey("tenant-alpha", "user:alice")

    @AfterTest
    fun stop() {
        google.server.shutdown()
    }

    private suspend fun connectAlice(scopes: List<String>) {
        val url = provider.authorize(aliceKey, scopes, GoogleConnectorTest.RETURN)
        val (state, code) = google.consent(url)
        val completion = connector.complete(state, code, null)
        assertEquals(GoogleOutcome.Connected, connector.settle(aliceKey, assertNotNull(completion.handle)))
    }

    private fun alicePrincipal(
        classifications: Set<DataClassification> = setOf(DataClassification.Personal, DataClassification.Internal),
    ): McpPrincipal = McpPrincipal(
        kind = PrincipalKind.Agent,
        tenantId = aliceKey.service,
        classifications = classifications,
        subject = aliceKey.subject,
    )

    private fun jsonObj(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun capabilityIssuanceIntersectsOAuthScopesAndAllowListAndListsForPrincipal() = runBlocking {
        connectAlice(listOf(CALENDAR_FULL))
        val requested = setOf(
            "calendar/events.list",
            "calendar/events.delete",
            "drive/files.list",
            "drive/permissions.create",
        )
        val grant = assertNotNull(provider.issueCapabilityGrant(aliceKey, requested, ttlMillis = 60_000L))
        assertEquals(setOf("calendar/events.list", "calendar/events.delete"), grant.grantedOperations)
        assertEquals(setOf(CALENDAR_FULL), grant.grantedScopes)

        val sealed = assertNotNull(broker.issueSealedGrant(aliceKey, grant.grantedOperations, ttlMillis = 60_000L))
        val visible = broker.listTools(alicePrincipal(), sealed, nowMillis = 110_000L, maxExposure = McpExposure.Read)
        assertEquals(listOf("google.calendar.events.list"), visible.map { it.toolName })

        val lowClearance = alicePrincipal(classifications = setOf(DataClassification.Public))
        assertTrue(broker.listTools(lowClearance, sealed, nowMillis = 110_000L).isEmpty())
        assertTrue(broker.listTools(McpPrincipal(), sealed, nowMillis = 110_000L).isEmpty())
        assertNull(provider.issueCapabilityGrant(aliceKey, setOf("drive/permissions.create"), ttlMillis = 60_000L))
    }

    @Test
    fun brokerExecutesAllowedReadsAndRejectsTenantSpoofAndCrossSubjectTokens() = runBlocking {
        connectAlice(listOf(CALENDAR_FULL))
        google.api = { FakeGoogle.json(200, """{"items":[{"id":"evt-1"}]}""") }
        val sealed = assertNotNull(
            broker.issueSealedGrant(aliceKey, setOf("calendar/events.list"), ttlMillis = 60_000L),
        )
        val readOk = broker.execute(
            ConnectBrokerRequest(
                toolName = "google.calendar.events.list",
                principal = alicePrincipal(),
                sealedToken = sealed,
                arguments = jsonObj("""{"calendarId":"primary"}"""),
                nowMillis = 110_000L,
                maxExposure = McpExposure.Read,
            ),
        )
        assertIs<ConnectCallResult.Done>(readOk)

        val spoofed = broker.execute(
            ConnectBrokerRequest(
                toolName = "google.calendar.events.list",
                principal = alicePrincipal(),
                sealedToken = sealed,
                arguments = jsonObj("""{"calendarId":"primary","tenantId":"tenant-evil"}"""),
                nowMillis = 110_000L,
                maxExposure = McpExposure.Read,
            ),
        )
        assertEquals("tenant_argument_mismatch", assertIs<ConnectCallResult.Denied>(spoofed).code)

        val bob = McpPrincipal(
            kind = PrincipalKind.Agent,
            tenantId = aliceKey.service,
            classifications = setOf(DataClassification.Personal),
            subject = "user:bob",
        )
        val crossSubject = broker.execute(
            ConnectBrokerRequest(
                toolName = "google.calendar.events.list",
                principal = bob,
                sealedToken = sealed,
                arguments = jsonObj("""{"calendarId":"primary"}"""),
                nowMillis = 110_000L,
                maxExposure = McpExposure.Read,
            ),
        )
        assertEquals("invalid_grant", assertIs<ConnectCallResult.Denied>(crossSubject).code)
    }

    @Test
    fun brokerEnforcesPresenceConfirmationWithoutConsumingOnExpiredGrant() = runBlocking {
        connectAlice(listOf(CALENDAR_FULL))
        google.api = { MockResponse().setResponseCode(204) }
        val sealed = assertNotNull(
            broker.issueSealedGrant(aliceKey, setOf("calendar/events.delete"), ttlMillis = 60_000L),
        )
        val deleteArgs = jsonObj("""{"calendarId":"primary","eventId":"evt-1"}""")
        val unconfirmed = broker.execute(
            ConnectBrokerRequest("google.calendar.events.delete", alicePrincipal(), sealed, deleteArgs, 110_000L),
        )
        assertEquals("confirmation_required", assertIs<ConnectCallResult.Denied>(unconfirmed).code)

        val seenModes = mutableListOf<ConfirmationMode>()
        val confirm = McpConfirmation { _, _, mode, _ ->
            seenModes += mode
            true
        }
        val expired = broker.execute(
            ConnectBrokerRequest("google.calendar.events.delete", alicePrincipal(), sealed, deleteArgs, 200_000L),
            confirmation = confirm,
        )
        assertEquals("expired", assertIs<ConnectCallResult.Denied>(expired).code)
        assertTrue(seenModes.isEmpty(), "Expired grant must not consume single-use confirmation")

        val confirmed = broker.execute(
            ConnectBrokerRequest("google.calendar.events.delete", alicePrincipal(), sealed, deleteArgs, 110_000L),
            confirmation = confirm,
        )
        assertIs<ConnectCallResult.Done>(confirmed)
        assertEquals(listOf(ConfirmationMode.Presence), seenModes)
    }

    private companion object {
        const val CALENDAR_FULL = "https://www.googleapis.com/auth/calendar"
    }
}
