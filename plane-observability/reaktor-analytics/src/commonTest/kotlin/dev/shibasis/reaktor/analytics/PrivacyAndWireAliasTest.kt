package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.work.graph.Refusal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivacyAndWireAliasTest {

    @Test
    fun analyticsAppDataClassTagsScrubPersonalAndSensitiveForAgents() {
        val app = sampleApp()
        assertEquals(DataClass.Public, app.dataClassOf("screen"))
        assertEquals(DataClass.Unclassified, app.dataClassOf("unknown_prop"))
        assertEquals(DataClass.Personal, app.dataClassOf("email"))
        assertEquals(DataClass.Sensitive, app.dataClassOf("auth_token"))
        assertFalse(DataClass.Public.isPii)
        assertFalse(DataClass.Internal.isPii)
        assertTrue(DataClass.Personal.isPii)
        assertTrue(DataClass.Sensitive.isPii)
        assertFalse(DataClass.Unclassified.agentReadable)
        assertTrue(app.declares("build"))
        assertFalse(app.declares("unknown_prop"))

        val scrubbed = app.scrubForAgent(sampleProps())
        assertEquals(setOf("screen", "build"), scrubbed.keys)
        assertFalse("email" in scrubbed)
        assertFalse("auth_token" in scrubbed)
        assertFalse("unknown_prop" in scrubbed)
    }

    @Test
    fun analyticsAppScrubsEventsForAgentsPseudonymizesWarehouseAndRejectsPiiAnonymous() {
        val app = sampleApp()
        val rawEvent = AnalyticsEvent(
            name = "screen_view",
            ts = 1_700_000_000_000L,
            sessionId = "sess-1",
            geoCell = "g0.5:25:146",
            props = sampleProps(),
            userId = "person-42",
            anonymous = AnonymousEventIdentity("install-7", 1_700_000_000_000L, "first-open-1"),
        )
        val agentSafe = app.scrubEventForAgent(rawEvent)
        assertNull(agentSafe.userId)
        assertNull(agentSafe.anonymous)
        assertNull(agentSafe.geoCell)
        assertEquals("", agentSafe.sessionId)
        assertEquals(setOf("screen", "build"), agentSafe.props.keys)

        val pseudonymizer = RotatingKeyPseudonymizer(
            keys = mapOf("k1" to "0123456789abcdef0123456789abcdef".encodeToByteArray()),
            activeKeyId = "k1",
        )
        val warehouseEvent = app.pseudonymizeForWarehouse(rawEvent, pseudonymizer)
        assertNotEquals("person-42", warehouseEvent.userId)
        assertTrue(pseudonymizer.verify("person-42", warehouseEvent.userId.orEmpty()))
        assertEquals(setOf("screen", "build"), warehouseEvent.props.keys)
        val install = warehouseEvent.anonymous?.id.orEmpty()
        assertFalse("install-7" in install)
        assertTrue(pseudonymizer.verify("install-7", install))
        assertEquals("first-open-1", warehouseEvent.anonymous?.firstOpenEventId)

        assertFailsWith<IllegalArgumentException> {
            AnalyticsApp(
                name = "bad",
                contracts = emptySet(),
                properties = setOf("email"),
                preAuthEvents = emptySet(),
                anonymousProperties = setOf("email"),
                propertyClasses = mapOf("email" to DataClass.Personal),
            )
        }
    }

    @Test
    fun aggregateGuardSuppressesCellsBelowTenDistinctPeopleAndValidatesBounds() {
        val cells = listOf(
            AggregateCell(key = "onboarding", distinctPeople = 15, eventCount = 42L),
            AggregateCell(key = "rare_flow", distinctPeople = 9, eventCount = 19L),
            AggregateCell(key = "single_user", distinctPeople = 1, eventCount = 3L),
            AggregateCell(key = "boundary", distinctPeople = 10, eventCount = 10L),
        )
        val allowed = assertIs<AgentQueryDecision.Allowed>(
            AgentAggregateGuard.evaluateView(view = "funnel_summary", cells = cells),
        )
        assertEquals(2, allowed.suppressedCount)

        val byKey = allowed.cells.associateBy { it.key }
        assertFalse(byKey.getValue("onboarding").suppressed)
        assertEquals(15, byKey.getValue("onboarding").distinctPeople)
        assertFalse(byKey.getValue("boundary").suppressed)
        assertEquals(10, byKey.getValue("boundary").distinctPeople)
        assertTrue(byKey.getValue("rare_flow").suppressed)
        assertEquals(0, byKey.getValue("rare_flow").distinctPeople)
        assertEquals(0L, byKey.getValue("rare_flow").eventCount)
        assertTrue(byKey.getValue("single_user").suppressed)
        assertEquals(0, byKey.getValue("single_user").distinctPeople)
        assertFailsWith<IllegalArgumentException> { AggregateCell(key = "bad", distinctPeople = -1, eventCount = 0L) }
    }

    @Test
    fun aggregateGuardRefusesRowLevelBlankAndUnlistedViewsForAgents() {
        val sampleCells = listOf(AggregateCell(key = "all", distinctPeople = 100, eventCount = 500L))
        val blockedViews = listOf(
            "recent",
            "sessions",
            "people",
            "person_events",
            "funnel_people",
            "  RECENT ",
            "analytics.person_events",
            "clickhouse.sessions",
        )
        for (blocked in blockedViews) {
            assertTrue(AgentAggregateGuard.isRowLevelView(blocked))
            assertEquals(AnalyticsViewKind.RowLevel, AgentAggregateGuard.classifyView(blocked))
            assertIs<AgentQueryDecision.Refused>(AgentAggregateGuard.evaluateView(view = blocked, cells = sampleCells))
        }
        assertEquals(AnalyticsViewKind.Aggregate, AgentAggregateGuard.classifyView("funnel_summary"))
        assertIs<AgentQueryDecision.Refused>(AgentAggregateGuard.evaluateView(view = "   ", cells = sampleCells))

        val allowlist = setOf("funnel_summary", "daily_active")
        assertIs<AgentQueryDecision.Allowed>(
            AgentAggregateGuard.evaluateView("funnel_summary", sampleCells, allowedAggregateViews = allowlist),
        )
        assertIs<AgentQueryDecision.Refused>(
            AgentAggregateGuard.evaluateView("ad_hoc_dump", sampleCells, allowedAggregateViews = allowlist),
        )
        assertFailsWith<IllegalArgumentException> {
            AgentAggregateGuard.evaluateView(view = "summary", cells = sampleCells, minDistinctPeople = 9)
        }
    }

    @Test
    fun tableGuardMasksCohortsBelowTenAndDropsIdentifyingColumns() {
        val columns = listOf("screen", "users", "views", "session_id", "Person")
        val rows = listOf(
            listOf("home", "42", "180", "s-1", "person-1"),
            listOf("rare_settings", "9", "11", "s-2", "person-2"),
            listOf("boundary", "10", "10", "s-3", "person-3"),
            listOf("unread", null, "4", "s-4", "person-4"),
        )
        val guarded = AgentAggregateGuard.guardTable(columns, rows)
        assertEquals(listOf("screen", "users", "views"), guarded.columns)
        assertEquals(listOf("session_id", "Person"), guarded.removedColumns)
        assertEquals(2, guarded.suppressedRows)
        assertEquals(
            listOf(
                listOf("home", "42", "180"),
                listOf("rare_settings", "<10", "<10"),
                listOf("boundary", "10", "10"),
                listOf("unread", "<10", "<10"),
            ),
            guarded.rows,
        )
        assertTrue(guarded.rows.flatten().none { it.orEmpty().startsWith("person-") || it.orEmpty().startsWith("s-") })
        assertFailsWith<IllegalArgumentException> { AgentAggregateGuard.guardTable(columns, rows, minDistinctPeople = 5) }
    }

    @Test
    fun aSuppressedCellShowsTheSmallSampleIndicatorInsteadOfACount() {
        assertEquals("<10", AgentAggregateGuard.SMALL_SAMPLE)
        val allowed = assertIs<AgentQueryDecision.Allowed>(
            AgentAggregateGuard.evaluateView(
                view = "screens",
                cells = listOf(AggregateCell("rare", 3, 4L), AggregateCell("common", 30, 90L)),
            ),
        )
        assertEquals(listOf("<10", "30"), allowed.cells.map { it.display })
    }

    @Test
    fun onlyTheActiveKeyMintsPseudonyms() {
        val v1 = RotatingKeyPseudonymizer(
            keys = mapOf("k1" to "0123456789abcdef0123456789abcdef".encodeToByteArray()),
            activeKeyId = "k1",
        )
        val v2 = v1.rotate("k2", "fedcba9876543210fedcba9876543210".encodeToByteArray())
        assertFailsWith<IllegalArgumentException> { v2.pseudonymize("person-42", keyId = "k1") }
        assertTrue(v2.pseudonymize("person-42").startsWith("k2:"))
    }

    @Test
    fun hmacSha256MatchesRfc4231TestVectors() {
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hmacHex("Jefe".encodeToByteArray(), "what do ya want for nothing?"),
        )
        assertEquals(
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
            hmacHex(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First"),
        )
    }

    @Test
    fun rotatingKeyPseudonymizerEnforcesStateMachineKeyLifecycle() {
        val exploration = PseudonymKeyLifecycle.assertValid()
        assertEquals(
            listOf(PseudonymKeyLifecycle.rotateOut, PseudonymKeyLifecycle.retire),
            exploration.shortestPath(PseudonymKeyPhase.Retired)?.map { it.move },
        )

        val keyV1 = "0123456789abcdef0123456789abcdef".encodeToByteArray()
        val keyV2 = "fedcba9876543210fedcba9876543210".encodeToByteArray()
        val v1 = RotatingKeyPseudonymizer(keys = mapOf("k1" to keyV1), activeKeyId = "k1")
        assertFalse("0123456789abcdef" in v1.toString())

        val tokenA = v1.pseudonymize("person-42")
        assertEquals(tokenA, v1.pseudonymize("person-42"))
        assertTrue(tokenA.startsWith("k1:"))
        assertEquals(64, tokenA.substringAfter(':').length)
        assertTrue(v1.verify("person-42", tokenA))
        assertFalse(v1.verify("person-99", tokenA))
        assertNull(v1.pseudonymizeOrNull("   "))
        assertFailsWith<Refusal> { v1.retire("k1") }

        val v2 = v1.rotate("k2", keyV2)
        assertEquals(PseudonymKeyPhase.VerifyOnly, v2.keyPhase("k1"))
        assertEquals(PseudonymKeyPhase.Active, v2.keyPhase("k2"))
        val rotatedToken = v2.pseudonymize("person-42")
        assertTrue(rotatedToken.startsWith("k2:"))
        assertNotEquals(tokenA, rotatedToken)
        assertTrue(v2.verify("person-42", rotatedToken))
        assertTrue(v2.verify("person-42", tokenA))

        val retired = v2.retire("k1")
        assertEquals(PseudonymKeyPhase.Retired, retired.keyPhase("k1"))
        assertFalse(retired.verify("person-42", tokenA))
        assertTrue(retired.verify("person-42", rotatedToken))
    }

    @Test
    fun wireAliasesNormalizeLegacyNamespacesAndDecodeNestedPayloads() {
        val legacyPrefix = listOf("ai", "legacy", "app", "data", "analytics").joinToString(".")
        assertEquals("reaktor.analytics.AnalyticsEvent", WireAliases.canonicalTypeName("$legacyPrefix.AnalyticsEvent"))
        assertEquals(
            "reaktor.analytics.EventsAccepted",
            WireAliases.canonicalTypeName("$legacyPrefix.AnalyticsResponse.Accepted"),
        )
        assertEquals("reaktor.analytics.EventBatch", WireAliases.canonicalTypeName("reaktor.analytics.EventBatch"))
        assertEquals("custom.other.Type", WireAliases.canonicalTypeName("custom.other.Type"))

        val legacyPayload = """
            {
                "type": "$legacyPrefix.AnalyticsResponse.Accepted",
                "accepted": 7,
                "retryDeduplicationBlocks": 2,
                "graphDefinitionDigest": "sha256:abc"
            }
        """.trimIndent()
        val decoded = WireAliases.decodeWithAliases(
            EventsAccepted.serializer(),
            legacyPayload,
            Json { ignoreUnknownKeys = true },
        )
        assertEquals(7, decoded.accepted)
        assertEquals(2, decoded.retryDeduplicationBlocks)
        assertEquals("sha256:abc", decoded.graphDefinitionDigest)

        val batchPayload = """
            {
                "type": "$legacyPrefix.EventBatch",
                "events": [
                    {
                        "type": "$legacyPrefix.AnalyticsEvent",
                        "name": "screen_view",
                        "ts": 1700000000000,
                        "sessionId": "s1"
                    }
                ]
            }
        """.trimIndent()
        val batch = WireAliases.decodeWithAliases(EventBatch.serializer(), batchPayload)
        assertEquals(1, batch.events.size)
        assertEquals("screen_view", batch.events.single().name)
    }

    private fun sampleApp(): AnalyticsApp = AnalyticsApp(
        name = "sample",
        contracts = setOf("sample.ui"),
        properties = setOf("screen", "build", "email", "auth_token"),
        preAuthEvents = setOf(AnalyticsEvents.FIRST_OPEN),
        anonymousProperties = setOf("screen"),
        propertyClasses = mapOf(
            "screen" to DataClass.Public,
            "build" to DataClass.Internal,
            "email" to DataClass.Personal,
            "auth_token" to DataClass.Sensitive,
        ),
    )

    private fun sampleProps(): Map<String, JsonPrimitive> = mapOf(
        "screen" to JsonPrimitive("home"),
        "build" to JsonPrimitive("42"),
        "email" to JsonPrimitive("user@example.test"),
        "auth_token" to JsonPrimitive("secret-value"),
        "unknown_prop" to JsonPrimitive("undeclared"),
    )

    private fun hmacHex(key: ByteArray, message: String): String =
        hmacSha256(key, message.encodeToByteArray()).joinToString("") { byte ->
            val value = byte.toInt() and 0xFF
            "0123456789abcdef"[value ushr 4].toString() + "0123456789abcdef"[value and 0x0F]
        }
}
