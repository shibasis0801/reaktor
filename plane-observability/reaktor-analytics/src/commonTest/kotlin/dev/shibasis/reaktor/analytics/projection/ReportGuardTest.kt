package dev.shibasis.reaktor.analytics.projection

import dev.shibasis.reaktor.analytics.AgentAggregateGuard
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReportGuardTest {

    @Test
    fun identicalPrivacyRulesApplyAcrossEveryOutputSurface() {
        val columns = listOf("screen", "views", "users", "user_id", "email", "session_id", "props")
        val rows = listOf(
            listOf("home", "180", "42", "u-1", "a@example.com", "s-1", "{}"),
            listOf("rare_flow", "15", "9", "u-2", "b@example.com", "s-2", "{}"),
            listOf("boundary", "10", "10", "u-3", "c@example.com", "s-3", "{}"),
        )
        val expectedColumns = listOf("screen", "views", "users")
        val expectedRows = listOf(
            listOf("home", "180", "42"),
            listOf("rare_flow", AgentAggregateGuard.SMALL_SAMPLE, AgentAggregateGuard.SMALL_SAMPLE),
            listOf("boundary", "10", "10"),
        )
        for (surface in OutputSurface.entries) {
            val outcome = ReportGuard.projectTable(
                ReportRequest(surface = surface, view = "screens", columns = columns, rows = rows),
            )
            val allowed = assertIs<ReportOutcome.Allowed>(outcome)
            assertEquals(surface, allowed.report.surface)
            assertEquals(expectedColumns, allowed.report.columns)
            assertEquals(expectedRows, allowed.report.rows)
            assertEquals(1, allowed.report.suppressedRows)
            assertEquals(listOf("user_id", "email", "session_id", "props"), allowed.report.removedColumns)
            assertFalse(allowed.report.smallSampleWarning)
        }
    }

    @Test
    fun rowLevelPersonScopedAndIdentifyingPropertyQueriesAreRefusedOnEverySurface() {
        val blockedViews = listOf("people", "sessions", "recent", "person_events", "funnel_people", "analytics.people")
        for (surface in OutputSurface.entries) {
            for (view in blockedViews) {
                val outcome = ReportGuard.projectTable(
                    ReportRequest(
                        surface = surface,
                        view = view,
                        columns = listOf("users"),
                        rows = listOf(listOf("50")),
                    ),
                )
                assertIs<ReportOutcome.Refused>(outcome, "$surface/$view")
            }
            val personScoped = ReportGuard.projectTable(
                ReportRequest(
                    surface = surface,
                    view = "trends",
                    columns = listOf("users"),
                    rows = listOf(listOf("50")),
                    personScoped = true,
                ),
            )
            assertIs<ReportOutcome.Refused>(personScoped, "$surface/personScoped")
            for (prop in listOf("email", "user_id", "friend_id", "auth_token", "ip_address")) {
                val identifying = ReportGuard.projectTable(
                    ReportRequest(
                        surface = surface,
                        view = "trends",
                        columns = listOf("users"),
                        rows = listOf(listOf("50")),
                        filterProperty = prop,
                    ),
                )
                assertIs<ReportOutcome.Refused>(identifying, "$surface/$prop")
            }
        }
        assertNull(ReportGuard.refusalReason("trends", filterProperty = "screen"))
        assertNull(ReportGuard.refusalReason("funnel", filterProperty = "platform"))
        assertNotNull(ReportGuard.refusalReason("custom_view", allowedViews = setOf("trends", "funnel")))
    }

    @Test
    fun smallSampleWarningTriggersBelowTwentyDistinctPeople() {
        val columns = listOf("day", "users")
        assertTrue(ReportGuard.hasSmallSample(columns, listOf(listOf("2026-10-01", "19"))))
        assertTrue(ReportGuard.hasSmallSample(columns, listOf(listOf("2026-10-01", "12"))))
        assertFalse(ReportGuard.hasSmallSample(columns, listOf(listOf("2026-10-01", "20"))))
        assertFalse(ReportGuard.hasSmallSample(columns, listOf(listOf("2026-10-01", "250"))))
        assertEquals(20, ReportGuard.SMALL_SAMPLE_WARNING_THRESHOLD)

        val outcome = ReportGuard.projectTable(
            ReportRequest(
                surface = OutputSurface.Report,
                view = "trends",
                columns = columns,
                rows = listOf(listOf("2026-10-01", "15")),
            ),
        )
        val allowed = assertIs<ReportOutcome.Allowed>(outcome)
        assertTrue(allowed.report.smallSampleWarning)
    }

    @Test
    fun guardedCsvNeutralizesFormulasQuotesCellsAndRejectsRefusedOutcomes() {
        val allowed = ReportGuard.projectTable(
            ReportRequest(
                surface = OutputSurface.Extract,
                view = "screens",
                columns = listOf("screen", "users", "user_id"),
                rows = listOf(
                    listOf("=cmd|' /C calc'!A0", "25", "u-1"),
                    listOf("home, \"main\"", "30", "u-2"),
                    listOf("rare", "4", "u-3"),
                ),
            ),
        )
        val csv = ReportGuard.exportCsv(allowed).getOrThrow()
        val lines = csv.lines()
        assertEquals("screen,users", lines[0])
        assertEquals("'=cmd|' /C calc'!A0,25", lines[1])
        assertEquals("\"home, \"\"main\"\"\",30", lines[2])
        assertEquals("rare,<10", lines[3])

        val refused = ReportGuard.projectTable(
            ReportRequest(
                surface = OutputSurface.Extract,
                view = "people",
                columns = listOf("person"),
                rows = emptyList(),
            ),
        )
        assertTrue(ReportGuard.exportCsv(refused).isFailure)
    }

    @Test
    fun wirePayloadNormalizationPreservesLegacyToCanonicalCompatibility() {
        val legacy = """{"type":"com.example.analytics.AnalyticsEvent","name":"screen_view"}"""
        val normalized = ReportGuard.normalizeWirePayload(legacy).jsonObject
        assertEquals("reaktor.analytics.AnalyticsEvent", normalized.getValue("type").jsonPrimitive.content)
    }
}
