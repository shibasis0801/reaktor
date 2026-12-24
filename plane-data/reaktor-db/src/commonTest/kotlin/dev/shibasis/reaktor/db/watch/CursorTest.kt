package dev.shibasis.reaktor.db.watch

import dev.shibasis.reaktor.db.WatchInterrupted
import dev.shibasis.reaktor.db.WatchPage
import dev.shibasis.reaktor.db.WatchRing
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class CursorTest {
    @Test
    fun equalOffsetsCannotCrossGenerationsOrWaitForAFutureHead() = runTest {
        val old = MemoryObjectDatabase()
        val fresh = MemoryObjectDatabase()
        listOf(old, fresh).forEach { it.put("docs", "k", "v", String.serializer()) }
        val stale = old.watchCursor
        assertEquals(
            listOf(WatchPage.Unavailable(stale, WatchPage.Reason.WrongGeneration)),
            fresh.watch(stale).toList(),
        )
        val future = fresh.watchCursor.copy(sequence = 2)
        assertEquals(
            listOf(WatchPage.Unavailable(future, WatchPage.Reason.InvalidSequence)),
            fresh.watch(future).toList(),
        )
    }

    @Test
    fun byteEvictionAndOversizeWritesAdvanceTheExactFloorAndDrainInPages() = runTest {
        val ring = WatchRing<String>(4, 5) { it.length.toLong() }
        val initial = ring.cursor
        listOf("aaa", "bb", "cc").forEach { ring.append(it) }
        assertEquals(4L, ring.retainedBytes)
        assertEquals(WatchPage.Compacted(1), ring.read(initial))
        ring.append("oversize")
        assertEquals(4L, ring.floor)
        assertEquals(0L, ring.retainedBytes)
        val resume = ring.cursor
        listOf("1", "2", "3").forEach { ring.append(it) }
        ring.close()
        val pages = ring.watch(resume, limit = 2).toList()
        assertEquals(listOf("1", "2"), assertIs<WatchPage.Events<String>>(pages[0]).records.map { it.value })
        assertEquals("3", assertIs<WatchPage.Events<String>>(pages[1]).records.single().value)
        assertEquals(WatchPage.Unavailable(ring.cursor, WatchPage.Reason.Closed), pages[2])
        assertFailsWith<IllegalStateException> { ring.append("after") }
        assertFailsWith<IllegalArgumentException> { ring.read(resume, 0) }
    }

    @Test
    fun closingWakesIdleSubscribersAndTelemetryOverflowIsObservable() = runTest {
        val db = MemoryObjectDatabase()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { db.watch().toList() }
        val release = CompletableDeferred<Unit>()
        val blocked = async(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<WatchInterrupted> { db.events.collect { release.await() } }
        }
        repeat(300) { db.get("docs", "$it", String::class, String.serializer()) }
        release.complete(Unit)
        assertIs<WatchPage.Compacted>(blocked.await().page)
        db.closeWatches()
        db.closeWatches()
        val terminal = WatchPage.Unavailable(db.watchCursor, WatchPage.Reason.Closed)
        assertEquals(listOf(terminal), waiting.await())
        assertEquals(listOf(terminal), db.watch(db.watchCursor).toList())
        val stopped = assertFailsWith<WatchInterrupted> { db.watch(db.watchRevision).toList() }
        assertEquals(terminal, stopped.page)
    }
}
