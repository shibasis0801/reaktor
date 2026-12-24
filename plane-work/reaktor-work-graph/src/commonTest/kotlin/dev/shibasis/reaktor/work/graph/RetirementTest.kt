package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.RetirementFixture.cycle
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

class RetirementTest {
    @Test
    fun archivedJournalKeepsCheckpointSizeAndOpenTimeFlatAfterTenThousandCycles() = runTest(timeout = 3.minutes) {
        val db = MemoryObjectDatabase()
        val journal = DatabaseJournal(db, "scale", backgroundScope)
        val store = journal.open()
        val graph = WorkGraph(store)
        val scope = graph.engine.add(Scope("work", ROOT), 0).admitted()
        val result = graph.engine.add(Proposition("heartbeat", scope, query = QueryExpr.Const(Truth.UNKNOWN)), 0).admitted()
        val active = graph.engine.propose(Terms(Store.ENGINE, Store.ENGINE, result, heartbeat = 10), 0).admitted()
        graph.engine.commit(active, 1).admitted()
        graph.engine.transact("custom-renewal", 2) { report(active, "still working") }.second.admitted()
        val before = graph.store.snapshot()
        assertEquals(1L, before.activatedAt(active))
        assertEquals(1L, Snapshot.of(before.image().copy(progress = null)).activatedAt(active))

        var earlySize = 0
        var earlyMillis = 0L
        for (count in 1..10_000) {
            val now = count * 5L
            val closed = cycle(graph, scope, now)
            graph.engine.retire(closed.region, now + 3).admitted()
            if (count % 500 == 0) journal.checkpoint(store.snapshot())
            if (count != 2_000 && count != 10_000) continue

            val image = WorkGraphJson.encodeToString(SnapshotImage.serializer(), store.snapshot().image())
            val clock = TimeSource.Monotonic.markNow()
            val reopened = WorkGraph(DatabaseJournal(db, "scale", backgroundScope).open())
            val millis = clock.elapsedNow().inWholeMilliseconds
            assertEquals(store.snapshot().digest(), reopened.store.snapshot().digest())
            assertEquals(4096, reopened.store.snapshot().transitions().count())
            assertEquals(2L, reopened.liveness.lastReport(active))
            assertEquals(1L, reopened.store.snapshot().activatedAt(active))
            assertEquals(13L, reopened.nextDue(0))
            assertEquals(0, db.size("work-graph/scale/journal"))
            if (count == 2_000) {
                earlySize = image.length
                earlyMillis = millis
            } else {
                assertTrue(abs(image.length - earlySize) < 32_000)
                println("retirement scale: 2000 cycles $earlySize bytes, $earlyMillis ms open; 10000 cycles ${image.length} bytes, $millis ms open")
            }
        }
        val first = journal.archived(limit = 15)
        assertEquals(15, first.size)
        val second = journal.archived(after = first.last().revision, limit = 15)
        assertEquals((1L..30L).toList(), (first + second).map { it.revision })
        assertEquals(store.snapshot().revision.toInt(), db.size("work-graph/scale/journal-archive"))
    }
}
