package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.kernel.ServiceKernel
import kotlinx.atomicfu.atomic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Zero-copy binary codec SPI for reaktor-service and reaktor-ffi.
 *
 * Implementations bind directly to verified binary layouts such as reaktor-struct Rev 4
 * (wireFormat = [WIRE_FORMAT_REAKTOR_STRUCT], magic "RSTR" = 0x52535452) without coupling
 * public reaktor-service contracts to any single serialization backend.
 */
interface BinaryCodec<T> {
    val schemaDigest: Long get() = 0L
    val wireFormat: Int get() = WIRE_FORMAT_REAKTOR_STRUCT

    fun encode(value: T): ByteArray
    fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): T

    fun encodeInto(value: T, dst: ByteArray, offset: Int): Int {
        val bytes = encode(value)
        bytes.copyInto(dst, offset)
        return bytes.size
    }

    companion object {
        const val WIRE_FORMAT_RAW: Int = 0x52415730 // "RAW0"
        const val WIRE_FORMAT_REAKTOR_STRUCT: Int = 0x52535452 // "RSTR"
        const val CONTENT_TYPE_STRUCT: String = "application/x-reaktor-struct"

        /**
         * Functional adapter used by `reaktor-compiler-plugin` to wrap a `reaktor-struct`
         * `StructCodec<T>` as a [BinaryCodec] without coupling `reaktor-service` to `reaktor-struct`.
         */
        fun <T> of(
            schemaDigest: Long,
            encodeFn: (T) -> ByteArray,
            decodeFn: (ByteArray, Int, Int) -> T,
            encodeIntoFn: ((T, ByteArray, Int) -> Int)? = null,
            wireFormat: Int = WIRE_FORMAT_REAKTOR_STRUCT,
        ): BinaryCodec<T> = object : BinaryCodec<T> {
            override val schemaDigest: Long = schemaDigest
            override val wireFormat: Int = wireFormat
            override fun encode(value: T): ByteArray = encodeFn(value)
            override fun decode(bytes: ByteArray, offset: Int, length: Int): T = decodeFn(bytes, offset, length)
            override fun encodeInto(value: T, dst: ByteArray, offset: Int): Int =
                encodeIntoFn?.invoke(value, dst, offset) ?: super.encodeInto(value, dst, offset)
        }
    }
}

/**
 * Lightweight [KSerializer] descriptor placeholder for pure binary (`Struct`) operations that
 * do not carry `@Serializable`. Keeps [ContractShape] fingerprinting deterministic without
 * requiring `kotlinx.serialization` on binary structs.
 */
class BinarySchemaSerializer<T>(
    private val schemaName: String,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(schemaName, PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: T) {
        throw UnsupportedOperationException("Type '$schemaName' uses Wire.Binary (reaktor-struct) and has no JSON KSerializer")
    }
    override fun deserialize(decoder: Decoder): T {
        throw UnsupportedOperationException("Type '$schemaName' uses Wire.Binary (reaktor-struct) and has no JSON KSerializer")
    }
}

/** Zero-byte [BinaryCodec] for parameterless (`Unit`) binary operations. */
object UnitBinaryCodec : BinaryCodec<Unit> {
    override val schemaDigest: Long = 0x52535452_00000000L
    override fun encode(value: Unit): ByteArray = ByteArray(0)
    override fun decode(bytes: ByteArray, offset: Int, length: Int) = Unit
    override fun encodeInto(value: Unit, dst: ByteArray, offset: Int): Int = 0
}

/**
 * Pass-through codec for pre-encoded / verified binary blocks (zero extra copy).
 */
object RawBytesBinaryCodec : BinaryCodec<ByteArray> {
    override val schemaDigest: Long = 0x52535452_00000001L
    override val wireFormat: Int = BinaryCodec.WIRE_FORMAT_REAKTOR_STRUCT

    override fun encode(value: ByteArray): ByteArray = value

