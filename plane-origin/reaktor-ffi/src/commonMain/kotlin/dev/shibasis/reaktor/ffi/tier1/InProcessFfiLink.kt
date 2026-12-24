package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.DirectCallHandle
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import kotlin.time.Duration

/**
 * Low-level synchronous binary runtime interface shared across Tier-1 backends:
 * - JDK 25 Panama FFM `critical(true)` -> C++23 `libReaktorFFI_v2`
 * - Static Hermes / JSI -> C++23
 * - Wasm linear memory -> C++23 / Rust
 * - Pure KMM [LocalBinaryRuntime]
 */
interface NativeFfiRuntime {
    /**
     * Executes [opId] synchronously writing response bytes into [respDst] starting at [respOff].
     * Returns >= 0 (written byte length) on success, or negative negated [RffiProtocol] error code.
     */
    fun callSyncLen(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int

    /**
     * Single-execution synchronous call returning the owned response payload.
     * Implementations MAY grow the response buffer up to [maxCap] during the single handler
     * invocation, and MUST NEVER invoke the handler a second time on buffer overflow.
     */
    fun callSyncAlloc(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        initialCap: Int = 65_536,
        maxCap: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
        operationId: String = "rffi-op-$opId",
    ): ByteArray {
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqOff in 0..reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(maxCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES) { "Invalid maxCap: $maxCap" }
        val cap = initialCap.coerceIn(0, maxCap)
        val respBuf = ByteArray(cap)
        val n = callSyncLen(opId, reqBytes, reqOff, reqLen, respBuf, 0, cap)
        if (n == Int.MIN_VALUE || n > cap) throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, operationId)
        if (n < 0) throw RffiProtocol.toCallFailure(-n, operationId)
        return if (n == respBuf.size) respBuf else respBuf.copyOf(n)
    }

    fun close() {}
}

/** Growable response sink for single-execution handlers in [LocalBinaryRuntime]. */
class GrowableResponseBuffer(
    initialCap: Int,
    val maxCap: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
) {
    init {
        require(maxCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES) { "Invalid maxCap: $maxCap" }
    }

    var buffer: ByteArray = ByteArray(initialCap.coerceIn(0, maxCap))
        private set

    fun ensureCapacity(needed: Int): ByteArray? {
        if (needed < 0 || needed > maxCap) return null
        if (needed <= buffer.size) return buffer
        val doubled = (buffer.size.coerceAtLeast(64).toLong() * 2L).coerceAtMost(maxCap.toLong()).toInt()
        buffer = buffer.copyOf(maxOf(needed, doubled))
        return buffer
    }

    fun write(src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset): Int {
        require(srcOffset >= 0 && length >= 0 && srcOffset <= src.size - length) {
            "Invalid source slice: offset=$srcOffset length=$length size=${src.size}"
        }
        val dst = ensureCapacity(length) ?: return -RffiProtocol.ERR_OUTCOME_UNKNOWN
        if (length > 0) src.copyInto(dst, 0, srcOffset, srcOffset + length)
        return length
    }

    internal fun toOwnedBytes(length: Int): ByteArray =
        if (length == buffer.size) buffer else buffer.copyOf(length)
}

/**
 * Pure Kotlin Multiplatform O(1) dense-array binary runtime for same-process KMM services
 * and unit testing without native library loading.
 */
class LocalBinaryRuntime : NativeFfiRuntime {
    private val dense = arrayOfNulls<(ByteArray, Int, Int, ByteArray, Int, Int) -> Int>(4096)
    private val overflow = HashMap<Int, (ByteArray, Int, Int, ByteArray, Int, Int) -> Int>()
    private val growingDense = arrayOfNulls<(ByteArray, Int, Int, GrowableResponseBuffer) -> Int>(4096)
    private val growingOverflow = HashMap<Int, (ByteArray, Int, Int, GrowableResponseBuffer) -> Int>()

    fun register(
        opId: Int,
        handler: (req: ByteArray, reqOff: Int, reqLen: Int, resp: ByteArray, respOff: Int, respCap: Int) -> Int,
    ) {
        if (opId in 0 until dense.size) {
            dense[opId] = handler
            growingDense[opId] = null
        } else {
            overflow[opId] = handler
            growingOverflow.remove(opId)
        }
    }

    fun registerGrowing(
        opId: Int,
        handler: (req: ByteArray, reqOff: Int, reqLen: Int, out: GrowableResponseBuffer) -> Int,
    ) {
        if (opId in 0 until growingDense.size) {
            growingDense[opId] = handler
            dense[opId] = null
        } else {
            growingOverflow[opId] = handler
            overflow.remove(opId)
        }
    }

    fun registerAlloc(opId: Int, handler: (req: ByteArray) -> ByteArray) {
        registerGrowing(opId) { req, reqOff, reqLen, out ->
            val input = if (reqLen == 0) RffiProtocol.EMPTY_BYTES else req.copyOfRange(reqOff, reqOff + reqLen)
            val output = handler(input)
            out.write(output)
        }
    }

