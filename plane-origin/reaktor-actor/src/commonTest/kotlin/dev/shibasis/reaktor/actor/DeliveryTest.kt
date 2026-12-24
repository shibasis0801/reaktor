package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.core.Graph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryTest {
    private sealed interface Event {
        data object Start : Event
        data object Cancel : Event
        data object Tick : Event
        data object Fail : Event
        data object FailLater : Event
        data object FailTimer : Event
        data class Hold(val gate: CompletableDeferred<Unit>) : Event
    }

    private class Worker(graph: Graph, policy: MailboxPolicy = MailboxPolicy()) :
        ActorNode<Event>(graph, Key, policy, restartPolicy = ActorRestartPolicy.Immediate) {
        var ticks = 0

        override suspend fun receive(message: Event) {
            when (message) {
                Event.Start -> startTimer("alarm", 1.seconds, Event.Tick)
                Event.Cancel -> cancelTimer("alarm")
                Event.Tick -> ticks++
                Event.Fail -> error("receive")
                Event.FailLater -> sideJob { launch { error("side job") } }
                Event.FailTimer -> every(1.seconds) { error("timer") }
                is Event.Hold -> message.gate.await()
            }
        }

        override suspend fun onTerminated(actor: ActorAddress, reason: ActorTerminationReason) = error("watch")

        companion object {
            val Key = actorKey<Event>("worker")
        }
    }

    @Test
    fun stopAndPauseCannotBeDisplacedByNotificationFloods() {
        val signals = SignalInbox()
        val watch = ActorSignal.Terminated(ActorAddress("test", "worker"), ActorTerminationReason.Closed)
        repeat(SignalInbox.CAPACITY + 10) { signals.offer(watch) }
        signals.offer(ActorSignal.Restart(null))
        signals.offer(ActorSignal.Pause(3))
        signals.offer(ActorSignal.Pause(2))
        assertEquals(ActorSignal.Pause(3), signals.poll())
        assertIs<ActorSignal.Restart>(signals.poll())
        assertEquals(11, signals.signalsDropped)
        signals.offer(ActorSignal.Stop(ActorTerminationReason.Stopped))
        assertIs<ActorSignal.Stop>(signals.poll())
        assertEquals(11L + SignalInbox.CAPACITY, signals.signalsDropped)
    }

    @Test
    fun stoppingAPausedActorReleasesItsHeldReplies() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("paused")
        try {
            val actor = graph.provides(key) { RecordingActor(it, key) }
            val caller = launch {
                assertFailsWith<ActorStoppedException> { actor.ask<String>(Duration.INFINITE) { WorkMsg.Keep(it) } }
            }
            runCurrent()
            actor.transition(Lifecycle.Saving)
            runCurrent()
            assertFalse(caller.isCompleted)
            actor.stop()
            runCurrent()
            assertTrue(caller.isCompleted)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aFailingShutdownHookIsReportedOnceAndContained() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("retiring")
        val failures = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { failures += it }
        try {
            val actor = graph.provides(key) { RecordingActor(it, key, failStops = 1) }
            runCurrent()
            actor.stop()
            assertIs<ActorStatus.Failed>(actor.status.value)
            assertEquals(ActorDirective.Escalate, failures.single().directive)
            assertEquals(listOf(0L), actor.stoppedIncarnations)
        } finally {
            graph.close()
        }
    }

    @Test
    fun graphShutdownDrainsAllHostsInOneWindow() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val hosts = List(2) { index ->
                val key = actorKey<WorkMsg>("host-$index")
                graph.provides(key) { RecordingActor(it, key) }
            }
            for (host in hosts) {
                host.send(WorkMsg.Note("accepted"))
                host.send(WorkMsg.Hold(CompletableDeferred()))
            }
            runCurrent()
            val shutdown = launch { graph.drainActors() }
            runCurrent()
            assertTrue(hosts.none { it.trySend(WorkMsg.Fail) })
            shutdown.join()
            assertEquals(5_000L, testScheduler.currentTime)
            for (host in hosts) {
                assertEquals(listOf("accepted"), host.notes)
                assertEquals(1, host.interrupted)
                assertIs<ActorStatus.Stopped>(host.status.value)
            }
        } finally {
            graph.close()
        }
    }

    @Test
    fun failedWatchTimerAndSideJobUseTheSameSupervisor() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val failures = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { failures += it }
        try {
            val worker = graph.provides(Worker.Key) { Worker(it) }
            worker.enqueueSignal(ActorSignal.Terminated(worker.address, ActorTerminationReason.Closed))
            worker.send(Event.FailLater)
            runCurrent()
            worker.send(Event.FailTimer)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(listOf("watch", "side job", "timer"), failures.map { it.error.message })
            assertTrue(failures.all { it.phase == ActorPhase.Internal })
            assertEquals(3L, worker.metrics.restarts)
            assertEquals(0, worker.metrics.activeTimers)
            worker.send(Event.Tick)
            worker.stop(StopMode.Drain(within = 5.seconds))
            assertEquals(1, worker.ticks)
        } finally {
            graph.close()
        }
    }

    @Test
    fun anObserverFailureDoesNotPreventTheDecidedRestart() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        graph.actorErrorObserver = ActorErrorObserver { error("observer failed") }
        try {
            val worker = graph.provides(Worker.Key) { Worker(it) }
            worker.send(Event.Fail)
            worker.send(Event.Tick)
            runCurrent()
            assertEquals(1, worker.ticks)
            assertEquals(1L, worker.metrics.restarts)
        } finally {
            graph.close()
        }
    }

    @Test
    fun cancelOrRestartInvalidatesAlreadyQueuedTicks() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val worker = graph.provides(Worker.Key) { Worker(it) }
            for (replacement in listOf(Event.Cancel, Event.Fail, Event.Start)) {
                val gate = CompletableDeferred<Unit>()
                worker.send(Event.Start)
                worker.send(Event.Hold(gate))
                worker.send(replacement)
                advanceTimeBy(2.seconds)
                gate.complete(Unit)
                runCurrent()
                assertEquals(0, worker.ticks)
            }
            assertEquals(3L, worker.metrics.messagesDropped)
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(1, worker.ticks)
        } finally {
            graph.close()
        }
    }

    @Test
    fun overflowAndRetirementAreBothCounted() = runTest {
        for (overflow in listOf(BufferOverflow.DROP_OLDEST, BufferOverflow.DROP_LATEST)) {
            val graph = actorGraph(StandardTestDispatcher(testScheduler))
            try {
                val worker = graph.provides(Worker.Key) { Worker(it, MailboxPolicy(1, overflow)) }
                worker.send(Event.Tick)
                worker.send(Event.Tick)
                assertEquals(1L, worker.metrics.messagesDropped)
                assertEquals(1, worker.metrics.mailboxDepth)
                worker.stop()
                assertEquals(2L, worker.metrics.messagesDropped)
                assertEquals(0, worker.metrics.mailboxDepth)
            } finally {
                graph.close()
            }
        }
    }

    @Test
    fun standaloneMailboxIsBoundedAndRetiresQueuedAndHeldAsks() = runTest {
        val gate = CompletableDeferred<Unit>()
        val box = Mailbox<CompletableDeferred<Unit>>(backgroundScope) { gate.await() }
        val held = launch { assertFailsWith<IllegalStateException> { box.ask<Unit> { it } } }
        runCurrent()
        val pending = launch { assertFailsWith<IllegalStateException> { box.ask<Unit> { it } } }
        runCurrent()
        repeat(MailboxPolicy.DEFAULT_CAPACITY - 1) { assertTrue(box.trySend(CompletableDeferred())) }
        assertFalse(box.trySend(CompletableDeferred()))
        box.close()
        runCurrent()
        assertTrue(held.isCompleted && pending.isCompleted)
        assertEquals(MailboxPolicy.DEFAULT_CAPACITY + 1L, box.messagesDropped)
        assertFalse(box.trySend(CompletableDeferred()))
        assertFailsWith<IllegalStateException> { box.send(CompletableDeferred()) }
    }

    @Test
    fun aFailedStandaloneAskIsReleasedBeforeHandlingTheNextRequest() = runTest {
        var failures = 0
        val box = Mailbox<CompletableDeferred<Int>>(backgroundScope, onError = { _, _ -> failures++ }) {
            if (failures == 0) error("aborted")
            it.complete(7)
        }
        try {
            assertFailsWith<IllegalStateException> { box.ask<Int> { it } }
            assertEquals(7, box.ask<Int> { it })
            assertEquals(1, failures)
        } finally {
            box.close()
        }
    }
}
