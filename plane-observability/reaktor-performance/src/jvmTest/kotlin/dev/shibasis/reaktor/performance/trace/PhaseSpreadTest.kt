package dev.shibasis.reaktor.performance.trace

import dev.shibasis.reaktor.performance.ReaktorPerformanceCollector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PhaseSpreadTest {
    @Test
    fun absentPhasesStayOutOfTheQuantilesAndAreCounted() {
        val spreads = launches(readyAfterMillis = listOf(10, 30, null, 20)).phaseOffsets().associateBy { it.name }

        val ready = spreads.getValue("ready")
        assertEquals(3, ready.samples)
        assertEquals(1, ready.absent)
        assertEquals(Quantiles(min = 10.0, median = 20.0, p95 = 30.0, max = 30.0), ready.millis)
        assertEquals(PhaseEvidence.Sampled, ready.evidence)

        val never = spreads.getValue("input")
        assertEquals(0, never.samples)
        assertEquals(4, never.absent)
        assertNull(never.millis)
    }

    @Test
    fun oneInferredTimeMakesTheWholeSpreadInferred() {
        val traces = launches(readyAfterMillis = listOf(10, 20)) + launch { trace, _ ->
            trace.infer("ready", offsetNanos = 15.millis)
        }

        assertEquals(PhaseEvidence.Inferred, traces.phaseOffsets().single { it.name == "ready" }.evidence)
    }

    @Test
    fun durationsCoverSpansOnly() {
        val traces = List(3) { index ->
            launch { trace, time ->
                trace.mark("shown")
                trace.span("graph") { time.advance(millis = (index + 1) * 4) }
            }
        }
        val durations = traces.phaseDurations().associateBy { it.name }

        assertEquals(Quantiles(min = 4.0, median = 8.0, p95 = 12.0, max = 12.0), durations.getValue("graph").millis)
        assertNull(durations.getValue("shown").millis)
        assertEquals(0, durations.getValue("shown").absent)
    }

    @Test
    fun aGapIsMeasuredBetweenTwoPhasesWhereBothHappened() {
        val traces = listOf(5, 9, null).map { answeredAfter ->
            launch { trace, time ->
                time.advance(millis = 100)
                trace.mark("ready")
                if (answeredAfter != null) {
                    time.advance(millis = answeredAfter)
                    trace.infer("input", offsetNanos = (100 + answeredAfter).millis)
                }
            }
        }
        val gap = traces.phaseGap("response", from = "ready", to = "input")

        assertEquals("response", gap.name)
        assertEquals(2, gap.samples)
        assertEquals(1, gap.absent)
        assertEquals(Quantiles(min = 5.0, median = 9.0, p95 = 9.0, max = 9.0), gap.millis)
        assertEquals(PhaseEvidence.Inferred, gap.evidence)
        assertNull(traces.phaseGap("never", from = "ready", to = "missing").millis)
    }

    @Test
    fun spreadsBecomeSamplesAndMetricsOfTheSharedReport() {
        val collector = ReaktorPerformanceCollector("desktop")
        collector.record("launch.warm", launches(readyAfterMillis = listOf(10, 30, null, 20)).phaseOffsets())

        val ready = collector.recordedSamples().single { it.name == "launch.warm.ready" }
        assertEquals(3, ready.iterations)
        assertEquals(listOf(20.0, 10.0, 30.0), listOf(ready.medianMs, ready.bestMs, ready.worstMs))
        val metrics = collector.recordedMetrics().associate { it.name to it.value }
        assertEquals(30.0, metrics["launch.warm.ready.p95"])
        assertEquals(1.0, metrics["launch.warm.ready.absent"])
        assertEquals(4.0, metrics["launch.warm.input.absent"])
        assertNull(metrics["launch.warm.input.p95"])
    }

    private fun launches(readyAfterMillis: List<Int?>): List<TraceSnapshot> = readyAfterMillis.map { ready ->
        launch { trace, time ->
            if (ready != null) {
                time.advance(millis = ready)
                trace.mark("ready")
            }
        }
    }

    private fun launch(body: (PhaseTrace, ManualTime) -> Unit): TraceSnapshot {
        val time = ManualTime()
        val trace = TraceLedger(clocks = time.clocks).open("launch.warm", expected = listOf("ready", "input"))
        body(trace, time)
        return trace.finish()
    }
}
