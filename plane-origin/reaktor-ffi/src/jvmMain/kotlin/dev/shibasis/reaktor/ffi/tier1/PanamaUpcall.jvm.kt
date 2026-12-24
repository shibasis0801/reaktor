package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.ByteOrder

/** Marshals the C handler ABI and tracks managed callback scope on its dispatch thread. */
internal class PanamaUpcall(
    private val handler: (ByteArray) -> ByteArray,
    private val reserve: MethodHandle,
) {
    fun target(): MethodHandle = MethodHandles.lookup().findVirtual(
        PanamaUpcall::class.java,
        "invoke",
        MethodType.methodType(
            Int::class.javaPrimitiveType,
            MemorySegment::class.java,
            MemorySegment::class.java,
            MemorySegment::class.java,
        ),
    ).bindTo(this)

    fun invoke(
        userContext: MemorySegment,
        request: MemorySegment,
        response: MemorySegment,
    ): Int = try {
        DowncallPolicy.fromUpcall {
            if (userContext != MemorySegment.NULL || response == MemorySegment.NULL) {
                RffiProtocol.ERR_INVALID_ARG
            } else {
                respond(request, response)
            }
        }
    } catch (_: Throwable) {
        // No managed exception can escape an FFM callback.
        RffiProtocol.ERR_REJECTED
    }

    private fun respond(request: MemorySegment, response: MemorySegment): Int {
        val length = request.get(LE_INT, ADDR_SIZE)
        val source = request.get(ValueLayout.ADDRESS, 0L)
        val buffer = response.reinterpret(OUT_BUF_SIZE)
        buffer.set(LE_INT, LEN_OFFSET, 0)
        val capacity = buffer.get(LE_INT, CAP_OFFSET)
        var destination = buffer.get(ValueLayout.ADDRESS, DATA_OFFSET)
        if (length !in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES || capacity !in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES ||
            (length > 0 && source == MemorySegment.NULL) || (capacity > 0 && destination == MemorySegment.NULL)
        ) return RffiProtocol.ERR_INVALID_ARG
        val input = if (length == 0) RffiProtocol.EMPTY_BYTES else source.reinterpret(length.toLong()).toArray(ValueLayout.JAVA_BYTE)
        val output = handler(input)
        if (output.size > RffiProtocol.MAX_FRAME_PAYLOAD_BYTES) return RffiProtocol.ERR_OUTCOME_UNKNOWN
        if (output.size > capacity) {
            destination = reserve.invokeExact(response, output.size) as MemorySegment
            if (destination == MemorySegment.NULL || destination != buffer.get(ValueLayout.ADDRESS, DATA_OFFSET) ||
                buffer.get(LE_INT, CAP_OFFSET) !in output.size..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES
            ) return RffiProtocol.ERR_OUTCOME_UNKNOWN
        }
        if (output.isNotEmpty()) {
            MemorySegment.copy(output, 0, destination.reinterpret(output.size.toLong()), ValueLayout.JAVA_BYTE, 0L, output.size)
        }
        buffer.set(LE_INT, LEN_OFFSET, output.size)
        return RffiProtocol.OK
    }

    companion object {
        private val LE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
        private val ADDR_SIZE = ValueLayout.ADDRESS.byteSize()
        private val DATA_OFFSET = 0L
        private val CAP_OFFSET = ADDR_SIZE
        private val LEN_OFFSET = CAP_OFFSET + 4L
        private val GROW_OFFSET = LEN_OFFSET + 4L
        private val OUT_BUF_SIZE = GROW_OFFSET + ADDR_SIZE * 2L
        private val slice = MemoryLayout.structLayout(
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN),
            ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN),
        )
        val descriptor: FunctionDescriptor =
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, slice, ValueLayout.ADDRESS)
    }
}
