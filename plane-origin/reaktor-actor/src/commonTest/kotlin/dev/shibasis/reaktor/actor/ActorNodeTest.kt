package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.autoWire
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private sealed interface EscalationMsg {
    data object Boom : EscalationMsg
    data class Ping(val reply: Reply<String>) : EscalationMsg
}

private sealed interface TimeoutMsg {
    data object Block : TimeoutMsg
    data class Query(val label: String, val reply: Reply<String>) : TimeoutMsg
}

private sealed interface SaveMsg {
    data object Slow : SaveMsg
    data class Step(val id: Int) : SaveMsg
    data class Done(val reply: Reply<List<String>>) : SaveMsg
}

private sealed interface RestartMsg {
    data object Tick : RestartMsg
    data object Fail : RestartMsg
    data class Ping(val reply: Reply<Int>) : RestartMsg
}

private sealed interface TimerMsg {
    data class Arm(val value: String) : TimerMsg
    data class Fire(val value: String) : TimerMsg
}

private sealed interface WatchMsg {
    data object Fail : WatchMsg
    data class Ping(val reply: Reply<String>) : WatchMsg
}

private sealed interface CycleMsg {
    data class Compute(val x: Int, val reply: Reply<Int>) : CycleMsg
    data class Computed(val value: Int, val reply: Reply<Int>) : CycleMsg
}

private val CycleKeyA = actorKey<CycleMsg>("cycle-a")
private val CycleKeyB = actorKey<CycleMsg>("cycle-b")

private class CycleActorA(g: Graph) : ActorNode<CycleMsg>(g, CycleKeyA) {
    val peer: ConsumerPort<CycleActorB> by consumes(CycleKeyB)
    override suspend fun receive(message: CycleMsg) {
        when (message) {
            is CycleMsg.Compute -> pipeTo(
                block = { message.x * 2 },
                toMessage = { res -> CycleMsg.Computed(res.getOrThrow(), message.reply) },
            )
            is CycleMsg.Computed -> message.reply.complete(message.value)
        }
    }
}

private class CycleActorB(g: Graph) : ActorNode<CycleMsg>(g, CycleKeyB) {
    val peer: ConsumerPort<CycleActorA> by consumes(CycleKeyA)
    override suspend fun receive(message: CycleMsg) = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class ActorNodeTest {

    private fun testGraph(
        parent: Graph? = null,
        dispatcher: TestDispatcher,
    ): Graph {
        Reaktor.web()
        return Graph(parentGraph = parent, dispatcher = dispatcher)
    }

    private fun legacyStableActorUuid(name: String): Uuid {
        var first = -3750763034362895579L
        var second = 1099511628211L
        val input = "reaktor.actor:$name"
        input.forEach { char ->
            val code = char.code.toLong()
            first = (first xor code) * 1099511628211L
            second = (second xor (code + -7046029254386353131L)) * -4417276706812531889L
        }
        val raw = first.toULong().toString(16).padStart(16, '0') +
            second.toULong().toString(16).padStart(16, '0')
        val chars = raw.toCharArray()
        chars[12] = '5'
        chars[16] = "89ab"[chars[16].digitToInt(16) and 3]
        val hex = chars.concatToString()
        return Uuid.parse(
            "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
        )
    }

    @Test
    fun stableActorUuidMatchesLegacyImplementationAndNamespacesIsolateKeys() {
        val existingNames = listOf(
            "chat/outbox",
            "chat/read-receipts",
            "security/device",
            "workbench.command-queue",
            "workbench.shell",
            "message-router",
            "test.counter",
            "taskgraph/g1/t1",
            "",
            "unicode-\u03B1\u03B2\u03B3",
        )
        for (name in existingNames) {
            val key = actorKey<String>(name)
            assertEquals(legacyStableActorUuid(name), key.nodeId, "UUID drifted for '$name'")
            assertEquals(name, key.qualifiedName)
            assertTrue(key.storeName.startsWith("actors/"))
        }

        val chatOutbox = actorKey<String>("outbox", namespace = "chat")
        val syncOutbox = actorKey<String>("outbox", namespace = "sync")
        assertNotEquals(chatOutbox.nodeId, syncOutbox.nodeId)
        assertNotEquals(chatOutbox.storeName, syncOutbox.storeName)
        assertEquals("chat/outbox", chatOutbox.qualifiedName)
    }

    @Test
    fun escalationWalksParentGraphAndClosesMailboxOnRootEscalation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = testGraph(dispatcher = dispatcher)
        val child = testGraph(parent = root, dispatcher = dispatcher)
        val parentSawFailure = mutableListOf<String>()
        root.actorSupervisorStrategy = ActorSupervisorStrategy { actor, _, _ ->
            parentSawFailure += actor.key.name
            ActorDirective.Escalate
        }

        val key = actorKey<EscalationMsg>("escalating")
        val actor = child.provides(key) { g ->
            object : ActorNode<EscalationMsg>(g, key, MailboxPolicy(capacity = 2)) {
                override suspend fun receive(message: EscalationMsg) {
                    when (message) {
                        EscalationMsg.Boom -> error("fatal turn")
                        is EscalationMsg.Ping -> message.reply.complete("pong")
                    }
                }

                override suspend fun onFailure(message: EscalationMsg, error: Throwable): ActorDirective =
                    ActorDirective.Escalate
            }
        }

        try {
            actor.send(EscalationMsg.Boom)
            val pendingResult = async {
                runCatching { actor.ask<String>(timeout = 5.seconds) { EscalationMsg.Ping(it) } }
            }
            advanceUntilIdle()

            assertEquals(listOf("escalating"), parentSawFailure)
            assertTrue(actor.status.value is ActorStatus.Failed)
            assertTrue(pendingResult.await().exceptionOrNull() is ActorStoppedException)
            assertFailsWith<ActorStoppedException> { actor.send(EscalationMsg.Boom) }
            assertFailsWith<ActorStoppedException> {
                actor.ask<String>(timeout = 1.seconds) { EscalationMsg.Ping(it) }
            }
            assertFalse(actor.trySend(EscalationMsg.Boom))
        } finally {
            child.close()
            root.close()
        }
    }

