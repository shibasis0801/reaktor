package dev.shibasis.reaktor.ffi

import dev.shibasis.reaktor.ffi.graph.NativeRuntimeKind
import dev.shibasis.reaktor.ffi.graph.PlaceLinkFactory
import dev.shibasis.reaktor.ffi.graph.RuntimePlace
import dev.shibasis.reaktor.ffi.graph.remoteRuntime
import dev.shibasis.reaktor.ffi.graph.serveFast
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.InProcessFfiLink
import dev.shibasis.reaktor.ffi.tier1.LocalBinaryRuntime
import dev.shibasis.reaktor.ffi.retirement.loadTestRuntime
import dev.shibasis.reaktor.ffi.tier2.ShmIpcLink
import dev.shibasis.reaktor.ffi.tier2.ShmIpcServiceDaemon
import dev.shibasis.reaktor.ffi.tier2.ShmRingRegion
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.ffi.tier3.NetRpcServer
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.autoWire
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Serializable
data class KvPutReq(val key: Long, val value: Long)

@Serializable
data class KvGetReq(val key: Long)

@Serializable
data class KvValResp(val value: Long)

private object KvPutCodec : BinaryCodec<KvPutReq> {
    override val schemaDigest: Long = 0x5253545200001001L
    override fun encode(value: KvPutReq): ByteArray = ByteArray(16).also {
        RffiProtocol.putI64LE(it, 0, value.key)
        RffiProtocol.putI64LE(it, 8, value.value)
    }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): KvPutReq =
        KvPutReq(RffiProtocol.getI64LE(bytes, offset), RffiProtocol.getI64LE(bytes, offset + 8))
}

private object KvGetCodec : BinaryCodec<KvGetReq> {
    override val schemaDigest: Long = 0x5253545200001002L
    override fun encode(value: KvGetReq): ByteArray = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, value.key) }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): KvGetReq =
        KvGetReq(RffiProtocol.getI64LE(bytes, offset))
}

private object KvValCodec : BinaryCodec<KvValResp> {
    override val schemaDigest: Long = 0x5253545200001003L
    override fun encode(value: KvValResp): ByteArray = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, value.value) }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): KvValResp =
        KvValResp(RffiProtocol.getI64LE(bytes, offset))
}

/**
 * Shared AgentMemoryService contract: consumer nodes NEVER change regardless of whether
 * this service runs in-memory Kotlin, in-process C++23, external Tier-2 SHM daemon, or Tier-3 TCP!
 */
private open class AgentMemoryService : Service("agent.memory") {
    override val wire: Wire get() = Wire.Binary
    open val put by binaryCall(KvPutCodec, KvValCodec, effect = Effect.LocalEphemeral)
    open val get by binaryCall(KvGetCodec, KvValCodec, effect = Effect.ReadOnly)
}

private class InMemoryAgentMemory : AgentMemoryService() {
    private val map = ConcurrentHashMap<Long, Long>()
    override val put = super.put.handleSync { req -> map[req.key] = req.value; KvValResp(req.value) }
    override val get = super.get.handleSync { req -> KvValResp(map[req.key] ?: -1L) }
}

private open class BinaryStructEchoService : Service("rffi.struct.echo") {
    override val wire: Wire get() = Wire.Binary
    open val echo by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
    open val reduce by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
}

/** Consumer graph node — completely agnostic to where AgentMemoryService runs! */
private class AgentPlannerNode(graph: Graph) : BasicNode(graph) {
    private val memory by consumes(AgentMemoryService())

    suspend fun rememberAndRecall(k: Long, v: Long): Long {
        val stored = memory.put(KvPutReq(k, v))
        assertEquals(v, stored.value)
        return memory.get(KvGetReq(k)).value
    }
}

