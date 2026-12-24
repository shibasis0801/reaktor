package dev.shibasis.reaktor.ffi

import dev.shibasis.reaktor.ffi.protocol.RffiFrame
import dev.shibasis.reaktor.ffi.protocol.RffiFrameDecoder
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.ffi.tier3.NetRpcServer
import dev.shibasis.reaktor.ffi.tier3.RffiMultiplexedConnection
import dev.shibasis.reaktor.ffi.tier3.StreamRffiFrameChannel
import dev.shibasis.reaktor.ffi.tier3.UnixDomainRffiClient
import dev.shibasis.reaktor.ffi.tier3.UnixDomainRffiServer
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class DelayReq(val id: Int, val delayMs: Int)

@Serializable
private data class DelayResp(val id: Int, val echoed: Int)

private object DelayReqCodec : BinaryCodec<DelayReq> {
    override fun encode(value: DelayReq): ByteArray = ByteArray(8).also {
        RffiProtocol.putI32LE(it, 0, value.id)
        RffiProtocol.putI32LE(it, 4, value.delayMs)
    }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): DelayReq =
        DelayReq(RffiProtocol.getI32LE(bytes, offset), RffiProtocol.getI32LE(bytes, offset + 4))
}

private object DelayRespCodec : BinaryCodec<DelayResp> {
    override fun encode(value: DelayResp): ByteArray = ByteArray(8).also {
        RffiProtocol.putI32LE(it, 0, value.id)
        RffiProtocol.putI32LE(it, 4, value.echoed)
    }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): DelayResp =
        DelayResp(RffiProtocol.getI32LE(bytes, offset), RffiProtocol.getI32LE(bytes, offset + 4))
}

private open class MuxTestService : Service("rffi.mux.test") {
    override val wire: Wire get() = Wire.Binary
    open val delayed by binaryCall(DelayReqCodec, DelayRespCodec, effect = Effect.ReadOnly)
    open val addOne by binaryCall(DelayRespCodec, DelayRespCodec, effect = Effect.ReadOnly)
    open val failAlways by binaryCall(DelayReqCodec, DelayRespCodec, effect = Effect.ReadOnly)
}

private class MuxTestServerImpl : MuxTestService() {
    override val delayed = super.delayed.handleSync { req ->
        if (req.delayMs > 0) Thread.sleep(req.delayMs.toLong())
        DelayResp(req.id, req.id * 100 + req.delayMs)
    }
    override val addOne = super.addOne.handleSync { req ->
        DelayResp(req.id, req.echoed + 1)
    }
    override val failAlways = super.failAlways.handleSync { _ ->
        throw IllegalStateException("intentional server error")
    }
}

class RffiMultiplexedTransportTest {