    @Test
    fun askTimeoutCoversEnqueueIsNotCancellationAndDropsExpiredWork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        val gate = CompletableDeferred<Unit>()
        val handledLabels = mutableListOf<String>()

        val key = actorKey<TimeoutMsg>("timeout-actor")
        val actor = graph.provides(key) { g ->
            object : ActorNode<TimeoutMsg>(g, key, MailboxPolicy(capacity = 1)) {
                override suspend fun receive(message: TimeoutMsg) {
                    when (message) {
                        TimeoutMsg.Block -> gate.await()
                        is TimeoutMsg.Query -> {
                            handledLabels += message.label
                            message.reply.complete("ok:${message.label}")
                        }
                    }
                }
            }
        }

        try {
            actor.send(TimeoutMsg.Block)
            advanceUntilIdle()

            val replyTimeoutJob = async {
                val caught: Throwable = assertFailsWith<AskTimeoutException> {
                    actor.ask<String>(timeout = 100.milliseconds) { TimeoutMsg.Query("expired-reply", it) }
                }
                assertFalse(caught is CancellationException)
                assertEquals(AskTimeoutStage.Reply, (caught as AskTimeoutException).stage)
            }

            val enqueueTimeoutJob = async {
                delay(10.milliseconds)
                val caught: Throwable = assertFailsWith<AskTimeoutException> {
                    actor.ask<String>(timeout = 50.milliseconds) { TimeoutMsg.Query("expired-enqueue", it) }
                }
                assertFalse(caught is CancellationException)
                assertEquals(AskTimeoutStage.Enqueue, (caught as AskTimeoutException).stage)
            }

            advanceTimeBy(150.milliseconds)
            advanceUntilIdle()
            replyTimeoutJob.await()
            enqueueTimeoutJob.await()

            gate.complete(Unit)
            val fresh = actor.ask<String>(timeout = 1.seconds) { TimeoutMsg.Query("fresh", it) }
            assertEquals("ok:fresh", fresh)
            assertEquals(listOf("fresh"), handledLabels)
            assertEquals(2L, actor.metrics.asksTimedOut)
            assertEquals(1L, actor.metrics.asksExpiredDropped)
        } finally {
            graph.close()
        }
    }

    @Test
    fun savingLetsInFlightTurnFinishKeepsQueuedMessagesAndSerializesRestore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        val turnStarted = CompletableDeferred<Unit>()
        val releaseTurn = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val key = actorKey<SaveMsg>("save-safe")
        val actor = graph.provides(key) { g ->
            object : ActorNode<SaveMsg>(g, key) {
                override suspend fun preStart() {
                    events += "preStart"
                }

                override suspend fun postStop() {
                    delay(20.milliseconds)
                    events += "postStop"
                }

                override suspend fun receive(message: SaveMsg) {
                    when (message) {
                        SaveMsg.Slow -> {
                            events += "slow:start"
                            turnStarted.complete(Unit)
                            releaseTurn.await()
                            events += "slow:end"
                        }
                        is SaveMsg.Step -> events += "step:${message.id}"
                        is SaveMsg.Done -> message.reply.complete(events.toList())
                    }
                }
            }
        }

        try {
            actor.send(SaveMsg.Slow)
            actor.send(SaveMsg.Step(1))
            advanceUntilIdle()
            turnStarted.await()

            actor.transition(Lifecycle.Saving)
            actor.send(SaveMsg.Step(2))

            actor.transition(Lifecycle.Restoring)
            actor.transition(Lifecycle.Attaching)

            releaseTurn.complete(Unit)
            advanceUntilIdle()

            val recorded = actor.ask<List<String>>(timeout = 1.seconds) { SaveMsg.Done(it) }
            assertEquals(
                listOf("preStart", "slow:start", "slow:end", "postStop", "preStart", "step:1", "step:2"),
                recorded,
            )
        } finally {
            graph.close()
        }
    }

    @Test
    fun restartCancelsOldTimersResetsStateAndEscalatesAfterMaxRestarts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        var ticks = 0
        var resets = 0

        val key = actorKey<RestartMsg>("restarting-mailbox")
        val actor = graph.provides(key) { g ->
            object : ActorNode<RestartMsg>(
                graph = g,
                key = key,
                restartPolicy = ActorRestartPolicy(
                    maxRestarts = 3,
                    within = 60.seconds,
                    initialBackoff = 10.milliseconds,
                    maxBackoff = 100.milliseconds,
                ),
            ) {
                var dirtyState = 0

                override suspend fun preStart() {
                    every(1.seconds) { RestartMsg.Tick }
                }

                override suspend fun resetState() {
                    dirtyState = 0
                    resets += 1
                }

                override suspend fun receive(message: RestartMsg) {
                    when (message) {
                        RestartMsg.Tick -> ticks += 1
                        RestartMsg.Fail -> {
                            dirtyState = 99
                            error("boom")
                        }
                        is RestartMsg.Ping -> message.reply.complete(dirtyState)
                    }
                }

                override suspend fun onFailure(message: RestartMsg, error: Throwable): ActorDirective =
                    ActorDirective.Restart
            }
        }

        try {
            runCurrent()
            repeat(3) { actor.send(RestartMsg.Fail) }
            advanceTimeBy(500.milliseconds)
            runCurrent()

            assertEquals(0, actor.ask<Int>(timeout = 1.seconds) { RestartMsg.Ping(it) })
            assertEquals(3, resets)
            assertEquals(3L, actor.metrics.restarts)
            assertEquals(1, actor.metrics.activeTimers)

            ticks = 0
            advanceTimeBy(1_050.milliseconds)
            runCurrent()
            assertEquals(1, ticks, "Only one ticker may fire after 3 restarts (F6 fixed)")

            actor.send(RestartMsg.Fail)
            runCurrent()
            assertTrue(actor.status.value is ActorStatus.Failed)
            assertEquals(0, actor.metrics.activeTimers)
        } finally {
            graph.close()
        }
    }

    @Test
    fun keyedTimersReplacePriorTimerAndStopWhilePaused() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        val fired = mutableListOf<String>()

        val key = actorKey<TimerMsg>("keyed-timer")
        val actor = graph.provides(key) { g ->
            object : ActorNode<TimerMsg>(g, key) {
                override suspend fun receive(message: TimerMsg) {
                    when (message) {
                        is TimerMsg.Arm -> startTimer("debounce", 100.milliseconds, TimerMsg.Fire(message.value))
                        is TimerMsg.Fire -> fired += message.value
                    }
                }
            }
        }

        try {
            actor.send(TimerMsg.Arm("first"))
            advanceTimeBy(50.milliseconds)
            actor.send(TimerMsg.Arm("second"))
            advanceTimeBy(120.milliseconds)
            advanceUntilIdle()
            assertEquals(listOf("second"), fired)

            actor.send(TimerMsg.Arm("paused"))
            runCurrent()
            actor.transition(Lifecycle.Saving)
            advanceTimeBy(200.milliseconds)
            runCurrent()
            assertEquals(listOf("second"), fired)
        } finally {
            graph.close()
        }
    }

    @Test
    fun deathWatchDeliversSignalWithPriorityAndOneForAllRestartsSiblings() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        graph.actorSupervisionScope = ActorSupervisionScope.OneForAll
        graph.actorSupervisorStrategy = ActorSupervisorStrategy { _, _, _ -> ActorDirective.Restart }

        val terminatedEvents = mutableListOf<Pair<ActorAddress, ActorTerminationReason>>()
        var siblingRestarts = 0

        val workerAKey = actorKey<WatchMsg>("worker-a")
        val workerBKey = actorKey<WatchMsg>("worker-b")
        val watcherKey = actorKey<WatchMsg>("watcher")

        val workerA = graph.provides(workerAKey) { g ->
            object : ActorNode<WatchMsg>(g, workerAKey, restartPolicy = ActorRestartPolicy.Immediate) {
                override suspend fun receive(message: WatchMsg) {
                    when (message) {
                        WatchMsg.Fail -> error("worker-a crash")
                        is WatchMsg.Ping -> message.reply.complete("a")
                    }
                }
            }
        }

        val workerB = graph.provides(workerBKey) { g ->
            object : ActorNode<WatchMsg>(g, workerBKey, restartPolicy = ActorRestartPolicy.Immediate) {
                override suspend fun resetState() {
                    siblingRestarts += 1
                }

                override suspend fun receive(message: WatchMsg) {
                    if (message is WatchMsg.Ping) message.reply.complete("b")
                }
            }
        }

        val watcher = graph.provides(watcherKey) { g ->
            object : ActorNode<WatchMsg>(g, watcherKey, restartPolicy = ActorRestartPolicy.Immediate) {
                override suspend fun preStart() {
                    watch(workerA)
                }

                override suspend fun onTerminated(actor: ActorAddress, reason: ActorTerminationReason) {
                    terminatedEvents += actor to reason
                }

                override suspend fun receive(message: WatchMsg) {
                    if (message is WatchMsg.Ping) message.reply.complete("w")
                }
            }
        }

        try {
            advanceUntilIdle()
            workerA.send(WatchMsg.Fail)
            advanceUntilIdle()
            assertEquals(1, siblingRestarts, "OneForAll must restart sibling workerB")
            assertEquals("b", workerB.ask<String>(timeout = 1.seconds) { WatchMsg.Ping(it) })

            workerA.close()
            advanceUntilIdle()
            assertEquals("w", watcher.ask<String>(timeout = 1.seconds) { WatchMsg.Ping(it) })
            assertEquals(1, terminatedEvents.size)
            assertEquals(workerA.address, terminatedEvents.single().first)
            assertTrue(terminatedEvents.single().second is ActorTerminationReason.Closed)
        } finally {
            graph.close()
        }
    }

    @Test
    fun cancellationNeverInvokesOnFailureSupervision() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)
        var onFailureCalls = 0
        val started = CompletableDeferred<Unit>()

        val key = actorKey<TimeoutMsg>("cancel-safe")
        val actor = graph.provides(key) { g ->
            object : ActorNode<TimeoutMsg>(g, key) {
                override suspend fun receive(message: TimeoutMsg) {
                    if (message == TimeoutMsg.Block) {
                        started.complete(Unit)
                        delay(10.seconds)
                    }
                }

                override suspend fun onFailure(message: TimeoutMsg, error: Throwable): ActorDirective {
                    onFailureCalls += 1
                    return ActorDirective.Restart
                }
            }
        }

        try {
            actor.send(TimeoutMsg.Block)
            runCurrent()
            started.await()
            actor.close()
            runCurrent()
            assertEquals(0, onFailureCalls, "CancellationException must never invoke onFailure")
        } finally {
            graph.close()
        }
    }

    @Test
    fun pipeToDeliversResultAndStaticCycleDetectorFindsAskCycles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val graph = testGraph(dispatcher = dispatcher)

        try {
            val a = graph.provides(CycleKeyA, ::CycleActorA)
            val b = graph.provides(CycleKeyB, ::CycleActorB)
            graph.autoWire()

            val doubled = a.ask<Int>(timeout = 1.seconds) { CycleMsg.Compute(21, it) }
            assertEquals(42, doubled)
            assertTrue(a.metrics.turnsCompleted >= 2L)
            assertEquals(CycleKeyA.name, a.shapeAttributes["actorKey"])
            assertEquals("64", a.shapeAttributes["mailboxCapacity"])

            val cycles = graph.findActorPortCycles()
            assertEquals(1, cycles.size)
            assertEquals(setOf(a.address, b.address), cycles.single().toSet())
        } finally {
            graph.close()
        }
    }
}
