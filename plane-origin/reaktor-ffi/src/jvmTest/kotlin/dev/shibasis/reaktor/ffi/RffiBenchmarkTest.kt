package dev.shibasis.reaktor.ffi

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.InProcessFfiLink
import dev.shibasis.reaktor.ffi.retirement.loadTestRuntime
import dev.shibasis.reaktor.ffi.tier2.ShmIpcLink
import dev.shibasis.reaktor.ffi.tier2.ShmRingRegion
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class BenchVec4(val a: Long, val b: Long, val c: Long, val d: Long)

@Serializable
private data class BenchSum(val sum: Long)

private open class LadderService : Service("bench.ladder") {
    override val wire: Wire get() = Wire.Binary
    open val sumLegacy by call<BenchVec4, BenchSum>(effect = Effect.ReadOnly)
    open val sumSync by call<BenchVec4, BenchSum>(effect = Effect.ReadOnly)
    open val reduceBin by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
    open val echoBin by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
}

private class LadderServer : LadderService() {
    override val sumLegacy = super.sumLegacy.handle { r -> BenchSum(r.a + r.b + r.c + r.d) }
    override val sumSync = super.sumSync.handleSync { r -> BenchSum(r.a + r.b + r.c + r.d) }
}

/**
 * Hardware benchmark suite for JVM JDK 25 covering:
 * - H1: reaktor-service F2 (legacy Exchange) -> F1 (FastLink) -> F0 (callSync / DirectCallHandle)
 * - H2: JVM Panama critical(true) off-heap & on-heap vs non-critical Panama vs JSON
 * - H3: JVM zero-copy MemorySegment mmap ShmIpcLink <-> C++23 RffiShmRing payload sweep (64 B..1 MB)
 * - H4/H5: JVM NetRpcLink <-> C++23 RffiNetTransport unary & 5-hop Promise Pipelining
 */