    @Test
    fun frameEncoderAndIncrementalDecoderHandleSplitAndCoalescedChunks() {
        val f1 = RffiProtocol.encodeFrame(
            kind = RffiProtocol.KIND_ASK,
            flags = RffiProtocol.FLAG_NAMED_OP,
            correlationId = 7,
            opIdOrStatus = 1234,
            payload = RffiProtocol.encodeNamedPayload("host.state", "hello".encodeToByteArray()),
        )
        val f2 = RffiProtocol.encodeFrame(
            kind = RffiProtocol.KIND_EVENT,
            flags = RffiProtocol.FLAG_NONE,
            correlationId = 0,
            opIdOrStatus = 99,
            payload = byteArrayOf(1, 2, 3, 4),
        )
        val f3 = RffiProtocol.encodeFrame(
            kind = RffiProtocol.KIND_ANSWER,
            flags = RffiProtocol.FLAG_NONE,
            correlationId = 7,
            opIdOrStatus = RffiProtocol.OK,
            payload = RffiProtocol.EMPTY_BYTES,
        )

        val combined = f1 + f2 + f3
        // Feed 1 byte at a time to exercise every header/payload split boundary.
        val decoder = RffiFrameDecoder()
        val decoded = mutableListOf<RffiFrame>()
        for (i in combined.indices) {
            decoded += decoder.feed(combined, i, 1)
        }
        assertEquals(0, decoder.bufferedBytes)
        assertEquals(3, decoded.size)

        assertEquals(RffiProtocol.KIND_ASK, decoded[0].kind)
        assertTrue(decoded[0].isNamedOp)
        assertEquals(7, decoded[0].correlationId)
        val (opName, opBody) = decoded[0].decodeNamed()
        assertEquals("host.state", opName)
        assertEquals("hello", opBody.decodeToString())

        assertEquals(RffiProtocol.KIND_EVENT, decoded[1].kind)
        assertEquals(99, decoded[1].opIdOrStatus)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), decoded[1].payload)

        assertEquals(RffiProtocol.KIND_ANSWER, decoded[2].kind)
        assertEquals(7, decoded[2].correlationId)
        assertEquals(0, decoded[2].payload.size)

        // Coalesced single-chunk decode fast path.
        val coalesced = RffiFrameDecoder().feed(combined)
        assertEquals(decoded, coalesced)

        // Corrupt magic triggers ContractDrift.
        val corrupt = ByteArray(16) { 0x7F }
        assertFailsWith<ContractDrift> { RffiFrameDecoder().feed(corrupt) }
    }

    @Test
    fun unixDomainSocketMultiplexes24ConcurrentOutOfOrderCallsPushEventsAndStreams() {
        val dir = Files.createTempDirectory("rffi-uds-mux")
        val sockPath = dir.resolve("test.sock")
        val workerPool = Executors.newVirtualThreadPerTaskExecutor()
        val serverReady = CountDownLatch(1)
        val serverConnRef = CopyOnWriteArrayList<RffiMultiplexedConnection>()

        val udsServer = UnixDomainRffiServer(sockPath, ownerOnly = true)
        val acceptThread = Thread {
            serverReady.countDown()
            val ch = runCatching { udsServer.accept() }.getOrNull() ?: return@Thread
            val conn = RffiMultiplexedConnection(ch, name = "uds-srv") { frame, peer ->
                when (frame.kind) {
                    RffiProtocol.KIND_ASK -> workerPool.execute {
                        if (frame.isNamedOp) {
                            val (op, body) = frame.decodeNamed()
                            when (op) {
                                "echo.delay" -> {
                                    val reqId = RffiProtocol.getI32LE(body, 0)
                                    val delayMs = RffiProtocol.getI32LE(body, 4)
                                    if (delayMs > 0) Thread.sleep(delayMs.toLong())
                                    val resp = ByteArray(8).also {
                                        RffiProtocol.putI32LE(it, 0, reqId)
                                        RffiProtocol.putI32LE(it, 4, frame.correlationId)
                                    }
                                    peer.sendResponse(frame.correlationId, RffiProtocol.OK, resp)
                                }
                                "fail.reject" -> peer.sendResponse(frame.correlationId, RffiProtocol.ERR_REJECTED)
                                else -> peer.sendResponse(frame.correlationId, RffiProtocol.ERR_UNKNOWN_OP)
                            }
                        } else {
                            peer.sendResponse(frame.correlationId, RffiProtocol.OK, frame.payload)
                        }
                    }
                    RffiProtocol.KIND_OPEN -> workerPool.execute {
                        val (_, body) = frame.decodeNamed()
                        val count = RffiProtocol.getI32LE(body, 0)
                        for (i in 0 until count) {
                            peer.sendStreamItem(frame.correlationId, "chunk-$i".encodeToByteArray())
                        }
                        peer.sendStreamEnd(frame.correlationId, RffiProtocol.OK)
                    }
                }
            }
            serverConnRef.add(conn)
        }.apply { isDaemon = true; start() }

        try {
            assertTrue(serverReady.await(5, TimeUnit.SECONDS))
            val clientChannel = UnixDomainRffiClient.connect(sockPath)
            RffiMultiplexedConnection(clientChannel, name = "uds-cli").use { client ->
                assertTrue(client.ping())

                // Subscribe to server-pushed KIND_EVENT frames on the SAME multiplexed connection.
                val receivedEvents = CopyOnWriteArrayList<Pair<String, String>>()
                val eventLatch = CountDownLatch(3)
                val eventSub = client.onPushEvent { frame ->
                    if (frame.isNamedOp) {
                        val (topic, body) = frame.decodeNamed()
                        receivedEvents.add(topic to body.decodeToString())
                        eventLatch.countDown()
                    }
                }

                // Launch 24 concurrent callers: request 0 sleeps 160ms, requests 1..23 complete immediately
                // out-of-order while request 0 is still in flight!
                val totalCalls = 24
                val fastCompletedBeforeSlow = AtomicInteger(0)
                val slowDone = AtomicBoolean(false)
                val pool = Executors.newFixedThreadPool(totalCalls)
                try {
                    val futures = (0 until totalCalls).map { idx ->
                        pool.submit<Pair<Int, Int>> {
                            val delayMs = if (idx == 0) 160 else 0
                            val req = ByteArray(8).also {
                                RffiProtocol.putI32LE(it, 0, idx)
                                RffiProtocol.putI32LE(it, 4, delayMs)
                            }
                            val resp = client.callNamed("echo.delay", req)
                            val echoedId = RffiProtocol.getI32LE(resp, 0)
                            if (idx == 0) {
                                slowDone.set(true)
                            } else if (!slowDone.get()) {
                                fastCompletedBeforeSlow.incrementAndGet()
                            }
                            idx to echoedId
                        }
                    }

                    // Push server-initiated events while requests are in flight.
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (serverConnRef.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
                    val srvConn = serverConnRef.first()
                    srvConn.sendNamedEvent("metrics.tick", "v1".encodeToByteArray())
                    srvConn.sendNamedEvent("metrics.tick", "v2".encodeToByteArray())
                    srvConn.sendNamedEvent("metrics.tick", "v3".encodeToByteArray())

                    // Open a stream concurrently on the SAME connection.
                    val streamReq = ByteArray(4).also { RffiProtocol.putI32LE(it, 0, 5) }
                    val streamChunks = client.openNamedStream("logs.tail", streamReq).use { sub ->
                        sub.readAll().map { it.decodeToString() }
                    }
                    assertEquals(listOf("chunk-0", "chunk-1", "chunk-2", "chunk-3", "chunk-4"), streamChunks)

                    // Also exercise coroutine Flow streaming on the SAME connection.
                    val flowChunks = runBlocking {
                        client.openStreamFlow(
                            opId = dev.shibasis.reaktor.service.contract.fnv1a32("logs.tail").toInt(),
                            payload = RffiProtocol.encodeNamedPayload("logs.tail", streamReq),
                            flags = RffiProtocol.FLAG_NAMED_OP,
                        ).toList().map { it.decodeToString() }
                    }
                    assertEquals(listOf("chunk-0", "chunk-1", "chunk-2", "chunk-3", "chunk-4"), flowChunks)

                    for (f in futures) {
                        val (expected, actual) = f.get(10, TimeUnit.SECONDS)
                        assertEquals(expected, actual, "Correlation routing mismatch")
                    }
                    assertTrue(
                        fastCompletedBeforeSlow.get() >= 10,
                        "Expected fast calls to overtake slow call (out-of-order multiplexing), got ${fastCompletedBeforeSlow.get()}",
                    )
                } finally {
                    pool.shutdownNow()
                }

                assertTrue(eventLatch.await(5, TimeUnit.SECONDS))
                assertEquals(
                    listOf("metrics.tick" to "v1", "metrics.tick" to "v2", "metrics.tick" to "v3"),
                    receivedEvents.toList(),
                )
                eventSub.close()

                // Verify typed error propagation.
                val rejected = assertFailsWith<Rejected> { client.callNamed("fail.reject") }
                assertEquals(400, rejected.status)
                val unknown = assertFailsWith<Rejected> { client.callNamed("no.such.op") }
                assertEquals(404, unknown.status)
                assertEquals(0, client.inFlightCount)
            }
        } finally {
            serverConnRef.forEach { runCatching { it.close() } }
            udsServer.close()
            workerPool.shutdownNow()
            acceptThread.join(1_000)
            assertFalse(Files.exists(sockPath), "Unix domain socket file must be unlinked on close")
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    @Test
    fun netRpcServerAndLinkWorkConcurrentlyOverUnixDomainSocketWithPipeliningAndEvents() = runBlocking {
        val dir = Files.createTempDirectory("rffi-netrpc-uds")
        val sockPath = dir.resolve("service.sock")
        val impl = MuxTestServerImpl()
        val server = NetRpcServer.unix(impl, sockPath).start()
        try {
            NetRpcLink.overUnixSocket(sockPath).use { link ->
                val svc = MuxTestService() over link

                // 20 concurrent suspending calls over ONE UDS connection with out-of-order completion.
                val results = coroutineScope {
                    (0 until 20).map { i ->
                        async {
                            val delay = if (i % 5 == 0) 80 else 0
                            i to svc.delayed(DelayReq(i, delay))
                        }
                    }.awaitAll()
                }
                for ((i, resp) in results) {
                    val delay = if (i % 5 == 0) 80 else 0
                    assertEquals(DelayResp(i, i * 100 + delay), resp)
                }

                // 1-RTT causal promise pipelining: delayed(3, 0) -> addOne -> addOne!
                val seed = DelayReqCodec.encode(DelayReq(3, 0))
                val pipeOut = link.callPipelineRaw(
                    intArrayOf(svc.delayed.opId.toInt(), svc.addOne.opId.toInt(), svc.addOne.opId.toInt()),
                    seed,
                )
                assertEquals(DelayResp(3, 302), DelayRespCodec.decode(pipeOut))

                // Broken pipeline propagates deterministically without running downstream hop.
                val broken = assertFailsWith<Rejected> {
                    link.callPipelineRaw(intArrayOf(svc.failAlways.opId.toInt(), svc.addOne.opId.toInt()), seed)
                }
                assertEquals(400, broken.status)

                // Server broadcast push event reaches client over same multiplexed UDS.
                val gotEvent = CountDownLatch(1)
                val seen = CopyOnWriteArrayList<String>()
                link.onPushEvent { frame ->
                    if (frame.opIdOrStatus == 77) {
                        seen.add(frame.payload.decodeToString())
                        gotEvent.countDown()
                    }
                }.use {
                    server.broadcastEvent(77, "uds-push-ok".encodeToByteArray())
                    assertTrue(gotEvent.await(5, TimeUnit.SECONDS))
                    assertEquals(listOf("uds-push-ok"), seen.toList())
                }
            }
        } finally {
            server.close()
            assertFalse(Files.exists(sockPath), "NetRpcServer.unix must remove socket file on close")
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    @Test
    fun drainRejectsNewWorkButDeliversOneTerminalPerAdmittedCallAndStream() {
        val requests = PipedInputStream(65536)
        val replies = PipedInputStream(65536)
        val toServer = PipedOutputStream(requests)
        val toClient = PipedOutputStream(replies)
        val accepted = CountDownLatch(2)
        val release = CountDownLatch(1)
        val server = RffiMultiplexedConnection(StreamRffiFrameChannel(requests, toClient)) { frame, peer ->
            accepted.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            if (frame.kind == RffiProtocol.KIND_ASK) {
                peer.sendResponse(frame.correlationId, payload = byteArrayOf(5))
                peer.sendResponse(frame.correlationId, payload = byteArrayOf(6))
            } else {
                peer.sendStreamItem(frame.correlationId, byteArrayOf(7))
                peer.sendStreamEnd(frame.correlationId)
            }
        }
        val client = RffiMultiplexedConnection(StreamRffiFrameChannel(replies, toServer))
        try {
            val call = client.callAsync(1)
            val stream = client.openStream(2)
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            assertFalse(server.drain(1))
            assertFalse(server.accepting)
            val late = client.callAsync(3).get(5, TimeUnit.SECONDS)
            assertEquals(RffiProtocol.ERR_CLOSED, late.opIdOrStatus)
            release.countDown()
            assertContentEquals(byteArrayOf(5), call.get(5, TimeUnit.SECONDS).payload)
            assertContentEquals(byteArrayOf(7), stream.next(5000))
            assertEquals(null, stream.next(5000))
            assertTrue(server.drain(5000))
            assertTrue(client.drain(5000))
            assertTrue(client.callAsync(4).isCompletedExceptionally)
            assertEquals(0, server.inFlightCount)
        } finally {
            release.countDown()
            client.close()
            server.close()
        }
    }

    @Test
    fun cancellationIsTerminalButDrainWaitsForTheExecutingHandler() {
        val requests = PipedInputStream(65536)
        val replies = PipedInputStream(65536)
        val toServer = PipedOutputStream(requests)
        val toClient = PipedOutputStream(replies)
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = RffiMultiplexedConnection(StreamRffiFrameChannel(requests, toClient)) { frame, peer ->
            if (frame.kind == RffiProtocol.KIND_CANCEL) {
                cancelled.countDown()
            } else {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                peer.sendResponse(frame.correlationId)
            }
        }
        val client = RffiMultiplexedConnection(StreamRffiFrameChannel(replies, toServer))
        try {
            val call = client.callAsync(1)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(call.cancel(false))
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertFalse(server.drain(1))
            release.countDown()
            assertTrue(server.drain(5000))
            assertTrue(call.isCancelled)
        } finally {
            release.countDown()
            client.close()
            server.close()
        }
    }

    @Test
    fun streamChannelMultiplexesOverInputOutputStreamsAndFailsInFlightOnClose() {
        val c2sIn = PipedInputStream(65_536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65_536)
        val s2cOut = PipedOutputStream(s2cIn)

        val blockRequestLatch = CountDownLatch(1)
        val serverConn = RffiMultiplexedConnection(
            StreamRffiFrameChannel(c2sIn, s2cOut),
            name = "pipe-srv",
        ) { frame, peer ->
            if (frame.kind == RffiProtocol.KIND_ASK) {
                if (frame.opIdOrStatus == 1) {
                    peer.sendResponse(frame.correlationId, RffiProtocol.OK, frame.payload.reversedArray())
                } else if (frame.opIdOrStatus == 2) {
                    // Intentionally hold open until connection closes.
                    blockRequestLatch.countDown()
                }
            }
        }

        val clientConn = RffiMultiplexedConnection(
            StreamRffiFrameChannel(s2cIn, c2sOut),
            name = "pipe-cli",
        )
        try {
            val echoed = clientConn.call(1, "reaktor".encodeToByteArray())
            assertEquals("rotkaer", echoed.decodeToString())

            // Start a call whose server handler never replies, then close client -> must fail promptly!
            val hanging = clientConn.callAsync(2, RffiProtocol.EMPTY_BYTES)
            assertTrue(blockRequestLatch.await(5, TimeUnit.SECONDS))
            clientConn.close()

            val failure = assertFailsWith<Throwable> { hanging.get(5, TimeUnit.SECONDS) }
            assertTrue(
                failure.cause is CallFailure || failure is CallFailure,
                "Expected CallFailure on close cleanup, got $failure",
            )
            assertEquals(0, clientConn.inFlightCount)
        } finally {
            clientConn.close()
            serverConn.close()
        }
    }
}