    override fun decode(bytes: ByteArray, offset: Int, length: Int): ByteArray =
        if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, offset + length)

    override fun encodeInto(value: ByteArray, dst: ByteArray, offset: Int): Int {
        value.copyInto(dst, offset)
        return value.size
    }
}

/**
 * Rung F0 synchronous zero-allocation handle for an admitted Tier-1 in-process call.
 *
 * Bypasses coroutines, Exchange, Metadata, Clock, and interceptor chain sorting when no
 * active interceptors or ambient call overrides apply.
 */
class DirectCallHandle<In, Out>(
    val opId: UInt,
    val slotIndex: Int,
    private val invoker: (In) -> Out,
    private val rawInvoker: ((req: ByteArray, reqOff: Int, reqLen: Int, respDst: ByteArray, respOff: Int) -> Int)? = null,
) {
    internal fun guarded(checkAccess: () -> Unit): DirectCallHandle<In, Out> {
        val guardedRaw = rawInvoker?.let { raw ->
            { req: ByteArray, offset: Int, length: Int, dest: ByteArray, start: Int ->
                checkAccess()
                raw(req, offset, length, dest, start)
            }
        }
        return DirectCallHandle(opId, slotIndex, { input ->
            checkAccess()
            invoker(input)
        }, guardedRaw)
    }

    operator fun invoke(request: In): Out = invoker(request)

    val supportsRawBytes: Boolean get() = rawInvoker != null

    fun invokeRaw(req: ByteArray, reqOff: Int, reqLen: Int, respDst: ByteArray, respOff: Int = 0): Int =
        rawInvoker?.invoke(req, reqOff, reqLen, respDst, respOff)
            ?: throw UnsupportedOperationException("DirectCallHandle($opId) does not expose a raw binary path")
}

/**
 * Explicit bounded flow-control window enforcing CREDIT(items, bytes) backpressure
 * across Tier-2 shared-memory streams and Tier-3 multiplexed network streams.
 */
class CreditWindow(
    val maxItems: Int = DEFAULT_ITEMS,
    val maxBytes: Int = DEFAULT_BYTES,
) {
    private val availableItems = atomic(maxItems)
    private val availableBytes = atomic(maxBytes)

    val itemsRemaining: Int get() = availableItems.value
    val bytesRemaining: Int get() = availableBytes.value

    fun tryConsume(bytes: Int): Boolean {
        require(bytes >= 0) { "bytes must be non-negative" }
        while (true) {
            val curItems = availableItems.value
            val curBytes = availableBytes.value
            if (curItems < 1 || curBytes < bytes) return false
            if (availableItems.compareAndSet(curItems, curItems - 1)) {
                if (tryReserveBytes(bytes)) return true
                availableItems.incrementAndGet()
                return false
            }
        }
    }

    private fun tryReserveBytes(bytes: Int): Boolean {
        while (true) {
            val cur = availableBytes.value
            if (cur < bytes) return false
            if (availableBytes.compareAndSet(cur, cur - bytes)) return true
        }
    }

    fun grant(deltaItems: Int, deltaBytes: Int) {
        if (deltaItems > 0) {
            while (true) {
                val cur = availableItems.value
                val next = (cur + deltaItems).coerceAtMost(maxItems)
                if (availableItems.compareAndSet(cur, next)) break
            }
        }
        if (deltaBytes > 0) {
            while (true) {
                val cur = availableBytes.value
                val next = (cur + deltaBytes).coerceAtMost(maxBytes)
                if (availableBytes.compareAndSet(cur, next)) break
            }
        }
    }

    companion object {
        const val DEFAULT_ITEMS: Int = 64
        const val DEFAULT_BYTES: Int = 256 * 1024
    }
}

/**
 * Deterministic 32-bit FNV-1a operation identifier over the UTF-8 bytes of [value], matching C++23
 * rffi_fnv1a32 and Python's wire hash; a lone surrogate hashes as U+FFFD. [ServiceKernel] computes it.
 */
fun fnv1a32(value: String): UInt = ServiceKernel.select().opId(value)
