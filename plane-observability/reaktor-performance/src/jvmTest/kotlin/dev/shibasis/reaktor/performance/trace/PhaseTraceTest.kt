package dev.shibasis.reaktor.performance.trace

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhaseTraceTest {
    @Test
    fun offsetsCountFromTheMonotonicOriginAndKeepTheWallAndProcessAnchors() {
        val time = ManualTime()
        val trace = TraceLedger(clocks = time.clocks).open("launch")
        time.advance(millis = 5)
        trace.mark("shown", mapOf("mode" to "agent"))
        time.advance(millis = 2)
        trace.span("graph") { time.advance(millis = 3) }

        val record = trace.snapshot()
        assertEquals(TraceOrigin(ManualTime.START, ManualTime.EPOCH, ManualTime.UPTIME), record.origin)
        assertEquals(5.millis, record.mark("shown")?.offsetNanos)
        assertEquals(mapOf("mode" to "agent"), record.mark("shown")?.attributes)
        assertEquals(7.millis, record.mark("graph")?.offsetNanos)
        assertEquals(3.millis, record.mark("graph")?.durationNanos)
        assertEquals(10.millis, record.mark("graph")?.endNanos)
        assertEquals(2.millis, record.between("shown", "graph"))
        assertTrue(record.marks.all { it.evidence == PhaseEvidence.Sampled && it.thread.isNotBlank() })
        assertNull(record.outcome)
    }

    @Test
    fun declaredPhasesThatNeverHappenedAreMissingNotZero() {
        val trace = TraceLedger(clocks = ManualTime().clocks).open("launch", expected = listOf("a", "b", "c"))
        trace.mark("a")
        trace.mark("c")

        val record = trace.finish()
        assertEquals(listOf("b"), record.missing)
        assertNull(record.mark("b"))
        assertNull(record.between("a", "b"))
        assertEquals(0L, record.between("a", "c"))
    }

    @Test
    fun timesFromAnotherClockAreLabelledInferred() {
        val trace = TraceLedger(clocks = ManualTime().clocks).open("launch")
        trace.infer("process.started", offsetNanos = -(40.millis))
        trace.mark("main.entered")

        val record = trace.snapshot()
        assertEquals(listOf("process.started", "main.entered"), record.marks.map { it.name })
        assertEquals(PhaseEvidence.Inferred, record.mark("process.started")?.evidence)
        assertEquals(PhaseEvidence.Sampled, record.mark("main.entered")?.evidence)
    }

    @Test
    fun anEventsOwnTimestampIsPlacedBeforeNowAndLabelledInferred() {
        val time = ManualTime()
        val trace = TraceLedger(clocks = time.clocks).open("switch")
        time.advance(millis = 20)
        trace.inferAgo("input.dispatched", nanosAgo = 3.millis)
        trace.mark("input.first")

        val record = trace.snapshot()
        assertEquals(17.millis, record.mark("input.dispatched")?.offsetNanos)
        assertEquals(PhaseEvidence.Inferred, record.mark("input.dispatched")?.evidence)
        assertEquals(3.millis, record.between("input.dispatched", "input.first"))
    }

    @Test
    fun aPendingSpanEndsOnceWhereverItsEndIsSeenAndAnUnendedOneRecordsNothing() {
        val time = ManualTime()
        val trace = TraceLedger(clocks = time.clocks).open("launch", expected = listOf("queue.wait", "never.ran"))
        val queued = trace.begin("queue.wait")
        trace.begin("never.ran")
        time.advance(millis = 40)
        queued.end()
        time.advance(millis = 5)
        queued.end()

        val record = trace.finish()
        assertEquals(listOf("queue.wait"), record.marks.map { it.name })
        assertEquals(0L, record.mark("queue.wait")?.offsetNanos)
        assertEquals(40.millis, record.mark("queue.wait")?.durationNanos)
        assertEquals(listOf("never.ran"), record.missing)
    }

    @Test
    fun furtherPhasesCanBeDeclaredOnceThePathIsKnown() {
        val trace = TraceLedger(clocks = ManualTime().clocks).open("launch", expected = listOf("parsed"))
        trace.mark("parsed")
        trace.expect(listOf("window", "parsed", "drawn"))
        trace.mark("window")

        val record = trace.finish()
        trace.expect(listOf("too.late"))
        assertEquals(listOf("drawn"), record.missing)
        assertEquals(listOf("drawn"), trace.snapshot().missing)
    }

    @Test
    fun finishFreezesTheRecordAndLateMarksAreOnlyCounted() {
        val finished = AtomicInteger()
        val observer = object : TraceObserver {
            override fun finished(snapshot: TraceSnapshot) {
                finished.incrementAndGet()
            }
        }
        val trace = TraceLedger(observer = observer, clocks = ManualTime().clocks).open("launch", listOf("a", "b"))
        trace.mark("a")
        trace.describe("kind", "warm")

        val first = trace.finish(TraceOutcome.Superseded)
        trace.mark("b")
        trace.span("c") { }
        trace.describe("kind", "cold")

        assertFalse(trace.isOpen)
        assertSame(first, trace.finish(TraceOutcome.Completed))
        assertSame(first, trace.snapshot())
        assertEquals(TraceOutcome.Superseded, first.outcome)
        assertEquals(listOf("a"), first.marks.map { it.name })
        assertEquals(listOf("b"), first.missing)
        assertEquals(mapOf("kind" to "warm"), first.attributes)
        assertEquals(0, first.dropped)
        assertEquals(2, trace.lateMarks)
        assertEquals(1, finished.get())
    }

    @Test
    fun capacityBoundsTheMarksAndCountsTheRest() {
        val trace = TraceLedger(marksPerTrace = 3, clocks = ManualTime().clocks).open("burst")
        repeat(5) { trace.mark("frame") }

        val record = trace.finish()
        assertEquals(3, record.marks.size)
        assertEquals(2, record.dropped)
        assertEquals(0, trace.lateMarks)
    }

    @Test
    fun aSpanThatThrowsIsRecordedAndItsFailureSurvivesAFailingObserver() {
        val observer = object : TraceObserver {
            override fun marked(trace: PhaseTrace, mark: PhaseMark): Unit = error("the sink is broken")

            override fun finished(snapshot: TraceSnapshot): Unit = error("the sink is broken")
        }
        val ledger = TraceLedger(observer = observer, clocks = ManualTime().clocks)
        val trace = ledger.open("launch")

        assertFailsWith<IOException> { trace.span("read") { throw IOException("disk") } }
        assertEquals("done", trace.span("retry") { "done" })
        trace.mark("shown")

        val record = trace.finish()
        assertEquals(listOf("read", "retry", "shown"), record.marks.map { it.name })
        assertEquals(mapOf("ended" to "abnormally"), record.mark("read")?.attributes)
        assertEquals(emptyMap<String, String>(), record.mark("retry")?.attributes)
        assertEquals(4, ledger.observerFailures)
    }

    @Test
    fun attributeMapsAreCopiedOnTheWayIn() {
        val trace = TraceLedger(clocks = ManualTime().clocks).open("launch")
        val attributes = mutableMapOf("projects" to "1")
        trace.mark("restore", attributes)
        attributes["projects"] = "9"
        attributes["leak"] = "yes"

        assertEquals(mapOf("projects" to "1"), trace.snapshot().mark("restore")?.attributes)
    }

    @Test
    fun marksFromManyThreadsAreAllKeptInOffsetOrder() {
        val trace = TraceLedger(marksPerTrace = THREADS * MARKS_PER_THREAD).open("contended")
        val start = CountDownLatch(1)
        val workers = List(THREADS) { worker ->
            thread(name = "marker-$worker") {
                start.await()
                repeat(MARKS_PER_THREAD) { trace.span("work") { trace.describe("worker", "$worker") } }
            }
        }
        start.countDown()
        workers.forEach(Thread::join)

        val record = trace.finish()
        assertEquals(THREADS * MARKS_PER_THREAD, record.marks.size)
        assertEquals(0, record.dropped)
        assertEquals(record.marks.map { it.offsetNanos }.sorted(), record.marks.map { it.offsetNanos })
        assertEquals(THREADS, record.marks.map { it.thread }.distinct().size)
    }

    @Test
    fun aRecordIsOneJsonLineAndReadsBackEqual() {
        val trace = TraceLedger(clocks = ManualTime().clocks).open("launch", expected = listOf("shown", "ready"))
        trace.mark("shown", mapOf("note" to "two\nlines"))
        trace.infer("clicked", offsetNanos = -(1.millis))
        trace.describe("kind", "warm")
        val record = trace.finish()

        val line = record.toLine()
        assertFalse('\n' in line)
        assertEquals(record, TraceSnapshot.parse(line))
        assertEquals(record, TraceSnapshot.parse("  $line\n"))
        assertNull(TraceSnapshot.parse("[hangar-startup] not json"))
    }

    @Test
    fun requestIdsAreUniqueOrderedAndOnlyTheLatestTracesAreKept() {
        val time = ManualTime()
        val ledger = TraceLedger(retained = 2, clocks = time.clocks)
        val requests = List(3) { ledger.open("switch").also { it.mark("input") }.request }

        assertEquals(listOf(1, 2, 3), requests.map { it.substringAfterLast('-').toInt() })
        assertTrue(requests.all { it.startsWith("${ledger.process}-") })
        assertEquals(requests.drop(1), ledger.recent().map { it.request })
        assertNotEquals(ledger.process, TraceLedger(clocks = time.clocks).process)
    }

    private companion object {
        const val THREADS = 8
        const val MARKS_PER_THREAD = 200
    }
}

internal class ManualTime {
    private var nanos = START
    val clocks = TraceClocks(monotonicNanos = { nanos }, epochMillis = { EPOCH }, processUptimeMillis = { UPTIME })

    fun advance(millis: Int) {
        nanos += millis.millis
    }

    companion object {
        const val START = 9_000_000_000L
        const val EPOCH = 1_797_759_000_000L
        const val UPTIME = 61_000L
    }
}

internal val Int.millis: Long get() = this * 1_000_000L
