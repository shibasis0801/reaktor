@file:Suppress("KotlinJniMissingFunction")

package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.interop.InteropRuntime
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-level Android JNI entrypoints into `libReaktorFFI.so`, registered from `RuntimeJni.cpp`'s
 * `JNI_OnLoad`. All transitions permit safepoints, including handler dispatch and resource retirement.
 */
@androidx.annotation.Keep
internal object AndroidFfiNative {
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("ReaktorFFI")
        NativeAbi.verify(if (android.os.Process.is64Bit()) 8 else 4, ::rffiAbiIdentity)
        true
    }.getOrDefault(false)

    @JvmStatic
    external fun rffiAbiIdentity(word: Int): Int

    @JvmStatic
    external fun rffiRuntimeCreate(): Long

    @JvmStatic
    external fun rffiRuntimeClose(rtHandle: Long): Int

    @JvmStatic
    external fun rffiRegisterBuiltins(rtHandle: Long): Int

    @JvmStatic
    external fun rffiCallSyncDirect(
        rtHandle: Long,
        opId: Int,
        req: ByteBuffer,
        reqLen: Int,
        resp: ByteBuffer,
        respCap: Int,
    ): Int

    @JvmStatic
    external fun rffiVerifyStructDirect(buffer: ByteBuffer, len: Int): Int

    @JvmStatic
    external fun rffiShmGetFd(chPtr: Long): Int

    @JvmStatic
    external fun rffiShmMappedSize(chPtr: Long): Long

    @JvmStatic
    external fun rffiCallSyncBytes(
        rtHandle: Long,
        opId: Int,
        req: ByteArray,
        reqOff: Int,
        reqLen: Int,
        resp: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int

    @JvmStatic
    external fun rffiShmCreate(name: String, ringEntries: Int, arenaBytes: Int): Long

    @JvmStatic
    external fun rffiShmAttach(name: String): Long

    @JvmStatic
    external fun rffiShmCreateFd(label: String, ringEntries: Int, arenaBytes: Int): Long

    @JvmStatic
    external fun rffiShmAttachFd(fd: Int): Long

    @JvmStatic
    external fun rffiShmIdentity(chPtr: Long): ByteArray?

    @JvmStatic
    external fun rffiShmAttachVerified(fd: Int, identity: ByteArray): Long

    @JvmStatic
    external fun rffiShmClose(chPtr: Long, unlinkFile: Boolean)

    @JvmStatic
    external fun rffiShmSendFd(unixSockFd: Int, fdToSend: Int): Int

    @JvmStatic
    external fun rffiShmRecvFd(unixSockFd: Int): Int

    @JvmStatic
    external fun rffiShmCallDirect(
        chPtr: Long,
        opId: Int,
        req: ByteBuffer,
        reqLen: Int,
        resp: ByteBuffer,
        respCap: Int,
        spinIters: Int,
        timeoutNs: Long,
    ): Int

    @JvmStatic
    external fun rffiShmCallBytes(
        chPtr: Long,
        opId: Int,
        req: ByteArray,
        reqOff: Int,
        reqLen: Int,
        resp: ByteArray,
        respOff: Int,
        respCap: Int,
        spinIters: Int,
        timeoutNs: Long,
    ): Int

    @JvmStatic
    external fun rffiShmServeOnce(
        chPtr: Long,
        rtHandle: Long,
        spinIters: Int,
        sleepTimeoutUs: Int,
    ): Int
}

/**
 * Tier-1 Same-Process Android ART <-> C++23 runtime using ordinary JNI
 * into `libReaktorFFI.so`.
 *
 * Implements [NativeFfiRuntime] so any `reaktor-service` `Service` can run over [InProcessFfiLink]
 * on Android, and exposes zero-copy [callSyncDirect] over `DirectByteBuffer` slabs
 * as well as [attachTo] for sharing native state with a Hermes [InteropRuntime].
 */
class AndroidFfiRuntime private constructor(
    val runtimeHandle: Long,
    private val ownsHandle: Boolean,
) : NativeFfiRuntime, AutoCloseable {
    private val closed = AtomicBoolean(false)

    private fun checkOpen() {
        check(!closed.get()) { "AndroidFfiRuntime is closed" }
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
        require(reqOff >= 0 && reqLen >= 0 && reqOff <= reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(respOff >= 0 && respCap >= 0 && respOff <= respDst.size - respCap) {
            "Invalid response slice: off=$respOff cap=$respCap size=${respDst.size}"
        }
        return AndroidFfiNative.rffiCallSyncBytes(
            runtimeHandle,
            opId,
            reqBytes,
            reqOff,
            reqLen,
            respDst,
            respOff,
            respCap,
        )
    }

    /** The JNI arguments keep both sliced direct buffers reachable until the handler returns. */
    fun callSyncDirect(
        opId: Int,
        reqBuffer: ByteBuffer,
        reqLen: Int,
        respBuffer: ByteBuffer,
        respCap: Int,
    ): Int {
        checkOpen()
        require(reqBuffer.isDirect && respBuffer.isDirect) { "callSyncDirect requires direct ByteBuffers" }
        require(!respBuffer.isReadOnly && reqLen in 0..reqBuffer.remaining() && respCap in 0..respBuffer.remaining())
        return AndroidFfiNative.rffiCallSyncDirect(runtimeHandle, opId, reqBuffer.slice(), reqLen, respBuffer.slice(), respCap)
    }

    fun verifyStructDirect(buffer: ByteBuffer, length: Int = buffer.remaining()): Int {
        checkOpen()
        require(buffer.isDirect && length in 0..buffer.remaining())
        return AndroidFfiNative.rffiVerifyStructDirect(buffer.slice(), length)
    }

    /** Shares this native runtime handle with an [InteropRuntime] (Hermes `ReaktorFFI` bridge). */
    fun attachTo(interopRuntime: InteropRuntime) {
        checkOpen()
        interopRuntime.attachRffiRuntime(runtimeHandle)
    }

    private var drained = false

    @Synchronized
    override fun close() {
        if (drained) return
        closed.set(true)
        if (ownsHandle) {
            val rc = AndroidFfiNative.rffiRuntimeClose(runtimeHandle)
            check(rc == RffiProtocol.OK || rc == RffiProtocol.ERR_CLOSED) {
                "rffi_runtime_close failed with status=$rc"
            }
        }
        drained = true
    }

    companion object {
        fun create(registerBuiltins: Boolean = true): AndroidFfiRuntime {
            check(AndroidFfiNative.isAvailable) { "libReaktorFFI.so is not available in this process" }
            val handle = AndroidFfiNative.rffiRuntimeCreate()
            check(handle != 0L) { "rffi_runtime_create returned 0" }
            if (registerBuiltins) {
                val rc = AndroidFfiNative.rffiRegisterBuiltins(handle)
                if (rc != RffiProtocol.OK) {
                    AndroidFfiNative.rffiRuntimeClose(handle)
                    error("rffi_register_builtin_ops failed with status=$rc")
                }
            }
            return AndroidFfiRuntime(handle, ownsHandle = true)
        }

        fun borrow(runtimeHandle: Long): AndroidFfiRuntime {
            check(AndroidFfiNative.isAvailable)
            require(runtimeHandle != 0L) { "runtimeHandle must be non-zero" }
            return AndroidFfiRuntime(runtimeHandle, ownsHandle = false)
        }
    }
}
