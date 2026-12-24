package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ActorStopTest {
    @Test
    fun drainingRunsWhatIsQueuedRefusesWhatComesLaterAndThenStops() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("drains")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val gate = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Hold(gate))
            actor.send(WorkMsg.Note("queued-1"))
            actor.send(WorkMsg.Note("queued-2"))
            runCurrent()

            val stopping = launch { actor.stop(StopMode.Drain(within = 5.seconds)) }
            runCurrent()
            assertFailsWith<ActorStoppedException> { actor.send(WorkMsg.Note("too-late")) }
            assertFalse(actor.trySend(WorkMsg.Note("too-late")))

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(stopping.isCompleted)
            assertEquals(listOf("queued-1", "queued-2"), actor.notes)
            assertIs<ActorStatus.Stopped>(actor.status.value)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aDrainThatOverrunsItsWindowStopsAndFailsTheAsksStillQueued() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("drain-overrun")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val gate = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Hold(gate))
            runCurrent()
            val queuedAsk = async { runCatching { actor.ask<Int>(Duration.INFINITE) { WorkMsg.Ping(it) } } }
            runCurrent()

            launch { actor.stop(StopMode.Drain(within = 100.milliseconds)) }
            advanceTimeBy(150.milliseconds)
            gate.complete(Unit)
            advanceUntilIdle()

            val failure = queuedAsk.await().exceptionOrNull()
            assertIs<ActorStoppedException>(failure)
            assertIs<ActorStatus.Stopped>(actor.status.value)
        } finally {
            graph.close()
        }
    }

    @Test
    fun anAskTheActorHeldWhenItStoppedFailsWithoutCancellingTheCaller() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("holds-replies")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val held = async { runCatching { actor.ask<String>(Duration.INFINITE) { WorkMsg.Keep(it) } } }
            runCurrent()
            assertTrue(actor.kept != null, "the turn kept the reply without answering it")

            actor.stop()
            advanceUntilIdle()

            val failure = held.await().exceptionOrNull()
            assertIs<ActorStoppedException>(failure)
            assertFalse(failure is CancellationException)
            assertTrue(held.isCompleted && !held.isCancelled, "the caller itself was not cancelled")
        } finally {
            graph.close()
        }
    }

    @Test
    fun aRestartFailsTheRepliesTheOldIncarnationStillOwed() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("owes-replies")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val held = async { runCatching { actor.ask<String>(Duration.INFINITE) { WorkMsg.Keep(it) } } }
            runCurrent()
            actor.send(WorkMsg.Fail)
            advanceUntilIdle()

            assertIs<ActorRestartedException>(held.await().exceptionOrNull())
            assertEquals(1L, actor.incarnation)
        } finally {
            graph.close()
        }
    }

    @Test
    fun anAskWhoseCallerWasCancelledIsDroppedBeforeItRuns() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("drops-cancelled")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val gate = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Hold(gate))
            runCurrent()
            val caller = launch { actor.ask<Int>(Duration.INFINITE) { WorkMsg.Ping(it) } }
            runCurrent()
            caller.cancel()
            runCurrent()

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(1L, actor.metrics.asksExpiredDropped)
            assertEquals(0, actor.ask<Int>(1.seconds) { WorkMsg.Ping(it) })
        } finally {
            graph.close()
        }
    }

    @Test
    fun aPipeToReplyForAnEarlierIncarnationIsDiscarded() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("stale-pipe")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val stale = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Later(stale))
            runCurrent()
            actor.send(WorkMsg.Fail)
            advanceUntilIdle()
            stale.complete(Unit)
            advanceUntilIdle()
            assertEquals(emptyList(), actor.arrivals, "the restarted incarnation never asked for that reply")

            val fresh = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Later(fresh))
            fresh.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(1L), actor.arrivals)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aSecondStopWaitsForTheLoopTheFirstOneStoppedAndPostStopRunsOnce() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("stops-twice")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val gate = CompletableDeferred<Unit>()
            actor.send(WorkMsg.Hold(gate))
            runCurrent()
            val first = launch { actor.stop() }
            runCurrent()
            val second = launch { actor.stop() }
            val third = launch { actor.stop(StopMode.Drain(within = 1.seconds)) }
            runCurrent()
            assertFalse(first.isCompleted || second.isCompleted || third.isCompleted, "the turn is still running")

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(first.isCompleted && second.isCompleted && third.isCompleted)
            assertIs<ActorStatus.Stopped>(actor.status.value)
            assertEquals(0, actor.interrupted, "an immediate stop waits for the turn boundary")
            assertEquals(listOf(0L), actor.stoppedIncarnations)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aLaterDrainNeverExtendsAnEarlierWindowAndItsEndCancelsTheRunningTurn() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("drain-earliest")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            val gate = CompletableDeferred<Unit>()
            val running = async { runCatching { actor.ask<Int>(Duration.INFINITE) { WorkMsg.Await(gate, it) } } }
            runCurrent()
            val queued = async { runCatching { actor.ask<Int>(Duration.INFINITE) { WorkMsg.Ping(it) } } }
            runCurrent()

            val short = launch { actor.stop(StopMode.Drain(within = 100.milliseconds)) }
            runCurrent()
            val long = launch { actor.stop(StopMode.Drain(within = 10.seconds)) }
            advanceTimeBy(99.milliseconds)
            runCurrent()
            assertFalse(short.isCompleted || long.isCompleted, "the window is still open")

            advanceTimeBy(2.milliseconds)
            runCurrent()
            assertTrue(short.isCompleted && long.isCompleted, "the earlier window ended both drains")
            assertFalse(gate.isCompleted)
            assertEquals(1, actor.interrupted, "the running turn was cancelled at its suspension")
            val interrupted = running.await().exceptionOrNull()
            assertIs<ActorStoppedException>(interrupted)
            assertTrue(running.isCompleted && !running.isCancelled, "the asker itself was not cancelled")
            assertIs<ActorStoppedException>(queued.await().exceptionOrNull())
            assertIs<ActorStatus.Stopped>(actor.status.value)
            assertEquals(listOf(0L), actor.stoppedIncarnations)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aRestartWhosePostStopFailsNeverRunsItTwiceForThatIncarnation() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("post-stop-once")
        val actor = graph.provides(key) { RecordingActor(it, key, failStops = 1) }
        try {
            actor.send(WorkMsg.Fail)
            advanceUntilIdle()

            assertEquals(listOf(0L), actor.stoppedIncarnations)
            assertIs<ActorStatus.Failed>(actor.status.value)
            assertFailsWith<ActorStoppedException> { actor.send(WorkMsg.Note("after")) }
        } finally {
            graph.close()
        }
    }

    @Test
    fun everyStartAfterSavingGetsItsOwnPostStop() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("post-stop-per-start")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            runCurrent()
            actor.transition(Lifecycle.Saving)
            runCurrent()
            actor.transition(Lifecycle.Restoring)
            actor.transition(Lifecycle.Attaching)
            runCurrent()
            actor.stop()
            advanceUntilIdle()

            assertEquals(2, actor.starts)
            assertEquals(listOf(0L, 0L), actor.stoppedIncarnations)
        } finally {
            graph.close()
        }
    }

    @Test
    fun storeNamesNoLongerCollideWhenSeparatorsAreFlattened() {
        val namespaced = actorKey<String>("outbox", namespace = "chat")
        val flattened = actorKey<String>("chat_outbox")
        assertEquals("actors/chat%2Foutbox", namespaced.storeName)
        assertEquals("actors/chat_outbox", flattened.storeName)
        assertEquals("actors/a%25b", actorKey<String>("a%b").storeName)
        assertEquals("actors/workbench.command-queue", actorKey<String>("workbench.command-queue").storeName)
        assertEquals("actors/unicode-α", actorKey<String>("unicode-α").storeName)
        assertEquals("actors/smile%F0%9F%98%80", actorKey<String>("smile😀").storeName)
    }
}
