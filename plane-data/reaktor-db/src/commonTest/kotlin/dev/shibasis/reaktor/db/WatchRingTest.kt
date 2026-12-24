package dev.shibasis.reaktor.db

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.db.sync.Hlc
import dev.shibasis.reaktor.db.sync.HlcClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WatchRingTest {
    @Test
    fun aSlowConsumerGetsTheCompactionFloorWhileLiveConsumersCanResume() = runTest {
        val ring = WatchRing<String>(capacity = 2)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pages = async {
            val seen = mutableListOf<WatchPage<String>>()
            ring.watch(0).collect { page ->
                seen += page
                if (seen.size == 1) {
                    started.complete(Unit)
                    release.await()
                }
            }
            seen
        }
        ring.append("first")
        started.await()
        repeat(4) { ring.append("item-$it") }
        release.complete(Unit)
        assertEquals(listOf(WatchPage.Events(listOf(WatchRecord(1L, "first"))), WatchPage.Compacted(3)), pages.await())
        val resumed = assertIs<WatchPage.Events<String>>(ring.watch(3).first())
        assertEquals(listOf(WatchRecord(4, "item-2"), WatchRecord(5, "item-3")), resumed.records)
        assertEquals(listOf(WatchPage.Compacted(3)), ring.watch(0).toList())
    }

    @Test
    fun aCursorThisRingNeverIssuedIsRejectedInsteadOfWaitingForever() = runTest {
        val ring = WatchRing<String>()
        ring.append("one")
        assertFailsWith<IllegalArgumentException> { ring.read(2) }
        assertFailsWith<IllegalArgumentException> { ring.read(-1) }
        assertFailsWith<IllegalArgumentException> { ring.watch(after = 500).first() }
        assertEquals(WatchPage.Events(emptyList()), ring.read(1))
        assertEquals(listOf(WatchRecord(1L, "one")), assertIs<WatchPage.Events<String>>(ring.read(0)).records)

        val restarted = MemoryObjectDatabase()
        assertFailsWith<IllegalArgumentException> { restarted.watch(after = 1).first() }
    }

    @Test
    fun databaseWatchDeliversMutationsWithoutAdvancingOnReads() = runTest {
        val database = MemoryObjectDatabase()
        val serializer = String.serializer()
        val received = async { database.watch(0).first() }
        database.get("notes", "one", String::class, serializer)
        assertEquals(0, database.watchRevision)
        database.put("notes", "one", "hello", serializer)
        val events = assertIs<WatchPage.Events<DatabaseEvent>>(received.await())
        assertIs<DatabaseEvent.Put<*>>(events.records.single().value)
        database.delete("notes", "one")
        assertEquals(2, database.watchRevision)
    }

    @Test
    fun versionedWritesAndBatchCommitsReportLocalOriginInWatchRing() = runTest {
        val database = MemoryObjectDatabase()
        val serializer = String.serializer()
        val start = database.watchRevision
        assertTrue(database.replace("notes", "one", null, "first", serializer))
        assertTrue(database.commit(WriteBatch(listOf(VersionedWrite("notes", "two", "\"second\"", null)))))
        val page = assertIs<WatchPage.Events<DatabaseEvent>>(database.watch(start).first())
        assertEquals(2, page.records.size)
        val first = assertIs<DatabaseEvent.Invalidated>(page.records[0].value)
        val second = assertIs<DatabaseEvent.Invalidated>(page.records[1].value)
        assertEquals(Origin.Local, first.origin)
        assertEquals(Origin.Local, second.origin)
        assertEquals("one", first.key)
        assertEquals("two", second.key)
    }

    @Test
    fun aFutureClockIsRejectedWithoutMovingTheLocalClock() {
        var wall = 1_000L
        val clock = HlcClock("local", { wall }, maxFutureDriftMillis = 50)
        val prior = clock.tick()
        assertFailsWith<IllegalArgumentException> { clock.receive(Hlc(Long.MAX_VALUE, 0, "remote")) }
        assertEquals(Hlc(prior.wallMs, prior.counter + 1, "local"), clock.tick())
        val permitted = Hlc(1_050, 5, "remote")
        clock.receive(permitted)
        wall -= 10
        assertTrue(clock.tick() > permitted)
    }
}