    override fun callSyncLen(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int {
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqOff in 0..reqBytes.size - reqLen)
        require(respCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && respOff in 0..respDst.size - respCap)
        val growing = lookupGrowing(opId)
        if (growing != null) {
            val out = GrowableResponseBuffer(respCap, maxCap = respCap)
            val n = growing(reqBytes, reqOff, reqLen, out)
            if (n == Int.MIN_VALUE || n > out.buffer.size) return -RffiProtocol.ERR_CONTRACT_DRIFT
            if (n < 0) return n
            if (n > 0) out.buffer.copyInto(respDst, respOff, 0, n)
            return n
        }
        val h = lookupFixed(opId) ?: return -RffiProtocol.ERR_UNKNOWN_OP
        val written = h(reqBytes, reqOff, reqLen, respDst, respOff, respCap)
        return if (written > respCap || written == Int.MIN_VALUE) -RffiProtocol.ERR_CONTRACT_DRIFT else written
    }

    override fun callSyncAlloc(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        initialCap: Int,
        maxCap: Int,
        operationId: String,
    ): ByteArray {
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqOff in 0..reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(maxCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES) { "Invalid maxCap: $maxCap" }
        val growing = lookupGrowing(opId)
        if (growing != null) {
            val out = GrowableResponseBuffer(initialCap, maxCap)
            val n = growing(reqBytes, reqOff, reqLen, out)
            if (n == Int.MIN_VALUE || n > out.buffer.size) {
                throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, operationId)
            }
            if (n < 0) throw RffiProtocol.toCallFailure(-n, operationId)
            return out.toOwnedBytes(n)
        }
        return super.callSyncAlloc(opId, reqBytes, reqOff, reqLen, initialCap, maxCap, operationId)
    }

    private fun lookupFixed(opId: Int): ((ByteArray, Int, Int, ByteArray, Int, Int) -> Int)? =
        if (opId in 0 until dense.size) dense[opId] else overflow[opId]

    private fun lookupGrowing(opId: Int): ((ByteArray, Int, Int, GrowableResponseBuffer) -> Int)? =
        if (opId in 0 until growingDense.size) growingDense[opId] else growingOverflow[opId]
}

/**
 * Tier-1 Same-Process [Link] binding any [dev.shibasis.reaktor.service.contract.Service]
 * directly onto a [NativeFfiRuntime] (Panama critical C++23, Static Hermes, Wasm, or KMM binary).
 *
 * Supports all 3 rungs of the reaktor-service execution ladder:
 * - Rung F0: [callSync] / [directHandle] (0 coroutines, reusable scratch slab)
 * - Rung F1: [transmitFast] (zero Exchange/Metadata overhead when no interceptors apply)
 * - Rung F2: [transmit] (full tracing/interceptor/deadline pipeline)
 */
class InProcessFfiLink(
    private val runtime: NativeFfiRuntime,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    private val initialSlabCap: Int = 65_536,
    deadline: Duration = DefaultDeadline,
    private val maxResponseCap: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
) : Link(deadline) {
    init {
        require(initialSlabCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(maxResponseCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
    }

    override val transport: String get() = "ffi-inproc"
    override val supportsFastPath: Boolean get() = true

    override fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        if (!canFastDispatchSync(operation)) {
            throw UnsupportedOperationException("Cannot invoke callSync on ${operation.id} while interceptors are active")
        }
        return invokeBinary(operation, request)
    }

    override fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? {
        if (!canFastDispatchSync(operation)) return null
        val reqCodec = operation.requestBinary ?: return null
        val respCodec = operation.responseBinary ?: return null
        val mappedOpId = opIdMapper(operation)
        val scratchReq = ByteArray(initialSlabCap)
        val scratchResp = ByteArray(initialSlabCap)
        return DirectCallHandle(
            opId = operation.opId,
            slotIndex = operation.slotIndex,
            invoker = { req ->
                val reqLen = reqCodec.encodeInto(req, scratchReq, 0)
                val n = runtime.callSyncLen(mappedOpId, scratchReq, 0, reqLen, scratchResp, 0, scratchResp.size)
                if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
                respCodec.decode(scratchResp, 0, n)
            },
            rawInvoker = { req, reqOff, reqLen, respDst, respOff ->
                val n = runtime.callSyncLen(mappedOpId, req, reqOff, reqLen, respDst, respOff, respDst.size - respOff)
                if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
                n
            },
        )
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeBinary(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeBinary(operation, exchange.request)

    private fun <In, Out> invokeBinary(operation: Call<In, Out>, request: In): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} has no BinaryCodec; declare with binaryCall(...)")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} has no BinaryCodec; declare with binaryCall(...)")
        val reqBytes = reqCodec.encode(request)
        require(reqBytes.size <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val cap = initialSlabCap.coerceAtLeast(reqBytes.size + 1024).coerceAtMost(maxResponseCap)
        val mappedOpId = opIdMapper(operation)
        val respBuf = runtime.callSyncAlloc(
            opId = mappedOpId,
            reqBytes = reqBytes,
            reqOff = 0,
            reqLen = reqBytes.size,
            initialCap = cap,
            maxCap = maxResponseCap,
            operationId = operation.id,
        )
        return respCodec.decode(respBuf, 0, respBuf.size)
    }
}
