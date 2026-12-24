package dev.shibasis.reaktor.work.host

import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class DurableWakeTimerTest {
    @Test fun aFailedReadRetriesOnTheNextGraphChange() = runTest {
        val database = MemoryObjectDatabase()
        database.put("__reaktor_work_wakes", "workspace", "unreadable", String.serializer())
        val failures = mutableListOf<Exception>()
        val ticks = mutableListOf<Long>()
        val timer = DurableWakeTimer(database, "workspace", clock()) { failures.add(it) }

        backgroundScope.launch {
            timer.run({ if (ticks.isEmpty()) 0L else null }, { at -> ticks.add(at) })
        }
        runCurrent()
        assertIs<UnreadableObjectException>(failures.single())

        timer.changed()
        runCurrent()
        assertEquals(1, failures.size)
        database.delete("__reaktor_work_wakes", "workspace")
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(ticks.isEmpty())

        timer.changed()
        runCurrent()
        assertEquals(listOf(5_000L), ticks)
        assertEquals(1, failures.size)
    }

    @Test fun aFailedRefreshKeepsTheArmedDeadline() = runTest {
        val database = MemoryObjectDatabase()
        val failures = mutableListOf<Exception>()
        val ticks = mutableListOf<Long>()
        val timer = DurableWakeTimer(database, "workspace", clock()) { failures.add(it) }
        backgroundScope.launch {
            timer.run({ if (ticks.isEmpty()) 1_000L else null }, { at -> ticks.add(at) }) {
                database.get("refresh", "value", Long::class, Long.serializer())
            }
        }
        runCurrent()
        database.put("refresh", "value", "unreadable", String.serializer())
        advanceTimeBy(100)
        timer.changed()
        runCurrent()
        assertIs<UnreadableObjectException>(failures.single())

        database.delete("refresh", "value")
        advanceTimeBy(899)
        runCurrent()
        assertTrue(ticks.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1_000L), ticks)
        assertEquals(1, failures.size)
    }

    @Test fun aReadFailingAfterCancellationIsDropped() = runTest {
        val database = MemoryObjectDatabase()
        database.put("refresh", "value", "unreadable", String.serializer())
        val failures = mutableListOf<Exception>()
        val timer = DurableWakeTimer(database, "workspace", clock()) { failures.add(it) }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = backgroundScope.launch {
            timer.run({ null }, { false }) {
                withContext(NonCancellable) {
                    reading.complete(Unit)
                    release.await()
                    database.get("refresh", "value", Long::class, Long.serializer())
                }
            }
        }

        reading.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue(failures.isEmpty())
    }

    @Test fun overdueWakeChangesDoNotChurnPersistedWakeRows() = runTest {
        val database = MemoryObjectDatabase()
        val timer = DurableWakeTimer(database, "workspace", clock())
        val job = backgroundScope.launch {
            timer.run({ at -> at }, { false })
        }
        runCurrent()
        val revisionAfterArm = database.watchRevision
        assertTrue(revisionAfterArm > 0L)
        repeat(10) {
            advanceTimeBy(1)
            timer.changed()
            runCurrent()
        }
        val revisionAfterNoise = database.watchRevision
        job.cancel()
        job.join()
        assertEquals(revisionAfterArm, revisionAfterNoise)
    }

    private fun TestScope.clock() = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
    }
}
