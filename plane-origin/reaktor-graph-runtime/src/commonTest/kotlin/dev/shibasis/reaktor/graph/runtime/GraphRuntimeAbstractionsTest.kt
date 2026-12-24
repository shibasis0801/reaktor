package dev.shibasis.reaktor.graph.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphRuntimeAbstractionsTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sharedWatcherStartsOnFirstRetainAndCancelsOnLastRelease() = runTest {
        var starts = 0
        var stops = 0
        val watcher = SharedWatcher(backgroundScope) {
            starts += 1
            try {
                awaitCancellation()
            } finally {
                stops += 1
            }
        }

        val first = watcher.retain()
        val second = watcher.retain()
        runCurrent()
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertTrue(watcher.isActive())

        first.release()
        runCurrent()
        assertEquals(0, stops)
        assertTrue(watcher.isActive())

        second.release()
        runCurrent()
        assertEquals(1, stops)
        assertFalse(watcher.isActive())
    }

    @Test
    fun keyedNodePoolEvictsOnlyIdleEntriesBeyondCapacity() {
        val evicted = mutableListOf<String>()
        val pool = KeyedNodePool<String, String>(
            maxIdleEntries = 1,
            create = { "node-$it" },
            onEvict = { key, _ -> evicted += key },
        )

        assertEquals("node-a", pool.acquire("a"))
        assertEquals("node-b", pool.acquire("b"))
        assertEquals("node-c", pool.acquire("c"))

        pool.release("a")
        pool.release("b")
        assertEquals(listOf("a"), evicted)
        assertEquals(2, pool.size)

        pool.release("c")
        assertEquals(listOf("a", "b"), evicted)
        assertEquals(1, pool.size)
    }

    @Test
    fun singleFlightGateBlocksConcurrentDuplicateKeysAndOptimisticRevertsOnFailure() = runTest {
        val gate = SingleFlightGate()
        val started = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()

        val first = async {
            gate.runIfIdle("save") {
                started.complete(Unit)
                allowFinish.await()
                "saved"
            }
        }
        started.await()
        assertTrue(gate.isBusy("save"))
        assertNull(gate.runIfIdle("save") { "duplicate" })

        allowFinish.complete(Unit)
        assertEquals("saved", first.await())
        assertFalse(gate.isBusy("save"))

        var value = "before"
        val failed = runOptimistic(
            optimistic = { value = "optimistic" },
            commit = { error("boom") },
            revert = { value = "before" },
        )
        assertTrue(failed.isFailure)
        assertEquals("before", value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sharedWatcherAndSingleFlightGateReleaseDeterministicallyOnCancellation() = runTest {
        var starts = 0
        var stops = 0
        val watcher = SharedWatcher(backgroundScope) {
            starts += 1
            try {
                awaitCancellation()
            } finally {
                stops += 1
            }
        }
        val retained = CompletableDeferred<Unit>()
        val holder = launch {
            val handle = watcher.retain()
            retained.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                handle.release()
            }
        }
        retained.await()
        runCurrent()
        assertEquals(1, starts)
        assertTrue(watcher.isActive())

        holder.cancel(CancellationException("cancelled"))
        holder.join()
        runCurrent()
        assertFalse(watcher.isActive())
        assertEquals(1, stops)

        val gate = SingleFlightGate()
        val entered = CompletableDeferred<Unit>()
        val flight = launch {
            gate.runIfIdle("deploy") {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        assertTrue(gate.isBusy("deploy"))

        flight.cancel(CancellationException("aborted"))
        flight.join()
        assertFalse(gate.isBusy("deploy"))
        assertEquals("recovered", gate.runIfIdle("deploy") { "recovered" })
    }
}
