package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Apples-to-apples empirical benchmark comparing legacy NDJSON + Base64 vs live `RFFI/1` binary
 * (raw JPEG frames + `RKSTRUCT` + `RSDLTA01` word-level deltas + `KIND_CREDIT`) over real `AF_UNIX`.
 */
class BinaryWireBenchmarkTest {
    private data class Stats(
        val count: Int,
        val p50Us: Double,
        val p95Us: Double,
        val meanUs: Double,
        val totalMs: Double,
        val rxBytes: Long,
        val txBytes: Long,
    ) {
        val bytesPerOp: Double get() = (rxBytes + txBytes).toDouble() / count
        val opsPerSec: Double get() = count / (totalMs / 1000.0)
    }

    private fun summarize(samplesNs: LongArray, totalNs: Long, rxBytes: Long, txBytes: Long): Stats {
        val sorted = samplesNs.sortedArray()
        val p50 = sorted[(sorted.size * 50 / 100).coerceAtMost(sorted.lastIndex)] / 1_000.0
        val p95 = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.lastIndex)] / 1_000.0
        val mean = samplesNs.average() / 1_000.0
        return Stats(samplesNs.size, p50, p95, mean, totalNs / 1_000_000.0, rxBytes, txBytes)
    }

    private fun buildSemanticsTree(nodeCount: Int, step: Int): List<SemanticsNodeFact> {
        val stepStr = step.toString().padStart(6, '0')
        return List(nodeCount) { idx ->
            SemanticsNodeFact(
                id = "node_${idx.toString().padStart(3, '0')}",
                parentId = if (idx == 0) null else "node_${((idx - 1) / 4).toString().padStart(3, '0')}",
                depth = if (idx == 0) 0 else 1 + (idx % 4),
                role = if (idx % 5 == 0) "button" else "text",
                text = if (idx == 17) "Counter-$stepStr" else "Static label for row $idx",
                left = 16f,
                top = (idx * 24).toFloat(),
                right = 360f,
                bottom = (idx * 24 + 22).toFloat(),
                clickable = idx % 5 == 0,
                recompositionCount = if (idx == 17) step else idx,
            )
        }
    }

    @Test
    fun benchmarkDevToolsNdjsonVsBinaryRffi1OverUnixDomainSocket(): Unit = runBlocking {
        val nodeCount = 120
        val jpegSize = 64 * 1024
        val jpegTemplates = Array(4) { k -> ByteArray(jpegSize) { i -> ((i * 31 + k * 17) and 0xFF).toByte() } }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stepCounter = AtomicInteger(0)
        val agent = DevToolsAgent(
            applicationId = "dev.reaktor.bench.devtools",
            displayName = "DevToolsBenchApp",
            policy = AgentPolicy(mode = DevToolsMode.DebugFull, writable = true),
            recordVitals = false,
        )
        agent.semanticsProvider = object : SemanticsProvider {
            override suspend fun capture(rootId: String, maxDepth: Int, maxNodes: Int): SemanticsSnapshot =
                SemanticsSnapshot(nodes = buildSemanticsTree(nodeCount, stepCounter.incrementAndGet()))
        }
        agent.start()

        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "rk-bench-")
        val sockPath = sockDir.resolve("dt.sock")
        val host = DevToolsHost(agent, UnixDomainAgentTransport(sockPath), scope).also { it.start() }

        try {
            withTimeout(5_000) { while (!Files.exists(sockPath)) delay(10) }
            delay(60)

            // ----- 1) Semantics RPC polling: Legacy NDJSON vs RFFI/1 (RKSTRUCT + RSDLTA01) -----
            val semWarmup = 40
            val semIters = 250

            val legacySem = runSemanticsBenchmark(sockPath, scope, binary = false, warmup = semWarmup, iters = semIters)
            val binarySem = runSemanticsBenchmark(sockPath, scope, binary = true, warmup = semWarmup, iters = semIters)

            // ----- 2) Live 64KB Screen + 120-node Semantics streaming: Legacy Base64 NDJSON vs RFFI/1 Raw Binary + RSDLTA01 -----
            val scrWarmup = 20
            val scrIters = 150

            val legacyScr = runScreenBenchmark(
                sockPath, agent, scope, binary = false, nodeCount = nodeCount,
                jpegTemplates = jpegTemplates, warmup = scrWarmup, iters = scrIters,
            )
            val binaryScr = runScreenBenchmark(
                sockPath, agent, scope, binary = true, nodeCount = nodeCount,
                jpegTemplates = jpegTemplates, warmup = scrWarmup, iters = scrIters,
            )

            println("=== BENCHMARK SLICE 1: DevTools Live Wire over Real AF_UNIX ===")
            println(
                "SEMANTICS_RPC (120 nodes, 1 changing label, $semIters iters):\n" +
                    "  LEGACY_NDJSON: p50=%.1f us  p95=%.1f us  mean=%.1f us  ops/s=%.0f  bytes/op=%.0f (rx=%d tx=%d)\n"
                        .format(legacySem.first.p50Us, legacySem.first.p95Us, legacySem.first.meanUs, legacySem.first.opsPerSec, legacySem.first.bytesPerOp, legacySem.first.rxBytes, legacySem.first.txBytes) +
                    "  BINARY_RFFI1:  p50=%.1f us  p95=%.1f us  mean=%.1f us  ops/s=%.0f  bytes/op=%.0f (rx=%d tx=%d)  rsDeltaHits=%d\n"
                        .format(binarySem.first.p50Us, binarySem.first.p95Us, binarySem.first.meanUs, binarySem.first.opsPerSec, binarySem.first.bytesPerOp, binarySem.first.rxBytes, binarySem.first.txBytes, binarySem.second) +
                    "  IMPROVEMENT:   p50=%.2fx faster  mean=%.2fx faster  wire=%.2fx smaller (%.1f%% reduction)"
                        .format(
                            legacySem.first.p50Us / binarySem.first.p50Us,
                            legacySem.first.meanUs / binarySem.first.meanUs,
                            legacySem.first.bytesPerOp / binarySem.first.bytesPerOp,
                            (1.0 - binarySem.first.bytesPerOp / legacySem.first.bytesPerOp) * 100.0,
                        ),
            )
            println(
                "SCREEN_STREAM (64KB JPEG + 120-node companion semantics, $scrIters frames):\n" +
                    "  LEGACY_NDJSON_B64: p50=%.1f us  p95=%.1f us  mean=%.1f us  fps=%.0f  bytes/frame=%.0f (rx=%d tx=%d)\n"
                        .format(legacyScr.first.p50Us, legacyScr.first.p95Us, legacyScr.first.meanUs, legacyScr.first.opsPerSec, legacyScr.first.bytesPerOp, legacyScr.first.rxBytes, legacyScr.first.txBytes) +
                    "  BINARY_RFFI1_RAW:  p50=%.1f us  p95=%.1f us  mean=%.1f us  fps=%.0f  bytes/frame=%.0f (rx=%d tx=%d)  rsDeltaHits=%d\n"
                        .format(binaryScr.first.p50Us, binaryScr.first.p95Us, binaryScr.first.meanUs, binaryScr.first.opsPerSec, binaryScr.first.bytesPerOp, binaryScr.first.rxBytes, binaryScr.first.txBytes, binaryScr.second) +
                    "  IMPROVEMENT:       p50=%.2fx faster  mean=%.2fx faster  wire=%.2fx smaller (%.1f%% reduction)"
                        .format(
                            legacyScr.first.p50Us / binaryScr.first.p50Us,
                            legacyScr.first.meanUs / binaryScr.first.meanUs,
                            legacyScr.first.bytesPerOp / binaryScr.first.bytesPerOp,
                            (1.0 - binaryScr.first.bytesPerOp / legacyScr.first.bytesPerOp) * 100.0,
                        ),
            )

            assertTrue(binarySem.second >= semIters - 2, "Expected RSDLTA01 delta hits on semantics RPCs")
            assertTrue(binarySem.first.bytesPerOp < legacySem.first.bytesPerOp * 0.25, "Expected >75% semantics wire reduction")
            assertTrue(binaryScr.second >= scrIters - 2, "Expected RSDLTA01 delta hits on screen semantics")
            assertTrue(binaryScr.first.bytesPerOp < legacyScr.first.bytesPerOp * 0.65, "Expected >35% screen stream wire reduction")
        } finally {
            host.stop()
            agent.stop()
            scope.cancel()
            runCatching { Files.deleteIfExists(sockPath); Files.deleteIfExists(sockDir) }
        }
    }

    private suspend fun runSemanticsBenchmark(
        sockPath: Path,
        scope: CoroutineScope,
        binary: Boolean,
        warmup: Int,
        iters: Int,
    ): Pair<Stats, Long> {
        val rx = AtomicLong(0)
        val tx = AtomicLong(0)
        val att = AgentAttachment(scope, dial = {
            val raw = dialUnixDomain(sockPath)
            if (binary) {
                countingBinaryChannel(raw as BinaryPeerChannel, rx, tx)
            } else {
                countingLegacyChannel(raw, rx, tx)
            }
        })
        try {
            withTimeout(5_000) { att.attach() }
            assertEquals(if (binary) DevToolsProtocol.WireRffi1 else DevToolsProtocol.WireJsonV1, att.wireProtocol.value)
            repeat(warmup) { att.semantics() }
            rx.set(0)
            tx.set(0)
            val deltaBefore = att.rsDeltaHits.value
            val samples = LongArray(iters)
            val t0 = System.nanoTime()
            for (i in 0 until iters) {
                val s0 = System.nanoTime()
                val snap = att.semantics()
                samples[i] = System.nanoTime() - s0
                assertEquals(120, snap.nodes.size)
            }
            val totalNs = System.nanoTime() - t0
            return summarize(samples, totalNs, rx.get(), tx.get()) to (att.rsDeltaHits.value - deltaBefore)
        } finally {
            att.detach()
        }
    }

    private suspend fun runScreenBenchmark(
        sockPath: Path,
        agent: DevToolsAgent,
        scope: CoroutineScope,
        binary: Boolean,
        nodeCount: Int,
        jpegTemplates: Array<ByteArray>,
        warmup: Int,
        iters: Int,
    ): Pair<Stats, Long> {
        val rx = AtomicLong(0)
        val tx = AtomicLong(0)
        val att = AgentAttachment(scope, dial = {
            val raw = dialUnixDomain(sockPath)
            if (binary) {
                countingBinaryChannel(raw as BinaryPeerChannel, rx, tx)
            } else {
                countingLegacyChannel(raw, rx, tx)
            }
        })
        try {
            withTimeout(5_000) { att.attach() }
            val inbox = Channel<AgentFact.Screen>(capacity = Channel.UNLIMITED)
            val collector = scope.launch {
                att.facts.collect { (cap, fact) ->
                    if (cap == AgentCapability.Screen && fact is AgentFact.Screen) inbox.trySend(fact)
                }
            }
            att.subscribe(AgentCapability.Screen, sinceSequence = 0L, initialCredits = 16)
            delay(80)
            while (inbox.tryReceive().isSuccess) {
                // drain any prior buffered frames before benchmarking
            }

            var step = 100
            suspend fun emitAndReceive(): Long {
                val jpeg = jpegTemplates[step and 3]
                val nodes = buildSemanticsTree(nodeCount, step++)
                val t0 = System.nanoTime()
                agent.screen.emit { seq, nanos ->
                    AgentFact.Screen(
                        sequence = seq,
                        monotonicNanos = nanos,
                        widthPixels = 1080,
                        heightPixels = 2400,
                        imageWidth = 540,
                        imageHeight = 1200,
                        jpegBase64 = "",
                        density = 3.0f,
                        nodes = nodes,
                        jpegBytes = jpeg,
                    )
                }
                val fact = withTimeout(5_000) { inbox.receive() }
                val decodedJpeg = assertNotNull(fact.resolvedJpegBytes())
                val elapsed = System.nanoTime() - t0
                assertEquals(jpeg.size, decodedJpeg.size)
                return elapsed
            }

            repeat(warmup) { emitAndReceive() }
            rx.set(0)
            tx.set(0)
            val deltaBefore = att.rsDeltaHits.value
            val samples = LongArray(iters)
            val t0 = System.nanoTime()
            for (i in 0 until iters) {
                samples[i] = emitAndReceive()
            }
            val totalNs = System.nanoTime() - t0
            collector.cancel()
            return summarize(samples, totalNs, rx.get(), tx.get()) to (att.rsDeltaHits.value - deltaBefore)
        } finally {
            att.detach()
        }
    }

    private fun countingBinaryChannel(raw: BinaryPeerChannel, rx: AtomicLong, tx: AtomicLong): BinaryPeerChannel =
        object : BinaryPeerChannel {
            override val incoming: Flow<String> = raw.incoming.onEach { rx.addAndGet(it.length.toLong() + 1L) }
            override val incomingBinary: Flow<DevToolsRffiFrame> = raw.incomingBinary.onEach { frame ->
                rx.addAndGet(DevToolsRffi.HEADER_BYTES.toLong() + frame.payload.size)
            }
            override val incomingWire: Flow<WireMessage> = raw.incomingWire.onEach { msg ->
                when (msg) {
                    is WireMessage.Text -> rx.addAndGet(msg.text.encodeToByteArray().size.toLong() + 1L)
                    is WireMessage.Binary -> rx.addAndGet(DevToolsRffi.HEADER_BYTES.toLong() + msg.frame.payload.size)
                }
            }

            override suspend fun send(message: String) {
                tx.addAndGet(message.encodeToByteArray().size.toLong() + 1L)
                raw.send(message)
            }

            override suspend fun sendBinary(frame: DevToolsRffiFrame) {
                tx.addAndGet(DevToolsRffi.HEADER_BYTES.toLong() + frame.payload.size)
                raw.sendBinary(frame)
            }

            override suspend fun close() = raw.close()
        }

    private fun countingLegacyChannel(raw: PeerChannel, rx: AtomicLong, tx: AtomicLong): PeerChannel =
        object : PeerChannel {
            override val incoming: Flow<String> = raw.incoming.onEach { rx.addAndGet(it.encodeToByteArray().size.toLong() + 1L) }
            override suspend fun send(message: String) {
                tx.addAndGet(message.encodeToByteArray().size.toLong() + 1L)
                raw.send(message)
            }
            override suspend fun close() = raw.close()
        }
}
