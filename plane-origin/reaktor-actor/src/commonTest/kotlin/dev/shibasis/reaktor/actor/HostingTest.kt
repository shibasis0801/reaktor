package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.core.Graph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class HostingTest {
    private sealed interface Command {
        data object Open : Command
        data object Close : Command
        data object Fail : Command
        data class Increment(val reply: Reply<Int>) : Command
    }

    private val key = actorKey<Command>("facility", "doors")

    private class Store : ActorStateStore<String, MachineSlot<Int>> {
        override val exclusionMode = ActorExclusionMode.Exclusive
        private val lock = Mutex()
        var saved: MachineRecord<Int>? = null
        var beforeCommit: suspend () -> Unit = {}

        override suspend fun <Out> transact(input: String, execute: suspend (MachineSlot<Int>) -> Out) = lock.withLock {
            assertEquals("actors/doors%2Ffacility", input)
            val copy = MachineSlot(saved)
            val result = execute(copy)
            beforeCommit()
            saved = copy.record
            result
        }
    }

    private inner class Hosted(graph: Graph, override val journal: MachineJournal<Int>) :
        MachineActor<Command, Door, Int>(graph, key, DoorMachine, 0, restartPolicy = ActorRestartPolicy.Immediate) {
        var received = 0

        override suspend fun receive(message: Command) {
            received++
            when (message) {
                Command.Open -> fire(DoorMachine.open, turnSnapshot.data + 1)
                Command.Close -> fire(DoorMachine.shut)
                Command.Fail -> {
                    fire(DoorMachine.shut, 100)
                    error("interrupted before commit")
                }
                is Command.Increment -> {
                    update(turnSnapshot.data + 1)
                    message.reply.complete(turnSnapshot.data)
                }
            }
        }
    }

    @Test
    fun crashRollsBackAndUsesTheOriginalDeadline() = runTest {
        val store = Store()
        val journal = MachineJournal(store) { testScheduler.currentTime }
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val actor = graph.provides(key) { Hosted(it, journal) }
            actor.send(Command.Open)
            runCurrent()
            val initial = assertNotNull(actor.fence)
            assertEquals(initial, actor.snapshot.value.fence)
            advanceTimeBy(20.seconds)
            actor.send(Command.Fail)
            runCurrent()
            assertEquals(initial + 1, actor.fence)
            assertEquals(store.saved?.fence, actor.snapshot.value.fence)
            assertEquals(1, actor.data)
            assertEquals(1L, actor.snapshot.value.position.taken)
            assertEquals(Door.Open, actor.state)
            val committed = store.saved
            actor.sendFenced(initial, Command.Close)
            runCurrent()
            assertSame(committed, store.saved)
            assertEquals(1L, actor.metrics.messagesDropped)
            assertEquals(Door.Open, actor.state)
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(Door.Closed, actor.state)
            assertEquals(2L, store.saved?.checkpoint?.taken)
            assertEquals(DoorMachine.autoClose.name, store.saved?.checkpoint?.verb)
        } finally {
            graph.close()
        }
    }

    @Test
    fun takeoverRejectsTheOldHostBeforeDeliveryAndCannotBeReclaimedByRestart() = runTest {
        val store = Store()
        val journal = MachineJournal(store) { testScheduler.currentTime }
        val first = actorGraph(StandardTestDispatcher(testScheduler))
        val second = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val old = first.provides(key) { Hosted(it, journal) }
            old.send(Command.Open)
            runCurrent()
            val active = second.provides(key) { Hosted(it, journal) }
            runCurrent()
            val fence = assertNotNull(active.fence)
            assertTrue(fence > assertNotNull(old.fence))
            old.send(Command.Close)
            runCurrent()
            assertEquals(1, old.received)
            assertEquals(0L, old.metrics.restarts)
            assertFalse(old.trySend(Command.Close))
            assertEquals(Door.Open, active.state)
            active.sendFenced(fence, Command.Close)
            active.stop(StopMode.Drain(within = 5.seconds))
            assertEquals(Door.Closed.name, store.saved?.checkpoint?.stateName)
            assertEquals(fence, store.saved?.fence)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun overdueVisitFiresOnceAfterTheHostIsRecreated() = runTest {
        val store = Store()
        val journal = MachineJournal(store) { testScheduler.currentTime }
        val first = actorGraph(StandardTestDispatcher(testScheduler))
        val actor = first.provides(key) { Hosted(it, journal) }
        actor.send(Command.Open)
        runCurrent()
        actor.stop()
        first.close()
        advanceTimeBy(55.seconds)
        val second = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val restored = second.provides(key) { Hosted(it, journal) }
            runCurrent()
            assertEquals(Door.Closed, restored.state)
            assertEquals(2L, restored.snapshot.value.position.taken)
            assertEquals(30_000L, restored.snapshot.value.position.enteredAtMillis)
            assertEquals(1, restored.data)
            assertEquals(0, restored.metrics.activeTimers)
        } finally {
            second.close()
        }
    }

    @Test
    fun failedCommitCannotPublishAReplyOrSnapshot() = runTest {
        val store = Store()
        val journal = MachineJournal(store) { testScheduler.currentTime }
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        try {
            val actor = graph.provides(key) { Hosted(it, journal) }
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            store.beforeCommit = {
                store.beforeCommit = {}
                gate.await()
                error("commit failed")
            }
            val caller = launch {
                val failure = assertFailsWith<IllegalStateException> { actor.ask<Int> { Command.Increment(it) } }
                assertEquals("commit failed", failure.message)
            }
            runCurrent()
            assertFalse(caller.isCompleted)
            assertEquals(0, actor.snapshot.value.data)
            gate.complete(Unit)
            runCurrent()
            assertTrue(caller.isCompleted)
            assertEquals(0, store.saved?.data)
            assertEquals(1L, actor.metrics.restarts)
            assertEquals(1, actor.ask<Int> { Command.Increment(it) })
            assertEquals(1, store.saved?.data)
            assertIs<ActorStatus.Running>(actor.status.value)
        } finally {
            graph.close()
        }
    }

    @Test
    fun supervisorCannotResumeAHostThatFailedToAcquireItsFence() = runTest {
        val store = Store()
        store.beforeCommit = { error("unavailable") }
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        graph.actorSupervisorStrategy = ActorSupervisorStrategy { _, _, _ -> ActorDirective.Resume }
        val observed = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { observed += it }
        try {
            val host = graph.provides(key) { Hosted(it, MachineJournal(store)) }
            host.send(Command.Open)
            runCurrent()
            assertEquals(ActorDirective.Stop, observed.single().directive)
            assertEquals(0, host.received)
            assertFalse(host.trySend(Command.Open))
            assertEquals(null, host.fence)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aLocalOnlyStoreCannotFenceHosts() {
        val local = object : ActorStateStore<String, MachineSlot<Int>> {
            override val exclusionMode = ActorExclusionMode.Local
            override suspend fun <Out> transact(input: String, execute: suspend (MachineSlot<Int>) -> Out): Out =
                execute(MachineSlot())
        }
        assertFailsWith<IllegalArgumentException> { MachineJournal(local) }
    }
}