class RffiEndToEndTest {
    private fun nativeLibPath(): Path? {
        val prop = (System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB"))?.takeIf { it.isNotBlank() } ?: return null
        val p = Path.of(prop)
        return if (Files.exists(p)) p else null
    }

    @Test
    fun transparentLocalitySwappingAcrossAllThreeTiersInReaktorGraph() = runTest {
        dev.shibasis.reaktor.graph.Reaktor.web()
        val shmName = "rffi_graph_swap_${System.nanoTime()}"
        val shmDaemon = ShmIpcServiceDaemon(ShmRingRegion.create(shmName, 256, 2 * 1024 * 1024), InMemoryAgentMemory()).apply { start() }
        val netServer = NetRpcServer(InMemoryAgentMemory(), port = 0).start()
        val localBin = LocalBinaryRuntime().apply {
            val store = ConcurrentHashMap<Long, Long>()
            val proto = AgentMemoryService()
            register(proto.put.opId.toInt()) { req, off, _, resp, rOff, _ ->
                val k = RffiProtocol.getI64LE(req, off)
                val v = RffiProtocol.getI64LE(req, off + 8)
                store[k] = v
                RffiProtocol.putI64LE(resp, rOff, v)
                8
            }
            register(proto.get.opId.toInt()) { req, off, _, resp, rOff, _ ->
                val k = RffiProtocol.getI64LE(req, off)
                RffiProtocol.putI64LE(resp, rOff, store[k] ?: -1L)
                8
            }
        }

        val openResources = mutableListOf<AutoCloseable>()
        val factory = PlaceLinkFactory { place, _ ->
            when (place) {
                is RuntimePlace.InProcess -> InProcessFfiLink(localBin)
                is RuntimePlace.LocalProcess -> ShmIpcLink(ShmRingRegion.attach(place.shmName)).also { openResources += it }
                is RuntimePlace.RemoteHost -> NetRpcLink(place.host, place.port).also { openResources += it }
            }
        }

        try {
            // Mode A: Same-Process Kotlin serveFast
            val gA = Graph(label = "mode-a")
            gA.serveFast(InMemoryAgentMemory())
            val plannerA = gA.Node { AgentPlannerNode(it) }
            gA.autoWire()
            assertEquals(1001L, plannerA.rememberAndRecall(1L, 1001L))
            gA.close()

            // Mode B: Tier-1 In-Process Binary FFI Runtime
            val gB = Graph(label = "mode-b")
            gB.remoteRuntime(RuntimePlace.InProcess(NativeRuntimeKind.Kotlin), AgentMemoryService(), factory)
            val plannerB = gB.Node { AgentPlannerNode(it) }
            gB.autoWire()
            assertEquals(2002L, plannerB.rememberAndRecall(2L, 2002L))
            gB.close()

            // Mode C: Tier-2 Same-Machine Zero-Copy SHM External Daemon
            val gC = Graph(label = "mode-c")
            gC.remoteRuntime(RuntimePlace.LocalProcess(shmName), AgentMemoryService(), factory)
            val plannerC = gC.Node { AgentPlannerNode(it) }
            gC.autoWire()
            assertEquals(3003L, plannerC.rememberAndRecall(3L, 3003L))
            gC.close()

            // Mode D: Tier-3 Remote Host Multiplexed Binary TCP
            val gD = Graph(label = "mode-d")
            gD.remoteRuntime(RuntimePlace.RemoteHost("127.0.0.1", netServer.boundPort), AgentMemoryService(), factory)
            val plannerD = gD.Node { AgentPlannerNode(it) }
            gD.autoWire()
            assertEquals(4004L, plannerD.rememberAndRecall(4L, 4004L))
            gD.close()
        } finally {
            openResources.forEach { runCatching { it.close() } }
            shmDaemon.close()
            netServer.close()
        }
    }

    @Test
    fun jvmToCpp23AcrossAllThreeTiersWhenNativeLibPresent() = runTest {
        val lib = nativeLibPath() ?: return@runTest

        loadTestRuntime(lib).use { panama ->
            // ---- TIER 1: JDK 25 Panama critical(true) <-> C++23 ----
            val link = InProcessFfiLink(
                runtime = panama,
                opIdMapper = { call -> if (call.name == "echo") 1 else 2 },
            )
            val svc = BinaryStructEchoService() over link
            val payload = ByteArray(32).also {
                RffiProtocol.putI64LE(it, 0, 11L)
                RffiProtocol.putI64LE(it, 8, 22L)
                RffiProtocol.putI64LE(it, 16, 33L)
                RffiProtocol.putI64LE(it, 24, 44L)
            }
            val block = RffiProtocol.wrapStructBlock(0x1BCDEF0123456789L, payload)
            assertEquals(RffiProtocol.OK, RffiProtocol.verifyStructBlock(block))

            // Rung F0 sync zero-coroutine call into C++23!
            val echoed = svc.echo.callSync(block)
            assertContentEquals(block, echoed)

            // Rung F0 DirectCallHandle raw bytes into C++23 op_struct_reduce (sum = 110)!
            val handle = link.directHandle(svc.reduce)
            assertNotNull(handle)
            val outBuf = ByteArray(128)
            val n = handle.invokeRaw(block, 0, block.size, outBuf, 0)
            assertEquals(72, n)
            assertEquals(RffiProtocol.OK, RffiProtocol.verifyStructBlock(outBuf, 0, n))
            assertEquals(110L, RffiProtocol.getI64LE(outBuf, 64))

            // Rung F1 fast suspending call into C++23!
            val reduced = svc.reduce(block)
            assertEquals(110L, RffiProtocol.getI64LE(reduced, 64))

            // ---- TIER 2: Zero-Copy JVM MemorySegment mmap <-> C++23 RffiShmRing ----
            val shmName = "rffi_jvm_cpp_${System.nanoTime()}"
            val nativeShm = panama.createNativeShm(shmName, 256, 4 * 1024 * 1024)
            val stopShm = AtomicBoolean(false)
            val cppWorker = Thread {
                while (!stopShm.get()) {
                    panama.serveNativeShmOnce(nativeShm, 1024, 2000)
                }
            }.apply { isDaemon = true; start() }

            try {
                ShmIpcLink(
                    region = ShmRingRegion.attach(shmName),
                    opIdMapper = { call -> if (call.name == "echo") 1 else 2 },
                ).use { shmLink ->
                    val shmSvc = BinaryStructEchoService() over shmLink
                    val shmEcho = shmSvc.echo(block)
                    assertContentEquals(block, shmEcho)
                    val shmRed = shmSvc.reduce(block)
                    assertEquals(110L, RffiProtocol.getI64LE(shmRed, 64))
                }
            } finally {
                stopShm.set(true)
                cppWorker.join(1000)
                panama.closeNativeShm(nativeShm, unlink = true)
            }

            // ---- TIER 3: JVM NetRpcLink <-> C++23 RffiNetTransport + 5-hop 1-RTT Promise Pipelining ----
            val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
            val (nativeSrv, boundPort) = panama.startNativeNetServer(authenticationKey = key)
            assertTrue(boundPort > 0)
            try {
                NetRpcLink.overAuthenticatedTcp("127.0.0.1", boundPort, key).use { netLink ->
                    val ops = intArrayOf(10, 11, 12, 13, 14)
                    // Sequential 5-hop reference
                    var cur = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, 42L) }
                    for (op in ops) cur = netLink.callRaw(op, cur)
                    val seqVal = RffiProtocol.getI64LE(cur, 0)

                    // 1-RTT Promise Pipelined 5-hop chain!
                    val seed = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, 42L) }
                    val pipeOut = netLink.callPipelineRaw(ops, seed)
                    val pipeVal = RffiProtocol.getI64LE(pipeOut, 0)
                    assertEquals(seqVal, pipeVal)
                }
            } finally {
                panama.stopNativeNetServer(nativeSrv)
            }

            // Also verify direct pinned off-heap Panama critical segment call
            Arena.ofConfined().use { local ->
                val reqSeg = local.allocate(block.size.toLong(), 8)
                val respSeg = local.allocate(128, 8)
                reqSeg.copyFrom(java.lang.foreign.MemorySegment.ofArray(block))
                val written = panama.callSyncCriticalSegment(2, reqSeg, block.size, respSeg, 128)
                assertEquals(72, written)
                assertEquals(110L, respSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 64))
            }
        }
    }
}