class RffiBenchmarkTest {
    private fun runIfEnabled(): Path? {
        if (System.getenv("RFFI_RUN_BENCH") != "1") return null
        val prop = (System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB")) ?: return null
        val p = Path.of(prop)
        return if (Files.exists(p)) p else null
    }

    @Test
    fun benchmarkJvmTiersAndServiceLadder() = runBlocking {
        val lib = runIfEnabled() ?: return@runBlocking

        // ---- H1: reaktor-service Execution Ladder (F2 Legacy -> F1 FastLink -> F0 DirectCallHandle) ----
        val server = LadderServer()
        val legacyLink = LocalLink(Served(server), fastPath = false)
        val fastLink = LocalLink(Served(server), fastPath = true)
        val legacyClient = LadderService() over legacyLink
        val fastClient = LadderService() over fastLink
        val directHandle = fastLink.directHandle(fastClient.sumSync)!!

        val reqObj = BenchVec4(10, 20, 30, 40)
        // Warmup
        repeat(20_000) {
            legacyClient.sumLegacy(reqObj)
            fastClient.sumSync(reqObj)
            fastClient.sumSync.callSync(reqObj)
            directHandle(reqObj)
        }

        val f2Iters = 50_000
        var t0 = System.nanoTime()
        var chkF2 = 0L
        repeat(f2Iters) { chkF2 += legacyClient.sumLegacy(reqObj).sum }
        val f2Ns = (System.nanoTime() - t0).toDouble() / f2Iters

        val f1Iters = 500_000
        t0 = System.nanoTime()
        var chkF1 = 0L
        repeat(f1Iters) { chkF1 += fastClient.sumSync(reqObj).sum }
        val f1Ns = (System.nanoTime() - t0).toDouble() / f1Iters

        val f0SyncIters = 2_000_000
        t0 = System.nanoTime()
        var chkF0s = 0L
        repeat(f0SyncIters) { chkF0s += fastClient.sumSync.callSync(reqObj).sum }
        val f0SyncNs = (System.nanoTime() - t0).toDouble() / f0SyncIters

        val f0HandleIters = 5_000_000
        t0 = System.nanoTime()
        var chkF0h = 0L
        repeat(f0HandleIters) { chkF0h += directHandle(reqObj).sum }
        val f0HandleNs = (System.nanoTime() - t0).toDouble() / f0HandleIters

        // JSON serialization baseline in Kotlin JVM
        val jIters = 100_000
        t0 = System.nanoTime()
        var chkJ = 0L
        repeat(jIters) {
            val s = json.encodeToString(BenchVec4.serializer(), reqObj)
            val d = json.decodeFromString(BenchVec4.serializer(), s)
            val out = json.encodeToString(BenchSum.serializer(), BenchSum(d.a + d.b + d.c + d.d))
            chkJ += json.decodeFromString(BenchSum.serializer(), out).sum
        }
        val jvmJsonNs = (System.nanoTime() - t0).toDouble() / jIters

        println(
            String.format(
                Locale.ROOT,
                "JVM_SERVICE_LADDER f2_legacy_ns=%.2f f1_fast_ns=%.2f f0_callsync_ns=%.2f f0_handle_ns=%.2f " +
                    "f2_to_f1=%.1fx f2_to_f0=%.1fx jvm_json_ns=%.2f chk=%d:%d:%d:%d:%d",
                f2Ns, f1Ns, f0SyncNs, f0HandleNs, f2Ns / f1Ns, f2Ns / f0HandleNs, jvmJsonNs,
                chkF2, chkF1, chkF0s, chkF0h, chkJ,
            ),
        )

        // ---- H2: JVM Tier-1 Panama FFM critical(true) vs standard Panama vs Batch64 ----
        val payload = ByteArray(32).also {
            RffiProtocol.putI64LE(it, 0, 10L)
            RffiProtocol.putI64LE(it, 8, 20L)
            RffiProtocol.putI64LE(it, 16, 30L)
            RffiProtocol.putI64LE(it, 24, 40L)
        }
        val block = RffiProtocol.wrapStructBlock(0x12345678L, payload)

        loadTestRuntime(lib).use { panama ->
            Arena.ofConfined().use { arena ->
                val reqSeg = arena.allocate(96, 8).also { it.copyFrom(MemorySegment.ofArray(block)) }
                val respSeg = arena.allocate(128, 8)
                val heapResp = ByteArray(128)

                // Warmup
                repeat(100_000) {
                    panama.callSyncCriticalSegment(2, reqSeg, 96, respSeg, 128)
                    panama.callSyncStandardSegment(2, reqSeg, 96, respSeg, 128)
                    panama.callSyncLen(2, block, 0, 96, heapResp, 0, 128)
                }

                val pIters = 2_000_000
                t0 = System.nanoTime()
                var chkCritOff = 0L
                repeat(pIters) {
                    val n = panama.callSyncCriticalSegment(2, reqSeg, 96, respSeg, 128)
                    chkCritOff += respSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 64) + n
                }
                val critOffNs = (System.nanoTime() - t0).toDouble() / pIters

                t0 = System.nanoTime()
                var chkCritHeap = 0L
                repeat(pIters) {
                    val n = panama.callSyncLen(2, block, 0, 96, heapResp, 0, 128)
                    chkCritHeap += RffiProtocol.getI64LE(heapResp, 64) + n
                }
                val critHeapNs = (System.nanoTime() - t0).toDouble() / pIters

                t0 = System.nanoTime()
                var chkStd = 0L
                repeat(pIters) {
                    val n = panama.callSyncStandardSegment(2, reqSeg, 96, respSeg, 128)
                    chkStd += respSeg.get(ValueLayout.JAVA_LONG_UNALIGNED, 64) + n
                }
                val stdNs = (System.nanoTime() - t0).toDouble() / pIters

                // Batched 64 via Panama critical
                val bCount = 64
                val bItems = arena.allocate(bCount.toLong() * 24L, 8)
                val bReq = arena.allocate(bCount.toLong() * 96L, 8)
                val bResp = arena.allocate(bCount.toLong() * 80L, 8)
                for (j in 0 until bCount) {
                    bReq.asSlice(j.toLong() * 96L, 96L).copyFrom(MemorySegment.ofArray(block))
                    val off = j.toLong() * 24L
                    bItems.set(ValueLayout.JAVA_INT_UNALIGNED, off + 0, 2)
                    bItems.set(ValueLayout.JAVA_INT_UNALIGNED, off + 4, j * 96)
                    bItems.set(ValueLayout.JAVA_INT_UNALIGNED, off + 8, 96)
                }
                repeat(10_000) { panama.batchCallCritical(bItems, bCount, bReq, bCount * 96, bResp, bCount * 80) }
                val bIters = 100_000
                t0 = System.nanoTime()
                var chkB = 0L
                repeat(bIters) {
                    panama.batchCallCritical(bItems, bCount, bReq, bCount * 96, bResp, bCount * 80)
                    chkB += bResp.get(ValueLayout.JAVA_LONG_UNALIGNED, 64)
                }
                val batchNs = (System.nanoTime() - t0).toDouble() / (bIters.toDouble() * bCount)

                // Full Service Contract over InProcessFfiLink (DirectCallHandle F0 raw)
                val ffiLink = InProcessFfiLink(panama, opIdMapper = { if (it.name == "echoBin") 1 else 2 })
                val ffiSvc = LadderService() over ffiLink
                val ffiHandle = ffiLink.directHandle(ffiSvc.reduceBin)!!
                repeat(50_000) { ffiHandle.invokeRaw(block, 0, 96, heapResp, 0) }
                val hIters = 1_000_000
                t0 = System.nanoTime()
                var chkH = 0L
                repeat(hIters) {
                    val n = ffiHandle.invokeRaw(block, 0, 96, heapResp, 0)
                    chkH += RffiProtocol.getI64LE(heapResp, 64) + n
                }
                val ffiHandleNs = (System.nanoTime() - t0).toDouble() / hIters

                println(
                    String.format(
                        Locale.ROOT,
                        "JVM_TIER1 panama_crit_offheap_ns=%.2f panama_crit_heap_ns=%.2f panama_std_ns=%.2f " +
                            "panama_batch64_ns=%.2f service_f0_handle_ns=%.2f crit_vs_std=%.2fx crit_vs_json=%.1fx " +
                            "chk=%d:%d:%d:%d:%d",
                        critOffNs, critHeapNs, stdNs, batchNs, ffiHandleNs, stdNs / critOffNs, jvmJsonNs / critOffNs,
                        chkCritOff, chkCritHeap, chkStd, chkB, chkH,
                    ),
                )
            }

            // ---- H3: JVM Zero-Copy mmap ShmIpcLink <-> C++23 RffiShmRing ----
            val shmSizes = intArrayOf(64, 4096, 65536, 262144, 1048576)
            val shmIters = intArrayOf(15000, 8000, 3000, 1200, 400)
            for (i in shmSizes.indices) {
                val sz = shmSizes[i]
                val name = "rffi_jvm_bench_${sz}_${System.nanoTime()}"
                val nativeShm = panama.createNativeShm(name, 256, (sz * 8).coerceAtLeast(8 * 1024 * 1024))
                val stop = AtomicBoolean(false)
                val worker = Thread {
                    while (!stop.get()) panama.serveNativeShmOnce(nativeShm, 4096, 1000)
                }.apply { isDaemon = true; start() }
                try {
                    ShmRingRegion.attach(name).use { region ->
                        region.nativeDoorbellWake = panama::wakeShmDoorbell
                        region.nativeDoorbellWait = panama::waitShmDoorbell
                        val req = RffiProtocol.wrapStructBlock(0x11L, ByteArray(sz - 64) { 0x33 })
                        val resp = ByteArray(sz)
                        repeat(200) { region.callRaw(1, req, 0, sz, resp, 0, sz, 8192) }
                        val st0 = System.nanoTime()
                        var sChk = 0L
                        repeat(shmIters[i]) {
                            val n = region.callRaw(1, req, 0, sz, resp, 0, sz, 8192)
                            assertEquals(sz, n)
                            sChk += resp[sz - 1].toLong() + n
                        }
                        val copyUs = (System.nanoTime() - st0).toDouble() / shmIters[i] / 1000.0

                        fun loaned(): Long {
                            val (token, segment) = region.loanRequestSlice(sz)
                            segment.copyFrom(MemorySegment.ofArray(req))
                            val borrowed = region.submitAndBorrow(5, token, sz, 8192)
                            return try {
                                borrowed.get(ValueLayout.JAVA_LONG_UNALIGNED, 64)
                            } finally {
                                region.release(token)
                            }
                        }
                        repeat(200) { loaned() }
                        val zt0 = System.nanoTime()
                        var zChk = 0L
                        repeat(shmIters[i]) { zChk += loaned() }
                        val zcUs = (System.nanoTime() - zt0).toDouble() / shmIters[i] / 1000.0
                        println(
                            String.format(
                                Locale.ROOT,
                                "JVM_TIER2_SHM size=%d jvm_to_cpp_zc_us=%.2f jvm_to_cpp_copy_us=%.2f chk=%d:%d",
                                sz, zcUs, copyUs, sChk, zChk,
                            ),
                        )
                    }
                } finally {
                    stop.set(true)
                    worker.join(1000)
                    panama.closeNativeShm(nativeShm, unlink = true)
                }
            }

            // ---- H4/H5: JVM NetRpcLink <-> C++23 RffiNetTransport ----
            val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
            val (nsrv, bport) = panama.startNativeNetServer(authenticationKey = key)
            try {
                NetRpcLink.overAuthenticatedTcp("127.0.0.1", bport, key).use { net ->
                    val ops = intArrayOf(10, 11, 12, 13, 14)
                    val seed = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, 42L) }
                    repeat(200) { net.callRaw(2, block); net.callPipelineRaw(ops, seed) }

                    val uIters = 5000
                    t0 = System.nanoTime()
                    var uChk = 0L
                    repeat(uIters) {
                        val r = net.callRaw(2, block)
                        uChk += RffiProtocol.getI64LE(r, 64)
                    }
                    val uUs = (System.nanoTime() - t0).toDouble() / uIters / 1000.0

                    val pIters = 2000
                    t0 = System.nanoTime()
                    var sChk = 0L
                    repeat(pIters) {
                        var cur = seed
                        for (op in ops) cur = net.callRaw(op, cur)
                        sChk = sChk xor RffiProtocol.getI64LE(cur, 0)
                    }
                    val seqUs = (System.nanoTime() - t0).toDouble() / pIters / 1000.0

                    t0 = System.nanoTime()
                    var pChk = 0L
                    repeat(pIters) {
                        val out = net.callPipelineRaw(ops, seed)
                        pChk = pChk xor RffiProtocol.getI64LE(out, 0)
                    }
                    val pipeUs = (System.nanoTime() - t0).toDouble() / pIters / 1000.0
                    assertEquals(sChk, pChk)
                    println(
                        String.format(
                            Locale.ROOT,
                            "JVM_TIER3_NET unary_96b_us=%.2f seq_5hop_us=%.2f pipe_5hop_us=%.2f speedup=%.2fx chk=%d:%d",
                            uUs, seqUs, pipeUs, seqUs / pipeUs, uChk, pChk,
                        ),
                    )
                }
            } finally {
                panama.stopNativeNetServer(nsrv)
            }
        }
    }
}
