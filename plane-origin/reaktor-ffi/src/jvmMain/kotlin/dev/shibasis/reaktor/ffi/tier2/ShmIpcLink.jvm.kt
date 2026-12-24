package dev.shibasis.reaktor.ffi.tier2

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.DirectCallHandle
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.Service
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Tier-2 Same-Machine Zero-Copy IPC [Link] over POSIX `mmap` [ShmRingRegion].
 * Speaks identically to C++23 `RffiShmRing` and JVM [ShmIpcServiceDaemon].
 */
class ShmIpcLink(
    val region: ShmRingRegion,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    private val initialSlabCap: Int = 65_536,
    private val spinIters: Int = 4096,
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    init {
        require(initialSlabCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && spinIters >= 0)
    }

    override val transport: String get() = "ffi-shm"
    override val supportsFastPath: Boolean get() = true

    override fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        if (!canFastDispatch(operation)) {
            val id = operation.id
            throw UnsupportedOperationException("Cannot invoke callSync on $id while interceptors are active")
        }
        return invokeShm(operation, request)
    }

    override fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? {
        if (!canFastDispatch(operation)) return null
        val reqCodec = operation.requestBinary ?: return null
        val respCodec = operation.responseBinary ?: return null
        val mapped = opIdMapper(operation)
        val scratch = ThreadLocal.withInitial { ByteArray(initialSlabCap) to ByteArray(initialSlabCap) }
        return DirectCallHandle(
            opId = operation.opId,
            slotIndex = operation.slotIndex,
            invoker = { req ->
                val (scratchReq, scratchResp) = scratch.get()
                val reqLen = reqCodec.encodeInto(req, scratchReq, 0)
                val n = region.callRaw(
                    mapped, scratchReq, 0, reqLen, scratchResp, 0, scratchResp.size, spinIters, deadline,
                )
                if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
                respCodec.decode(scratchResp, 0, n)
            },
            rawInvoker = { req, reqOff, reqLen, respDst, respOff ->
                val n = region.callRaw(
                    mapped, req, reqOff, reqLen, respDst, respOff, respDst.size - respOff, spinIters, deadline,
                )
                if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
                n
            },
        )
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeShm(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeShm(operation, exchange.request, exchange.remaining ?: deadline)

    private fun <In, Out> invokeShm(operation: Call<In, Out>, request: In, budget: Duration = deadline): Out {
        val started = TimeSource.Monotonic.markNow()
        val reqCodec: BinaryCodec<In> = checkNotNull(operation.requestBinary) {
            "${operation.id} requires BinaryCodec for Tier-2 ShmIpcLink"
        }
        val respCodec: BinaryCodec<Out> = checkNotNull(operation.responseBinary) {
            "${operation.id} requires BinaryCodec for Tier-2 ShmIpcLink"
        }
        val reqBytes = reqCodec.encode(request)
        require(reqBytes.size <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val cap = maxOf(initialSlabCap, reqBytes.size + 1024).coerceAtMost(region.arenaHalfBytes)
        val respBuf = ByteArray(cap)
        val remaining = minOf(budget, deadline) - started.elapsedNow()
        val n = region.callRaw(opIdMapper(operation), reqBytes, 0, reqBytes.size, respBuf, 0, cap, spinIters, remaining)
        if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
        return respCodec.decode(respBuf, 0, n)
    }

    override fun close() = region.close(unlink = false)
}

/**
 * Lightweight JVM daemon serving any [Service] over a Tier-2 zero-copy [ShmRingRegion].
 */
class ShmIpcServiceDaemon(
    val region: ShmRingRegion,
    private val service: Service,
) : AutoCloseable {
    @Volatile
    private var running = false
    private var worker: Thread? = null

    @Suppress("UNCHECKED_CAST")
    fun start() {
        check(worker == null) { "Daemon already started" }
        running = true
        worker = Thread({
            var reqScratch = ByteArray(0)
            var respScratch = ByteArray(0)
            while (running) {
                val handled = region.serveOnce(spinIters = 1024) { opId, reqSeg, reqLen, respSeg, respCap ->
                    val op = service.operationById(opId.toUInt()) as? Call<Any?, Any?>
                        ?: return@serveOnce -RffiProtocol.ERR_UNKNOWN_OP
                    val reqCodec = op.requestBinary ?: return@serveOnce -RffiProtocol.ERR_CONTRACT_DRIFT
                    val respCodec = op.responseBinary ?: return@serveOnce -RffiProtocol.ERR_CONTRACT_DRIFT
                    if (reqScratch.size < reqLen) reqScratch = ByteArray(reqLen)
                    if (reqLen > 0) MemorySegment.copy(reqSeg, ValueLayout.JAVA_BYTE, 0L, reqScratch, 0, reqLen)
                    val decoded = reqCodec.decode(reqScratch, 0, reqLen)
                    val answer = op.callSync(decoded)
                    // The answer gets the room the ring gave it; one that outgrows it answers BUFFER_TOO_SMALL.
                    if (respScratch.size < respCap) respScratch = ByteArray(respCap)
                    val written = respCodec.encodeInto(answer, respScratch, 0)
                    if (written > respCap) return@serveOnce -RffiProtocol.ERR_BUFFER_TOO_SMALL
                    if (written > 0) MemorySegment.copy(respScratch, 0, respSeg, ValueLayout.JAVA_BYTE, 0L, written)
                    written
                }
                if (handled == 0) region.waitForRequest()
                if (handled < 0) LockSupport.parkNanos(500_000L)
            }
        }, "rffi-shm-daemon").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        running = false
        worker?.join(500)
        region.close(unlink = region.isCreator)
    }
}
