package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** One dispatch. Native growth and the final borrowed view share the caller's hard byte ceiling. */
internal class GrowArena(
    private val calls: PanamaDowncalls,
    private val runtime: Long,
    private val operation: String,
    private val limit: Int,
) {
    fun call(op: Int, input: MemorySegment, initial: Int): ByteArray = Arena.ofConfined().use { arena ->
        val length = input.byteSize().toInt()
        val source = if (length == 0) MemorySegment.NULL else arena.allocate(input.byteSize()).copyFrom(input)
        val pointer = arena.allocate(ValueLayout.ADDRESS)
        val count = arena.allocate(ValueLayout.JAVA_INT)
        val status = calls.callGrow.invokeExact(runtime, op, source, length, initial, limit, pointer, count) as Int
        val data = pointer.get(ValueLayout.ADDRESS, 0L)
        try {
            if (status != RffiProtocol.OK) throw RffiProtocol.toCallFailure(status, operation)
            val written = count.get(ValueLayout.JAVA_INT, 0L)
            if (written == 0) return@use RffiProtocol.EMPTY_BYTES
            if (written !in 1..limit || data == MemorySegment.NULL) {
                throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, operation)
            }
            data.reinterpret(written.toLong(), arena, null).toArray(ValueLayout.JAVA_BYTE)
        } finally {
            if (data != MemorySegment.NULL) calls.freeBuf.invokeExact(data)
        }
    }
}
