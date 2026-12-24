@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.interop.InteropRuntime
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.native.rffi_abi_identity
import dev.shibasis.reaktor.native.rffi_call_sync_len
import dev.shibasis.reaktor.native.rffi_register_builtin_ops
import dev.shibasis.reaktor.native.rffi_runtime_close
import dev.shibasis.reaktor.native.rffi_runtime_create
import dev.shibasis.reaktor.native.rffi_verify_struct_block
import kotlin.concurrent.Volatile
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.Foundation.NSLock

/**
 * Tier-1 Same-Process Kotlin/Native iOS <-> C++23 runtime backed by direct C interop into
 * `libReaktorFFI.a` (zero JNI, direct ARM64 call into generational `rffi_runtime`).
 */
class IosFfiRuntime private constructor(
    val runtimeHandle: Long,
    private val ownsHandle: Boolean,
) : NativeFfiRuntime, AutoCloseable {
    private val closeLock = NSLock()
    private var drained = false
    @Volatile
    private var closed = false

    private fun checkOpen() {
        check(!closed) { "IosFfiRuntime is closed" }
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
        checkOpen()
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqOff in 0..reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(respCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && respOff in 0..respDst.size - respCap) {
            "Invalid response slice: off=$respOff cap=$respCap size=${respDst.size}"
        }
        if (reqLen == 0 && respCap == 0) {
            return rffi_call_sync_len(runtimeHandle.toULong(), opId.toUInt(), null, 0u, null, 0u)
        }
        if (reqLen == 0) {
            return respDst.usePinned { respPin ->
                rffi_call_sync_len(
                    runtimeHandle.toULong(),
                    opId.toUInt(),
                    null,
                    0u,
                    respPin.addressOf(respOff).reinterpret(),
                    respCap.toUInt(),
                )
            }
        }
        if (respCap == 0) {
            return reqBytes.usePinned { reqPin ->
                rffi_call_sync_len(
                    runtimeHandle.toULong(),
                    opId.toUInt(),
                    reqPin.addressOf(reqOff).reinterpret(),
                    reqLen.toUInt(),
                    null,
                    0u,
                )
            }
        }
        return reqBytes.usePinned { reqPin ->
            respDst.usePinned { respPin ->
                rffi_call_sync_len(
                    runtimeHandle.toULong(),
                    opId.toUInt(),
                    reqPin.addressOf(reqOff).reinterpret(),
                    reqLen.toUInt(),
                    respPin.addressOf(respOff).reinterpret(),
                    respCap.toUInt(),
                )
            }
        }
    }

    /** Zero-copy call directly over off-heap C pointers (zero pinning or byte copying). */
    fun callSyncPtr(
        opId: Int,
        reqPtr: CPointer<UByteVar>?,
        reqLen: Int,
        respPtr: CPointer<UByteVar>?,
        respCap: Int,
    ): Int {
        checkOpen()
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && (reqLen == 0 || reqPtr != null))
        require(respCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && (respCap == 0 || respPtr != null))
        return rffi_call_sync_len(
            runtimeHandle.toULong(),
            opId.toUInt(),
            reqPtr,
            reqLen.toUInt(),
            respPtr,
            respCap.toUInt(),
        )
    }

    fun verifyStructBlock(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off): Int {
        checkOpen()
        if (len !in 1..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES || off !in 0..bytes.size - len) {
            return RffiProtocol.ERR_BAD_STRUCT_BLOCK
        }
        return bytes.usePinned { pin ->
            rffi_verify_struct_block(pin.addressOf(off).reinterpret(), len.toUInt()).toInt()
        }
    }

    /** Shares this generational C++ runtime handle with an [InteropRuntime] (Hermes `ReaktorFFI`). */
    fun attachTo(interopRuntime: InteropRuntime) {
        checkOpen()
        interopRuntime.attachRffiRuntime(runtimeHandle)
    }

    override fun close() {
        closeLock.lock()
        try {
            if (drained) return
            closed = true
            if (ownsHandle) {
                val rc = rffi_runtime_close(runtimeHandle.toULong()).toInt()
                check(rc == RffiProtocol.OK || rc == RffiProtocol.ERR_CLOSED) { "Native runtime close failed ($rc)" }
            }
            drained = true
        } finally {
            closeLock.unlock()
        }
    }

    companion object {
        internal fun verifyAbi() = NativeAbi.verify(8) { word -> rffi_abi_identity(word.toUInt()).toInt() }

        fun create(registerBuiltins: Boolean = true): IosFfiRuntime {
            verifyAbi()
            val handle = rffi_runtime_create().toLong()
            check(handle != 0L) { "rffi_runtime_create returned 0" }
            if (registerBuiltins) {
                val rc = rffi_register_builtin_ops(handle.toULong()).toInt()
                if (rc != RffiProtocol.OK) {
                    rffi_runtime_close(handle.toULong())
                    error("rffi_register_builtin_ops failed with status=$rc")
                }
            }
            return IosFfiRuntime(handle, ownsHandle = true)
        }

        fun borrow(runtimeHandle: Long): IosFfiRuntime {
            verifyAbi()
            require(runtimeHandle != 0L) { "runtimeHandle must be non-zero" }
            return IosFfiRuntime(runtimeHandle, ownsHandle = false)
        }
    }
}
