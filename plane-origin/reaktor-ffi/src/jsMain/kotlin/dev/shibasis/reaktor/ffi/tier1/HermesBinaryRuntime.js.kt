package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol

/**
 * Zero-copy Kotlin/JS -> C++23 [NativeFfiRuntime] binding over the embedded Hermes V1
 * `globalThis.ReaktorFFI` JSI host object.
 *
 * In Kotlin/JS, every [ByteArray] is backed directly by a JavaScript `Int8Array`.
 * Passing `byteArray.asDynamic().buffer` (`ArrayBuffer`) into cached `ReaktorFFI.callBinary`
 * allows C++23 `rffi_call_sync_len` to read request bytes and write response bytes directly
 * in-place with zero JSON encoding and zero intermediate buffer copies.
 */
class HermesBinaryRuntime(
    private val hostBridge: dynamic = HermesFfiHost.requireBridge(),
) : NativeFfiRuntime {
    private val callBinFn: dynamic = hostBridge.callBinary
    private val batchFn: dynamic = hostBridge.batchCall

    override fun callSyncLen(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int {
        val reqDyn: dynamic = reqBytes
        val respDyn: dynamic = respDst
        val reqAb: dynamic = reqDyn.buffer
        val respAb: dynamic = respDyn.buffer
        val reqBase: Int = reqDyn.byteOffset.unsafeCast<Int>() + reqOff
        val respBase: Int = respDyn.byteOffset.unsafeCast<Int>() + respOff
        return if (reqBase == 0 && respBase == 0) {
            callBinFn(opId, reqAb, reqLen, respAb, respCap).unsafeCast<Int>()
        } else {
            callBinFn(opId, reqAb, reqBase, reqLen, respAb, respBase, respCap).unsafeCast<Int>()
        }
    }

    fun batchCall(
        opId: Int,
        count: Int,
        reqStride: Int,
        reqSlab: ByteArray,
        respStride: Int,
        respSlab: ByteArray,
    ): Int {
        val reqAb: dynamic = reqSlab.asDynamic().buffer
        val respAb: dynamic = respSlab.asDynamic().buffer
        return batchFn(opId, count, reqStride, reqAb, respStride, respAb).unsafeCast<Int>()
    }
}

object HermesFfiHost {
    private fun globalBridge(): dynamic = js("typeof globalThis !== 'undefined' ? globalThis.ReaktorFFI : undefined")

    fun isAvailable(): Boolean = globalBridge() != null

    fun requireBridge(): dynamic =
        globalBridge() ?: throw IllegalStateException("Hermes V1 ReaktorFFI JSI host bridge is not installed")

    fun engineInfo(): String = requireBridge().engineInfo().unsafeCast<String>()

    fun bytecodeVersion(): Int = requireBridge().bytecodeVersion().unsafeCast<Int>()

    fun verifyStruct(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        val dyn: dynamic = bytes
        val ab: dynamic = dyn.buffer ?: return RffiProtocol.ERR_BAD_STRUCT_BLOCK
        val baseOff = dyn.byteOffset.unsafeCast<Int>() + offset
        return requireBridge().verifyStruct(ab, baseOff, length).unsafeCast<Int>()
    }

    fun fnv1a32(name: String): UInt = requireBridge().fnv1a32(name).unsafeCast<Double>().toUInt()
}
