package dev.shibasis.reaktor.actor.link

import dev.shibasis.reaktor.actor.ActorAddress
import dev.shibasis.reaktor.actor.ActorMailboxOverflowException
import dev.shibasis.reaktor.actor.ActorNode
import dev.shibasis.reaktor.actor.ActorRef
import dev.shibasis.reaktor.actor.ActorStatus
import dev.shibasis.reaktor.actor.ActorStoppedException
import dev.shibasis.reaktor.actor.ActorTerminationReason
import dev.shibasis.reaktor.actor.AskTimeoutException
import dev.shibasis.reaktor.actor.AskTimeoutStage
import dev.shibasis.reaktor.actor.Reply
import dev.shibasis.reaktor.actor.actorGraph
import dev.shibasis.reaktor.actor.actorKey
import dev.shibasis.reaktor.actor.provides
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.remote.protocol.Authentication
import dev.shibasis.reaktor.remote.protocol.Hello
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.SessionEpochFence
import dev.shibasis.reaktor.remote.protocol.SessionEvent
import dev.shibasis.reaktor.remote.protocol.SessionLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class ReferenceContractTest {
    @Test
    fun localAndRemoteDeliveryTimeoutCancellationAndTermination() = runTest {
        for (remote in listOf(false, true)) {
            val fixture = Fixture(this, remote)
            try {
                val ref = fixture.ref
                runCurrent()
                assertIs<ActorStatus.Running>(ref.status.value)
                ref.send(Command(Change.Add))
                assertEquals(1, ref.ask<Int> { Command(Change.Read, it) })
                ref.send(Command(Change.Hold))
                val abandoned = async { ref.ask<Int>(Duration.INFINITE) { Command(Change.Add, it) } }
                runCurrent()
                abandoned.cancelAndJoin()
                runCurrent()
                assertFailsWith<AskTimeoutException> {
                    ref.ask<Int>(25.milliseconds) { Command(Change.Add, it) }
                }
                runCurrent()
                fixture.counter.release.complete(Unit)
                assertEquals(1, ref.ask<Int> { Command(Change.Read, it) })
                assertEquals(2L, fixture.counter.metrics.asksExpiredDropped)
                checkWatch(fixture)
            } finally {
                fixture.close()
            }
        }
    }

    private suspend fun TestScope.checkWatch(fixture: Fixture) {
        val watcher = fixture.watcher
        val ref = fixture.ref
        watcher.watch(ref)
        watcher.watch(ref)
        watcher.unwatch(ref)
        fixture.counter.stop()
        runCurrent()
        assertTrue(watcher.events.isEmpty())
        assertIs<ActorStatus.Stopped>(ref.status.value)
        watcher.watch(ref)
        runCurrent()
        assertEquals(ref.address, watcher.events.single().first)
        assertIs<ActorTerminationReason.Stopped>(watcher.events.single().second)
        assertFalse(ref.trySend(Command(Change.Add)))
        assertFailsWith<ActorStoppedException> { ref.ask<Int> { Command(Change.Read, it) } }
    }

    @Test
    fun remoteWatchIsDeliveredOnceAndEofFailsOutstandingAsks() = runTest {
        val fixture = Fixture(this, true)
        try {
            val ref = fixture.ref
            fixture.watcher.watch(ref)
            fixture.watcher.watch(ref)
            ref.send(Command(Change.Hold))
            val blocked = async {
                assertFailsWith<ActorStoppedException> {
                    ref.ask<Int>(Duration.INFINITE) { Command(Change.Read, it) }
                }
            }
            runCurrent()
            fixture.host?.close()
            runCurrent()
            blocked.await()
            assertIs<ActorTerminationReason.Closed>(fixture.watcher.events.single().second)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun singleCreditIsRecoveredAfterCancellationAndWaitingConsumesTheOriginalBudget() = runTest {
        val fixture = Fixture(this, true, items = 1)
        try {
            val ref = fixture.ref
            ref.send(Command(Change.Hold))
            val first = async { ref.ask<Int> { Command(Change.Read, it) } }
            runCurrent()
            assertFalse(ref.trySend(Command(Change.Add)))
            val timeout = assertFailsWith<AskTimeoutException> {
                ref.ask<Int>(5.milliseconds) { Command(Change.Add, it) }
            }
            assertEquals(AskTimeoutStage.Enqueue, timeout.stage)
            first.cancelAndJoin()
            runCurrent()
            assertTrue(ref.trySend(Command(Change.Add)))
            fixture.counter.release.complete(Unit)
            assertEquals(1, ref.ask<Int> { Command(Change.Read, it) })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun byteCreditAndAnExpiredWireDeadlinePreventEnqueue() = runTest {
        val limited = Fixture(this, true, bytes = 5)
        try {
            assertTrue(limited.ref.trySend(Command(Change.Add)))
            assertFalse(limited.ref.trySend(Command(Change.Add)))
            runCurrent()
            assertEquals(1L, limited.counter.metrics.messagesEnqueued)
            assertFailsWith<ActorMailboxOverflowException> {
                limited.ref.ask<Int> { Command(Change.Read, it) }
            }
            assertTrue(limited.ref.trySend(Command(Change.Add)))
            runCurrent()
            assertEquals(2L, limited.counter.metrics.messagesEnqueued)
        } finally {
            limited.close()
        }
        val expired = Fixture(this, true, transitMillis = 100)
        try {
            val failure = assertFailsWith<AskTimeoutException> {
                expired.ref.ask<Int>(10.milliseconds) { Command(Change.Add, it) }
            }
            assertEquals(AskTimeoutStage.Enqueue, failure.stage)
            assertEquals(0L, expired.counter.metrics.messagesEnqueued)
        } finally {
            expired.close()
        }
    }

    @Test
    fun wrongScopeAndRetiredGenerationNeverReachTheMailbox() = runTest {
        val denied = Fixture(this, true, scope = "other")
        try {
            runCurrent()
            assertFalse(denied.ref.trySend(Command(Change.Add)))
            assertEquals(0L, denied.counter.metrics.messagesEnqueued)
        } finally {
            denied.close()
        }
        val fenced = Fixture(this, true)
        try {
            runCurrent()
            fenced.fence.retire()
            assertFalse(fenced.ref.trySend(Command(Change.Add)))
            assertEquals(0L, fenced.counter.metrics.messagesEnqueued)
        } finally {
            fenced.close()
        }
    }
}

@Serializable
private enum class Change { Add, Read, Hold }

private data class Command(val change: Change, val reply: Reply<Int>? = null)

private val counterKey = actorKey<Command>("counter", "team/one")
private val observerKey = actorKey<Command>("observer")
private val contract = MessageContract<Command, Change, Int>(
    "counter.v1", Change.serializer(), Int.serializer(), Command::change, ::Command, Command::reply,
)

private class Counter(graph: Graph) : ActorNode<Command>(graph, counterKey) {
    private var value = 0
    val release = CompletableDeferred<Unit>()

    override suspend fun receive(message: Command) {
        when (message.change) {
            Change.Add -> value++
            Change.Read -> Unit
            Change.Hold -> release.await()
        }
        message.reply?.complete(value)
    }
}

private class Observer(graph: Graph) : ActorNode<Command>(graph, observerKey) {
    val events = mutableListOf<Pair<ActorAddress, ActorTerminationReason>>()

    override suspend fun receive(message: Command) {
        message.reply?.complete(events.size)
    }

    override suspend fun onTerminated(actor: ActorAddress, reason: ActorTerminationReason) {
        events.add(actor to reason)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class Fixture(
    private val test: TestScope,
    remote: Boolean,
    items: Int = 2,
    scope: String = "authorized",
    bytes: Int = 4096,
    transitMillis: Long = 0,
) {
    private val graph = actorGraph(StandardTestDispatcher(test.testScheduler))
    val counter = graph.provides(counterKey) { Counter(it) }
    val watcher = graph.provides(observerKey) { Observer(it) }
    val fence = SessionEpochFence.generation(42)
    val host: ExportedActor<Command>?
    val ref: ActorRef<Command>

    init {
        if (remote) {
            val limits = SessionLimits(streamWindowItems = items, streamWindowBytes = bytes)
            val hello = Hello(epoch = 42, limits = limits)
            val peer = RffiSession(hello, fence)
            val local = RffiSession(hello, fence)
            val start = peer.start()
            assertIs<SessionEvent.Authenticate>(peer.receive(local.start()))
            assertIs<SessionEvent.Authenticate>(local.receive(start))
            assertNull(peer.authenticate(Authentication.Accepted(42)))
            assertNull(local.authenticate(Authentication.Accepted(42)))
            val clock = { test.testScheduler.currentTime }
            val server = ExportedActor(peer, "authorized", counter, contract, test) { clock() + transitMillis }
            val client = RemoteActorRef(local, server.identity.copy(scope = scope), counterKey, contract, clock)
            host = server
            ref = client
            connect(server, client)
            connect(client, server)
        } else {
            host = null
            ref = counter
        }
    }

    private fun connect(sender: LinkEndpoint, receiver: LinkEndpoint) {
        test.launch {
            try {
                for (frame in sender.outgoing) {
                    receiver.feed(frame.copyOfRange(0, 5))
                    receiver.feed(frame.copyOfRange(5, frame.size))
                }
            } finally {
                receiver.close()
            }
        }
    }

    fun close() {
        counter.release.complete(Unit)
        host?.close()
        (ref as? LinkEndpoint)?.close()
        graph.close()
    }
}
