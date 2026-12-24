package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.io.network.HttpObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Phase0RuntimeFixesTest {

    @Test
    fun crashContextSortsChronologicallyAcrossStreamsByMonotonicNanos() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val agent = DevToolsAgent("dev.reaktor.test", "CrashOrder", recordVitals = false)
        agent.logs.start(scope)
        agent.traffic.start(scope)
        agent.portEvents.start(scope)
        try {
            // Emit many logs first so logs sequence >> traffic sequence, then interleave by monotonicNanos
            for (i in 1..10) {
                agent.logs.emit { seq, _ ->
                    AgentFact.Log(seq, monotonicNanos = i * 100L, level = LogLevel.Info, subsystem = "s", message = "log-$i")
                }
            }
            // Traffic fact has sequence=1 (smaller than log seq=10) but occurred AFTER log-10!
            agent.traffic.emit { seq, _ ->
                AgentFact.Traffic(
                    sequence = seq,
                    monotonicNanos = 5_000L,
                    correlationId = "c1",
                    operation = "/late",
                    transport = "HTTP",
                    method = "GET",
                    url = "https://example.test/late",
                    requestBytes = 0,
                    responseBytes = 10,
                    statusCode = 200,
                    durationMillis = 5,
                )
            }
            // Port event has sequence=1 but occurred between log-5 (500ns) and log-6 (600ns)!
            agent.portEvents.emit { seq, _ ->
                AgentFact.Port(seq, monotonicNanos = 550L, kind = PortEventKind.Invoked, portKey = "mid", portType = "Fn")
            }

            val ctx = agent.crashContext(limit = 20)
            val portIdx = ctx.indexOfFirst { it.contains("port Invoked mid:Fn") }
            val log5Idx = ctx.indexOfFirst { it.contains("log-5") }
            val log6Idx = ctx.indexOfFirst { it.contains("log-6") }
            val trafficIdx = ctx.indexOfFirst { it.contains("/late") }
            assertTrue(log5Idx in 0 until portIdx, "port event at 550ns must come after log-5 at 500ns: $ctx")
            assertTrue(portIdx < log6Idx, "port event at 550ns must come before log-6 at 600ns: $ctx")
            assertEquals(ctx.lastIndex, trafficIdx, "traffic at 5000ns must be last despite sequence=1: $ctx")
        } finally {
            agent.stop()
            scope.cancel()
        }
    }

    @Test
    fun subscribeDeliverBacklogAndLiveWithoutGapsOrDuplicates() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = DevToolsAgent("dev.reaktor.test", "SubRace", recordVitals = false)
        agent.start()
        val host = DevToolsHost(agent, TcpAgentTransport(47_941), scope)
        host.start()
        delay(200)
        val attachment = AgentAttachment("127.0.0.1", 47_941, scope)
        try {
            // Pre-populate backlog
            for (i in 1..20) agent.log.info("race", "msg-$i")
            delay(100)

            val received = mutableListOf<Long>()
            val collector = launch {
                attachment.facts.collect { (capability, fact) ->
                    if (capability == AgentCapability.Logs) {
                        received += fact.sequence
                    }
                }
            }
            attachment.attach()
            // Concurrent live emitter racing the subscribe handshake
            val producer = launch {
                for (i in 21..80) {
                    agent.log.info("race", "msg-$i")
                    if (i % 5 == 0) delay(2)
                }
            }
            attachment.subscribe(AgentCapability.Logs, sinceSequence = 0)
            producer.join()
            withTimeout(5_000) {
                while (received.size < 80) delay(20)
            }
            collector.cancel()
            assertEquals((1L..80L).toList(), received, "Expected contiguous 1..80 with zero gaps and zero duplicates")
        } finally {
            attachment.detach()
            host.stop()
            agent.stop()
            scope.cancel()
        }
    }

    @Test
    fun peerServiceClientCleansPendingMapOnCancellationAndTimeout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val incomingFlow = MutableSharedFlow<String>()
        val silentChannel = object : PeerChannel {
            override val incoming: Flow<String> = incomingFlow
            override suspend fun send(message: String) = Unit
            override suspend fun close() = Unit
        }
        val client = PeerServiceClient(silentChannel, scope)
        val reader = client.start()
        val service = DevToolsService()
        try {
            val result = withTimeoutOrNull(100) {
                client.call(service.describe, DescribeRequest())
            }
            assertEquals(null, result, "Timed out call should return null")
            assertEquals(0, client.pendingCount(), "Pending map must be empty after caller timeout/cancellation")
        } finally {
            reader.cancel()
            scope.cancel()
        }
    }

    @Test
    fun filterSemanticsTreeHonorsRootIdAndMaxDepth() {
        val nodes = listOf(
            SemanticsNodeFact(id = "root", parentId = null, depth = 0, text = "root"),
            SemanticsNodeFact(id = "a", parentId = "root", depth = 1, text = "a"),
            SemanticsNodeFact(id = "a1", parentId = "a", depth = 2, text = "a1"),
            SemanticsNodeFact(id = "a1x", parentId = "a1", depth = 3, text = "a1x"),
            SemanticsNodeFact(id = "b", parentId = "root", depth = 1, text = "b"),
        )
        val subtree = filterSemanticsTree(nodes, rootId = "a", maxDepth = 1)
        assertEquals(listOf("a", "a1"), subtree.nodes.map { it.id })
        assertEquals(listOf(0, 1), subtree.nodes.map { it.depth })
        assertTrue(subtree.truncated, "a1x exceeded maxDepth=1 so truncated must be true")

        val full = filterSemanticsTree(nodes, rootId = "b", maxDepth = 10)
        assertEquals(listOf("b"), full.nodes.map { it.id })
        assertFalse(full.truncated)
    }

    @Test
    fun httpObservationCaptureBodiesDefaultsOffForDevToolsHttpTap() {
        val agent = DevToolsAgent("dev.reaktor.test", "HttpNoBodyClone", recordVitals = false)
        val undo = agent.instrumentHttp()
        try {
            assertTrue(HttpObservation.active, "HttpObservation must be active when HttpTap is installed")
            assertFalse(HttpObservation.captureBodies, "DevTools HttpTap must NOT activate response body cloning by default")
        } finally {
            undo()
            agent.stop()
        }
    }

    @Test
    fun vitalsRecorderOnDemandStartsOnlyWhenSubscribed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val agent = DevToolsAgent("dev.reaktor.test", "OnDemandVitals", recordVitals = false)
        agent.frames.start(scope)
        agent.memory.start(scope)
        var frameStarts = 0
        var frameCancels = 0
        var memoryReads = 0
        val fakeFrames = object : FrameVitalsSource {
            override fun start(onFrame: (Long, Long) -> Unit): Cancellable {
                frameStarts++
                return Cancellable { frameCancels++ }
            }
        }
        val fakeMem = object : MemoryVitalsSource {
            override fun read(): MemoryReading {
                memoryReads++
                return MemoryReading(100, 1000, 50)
            }
        }
        val recorder = VitalsRecorder(
            agent = agent,
            frames = fakeFrames,
            memory = fakeMem,
            memoryIntervalMillis = 50,
            onDemand = true,
        )
        try {
            recorder.start(scope)
            delay(150)
            assertEquals(0, frameStarts, "On-demand vitals must not start Choreographer when subscribers == 0")
            assertEquals(0, memoryReads, "On-demand vitals must not poll memory when subscribers == 0")

            val frameSub = launch { agent.frames.facts.collect {} }
            val memSub = launch { agent.memory.facts.collect {} }
            withTimeout(2_000) {
                while (frameStarts == 0 || memoryReads == 0) delay(20)
            }
            assertEquals(1, frameStarts)
            assertTrue(memoryReads >= 1)

            frameSub.cancel()
            memSub.cancel()
            withTimeout(2_000) {
                while (frameCancels == 0) delay(20)
            }
            assertEquals(1, frameCancels, "Frame callback must be cancelled once last subscriber disconnects")
        } finally {
            recorder.stop()
            agent.stop()
            scope.cancel()
        }
    }
}
