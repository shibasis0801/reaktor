package dev.shibasis.reaktor.ffi.tier2

import android.os.ParcelFileDescriptor
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.AndroidFfiNative
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.DirectCallHandle
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Tier-2 Same-Machine Android zero-copy shared-memory channel backed by `ASharedMemory_create`
 * (anonymous SELinux-compliant ashmem/memfd FD) or an explicit app-sandbox file path.
 *
 * Cross-process peers (Android `:service` processes or native daemons) receive the descriptor via
 * Binder (`ParcelFileDescriptor.dup(fd)`) or `LocalSocket` `SCM_RIGHTS` ([sendFd] / [recvFd]) and
 * attach using [attachFd].
 */
class AndroidShmChannel private constructor(
    private val nativePtr: Long,
    private val unlinkOnClose: Boolean,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val identity: ByteArray get() = checkNotNull(AndroidFfiNative.rffiShmIdentity(checkPtr()))
    val fd: Int get() = AndroidFfiNative.rffiShmGetFd(checkPtr())
    val mappedSize: Long get() = AndroidFfiNative.rffiShmMappedSize(checkPtr())

    private fun checkPtr(): Long {
        check(!closed.get()) { "AndroidShmChannel is closed" }
        return nativePtr
    }

    /** Duplicates the channel FD into an Android Binder-transferable [ParcelFileDescriptor]. */
    @Synchronized
    fun duplicateParcelFd(): ParcelFileDescriptor = ParcelFileDescriptor.fromFd(fd)

    fun callRaw(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int = 0,
        reqLen: Int = reqBytes.size - reqOff,
        respDst: ByteArray,
        respOff: Int = 0,
        respCap: Int = respDst.size - respOff,
        spinIters: Int = 4096,
        timeout: Duration = 30.seconds,
    ): Int = AndroidFfiNative.rffiShmCallBytes(
        checkPtr(),
        opId,
        reqBytes,
        reqOff,
        reqLen,
        respDst,
        respOff,
        respCap,
        spinIters,
        timeout.inWholeNanoseconds.coerceAtLeast(0L),
    )

    fun callDirect(
        opId: Int,
        reqBuffer: ByteBuffer,
        reqLen: Int,
        respBuffer: ByteBuffer,
        respCap: Int,
        spinIters: Int = 4096,
        timeout: Duration = 30.seconds,
    ): Int {
        require(reqBuffer.isDirect && respBuffer.isDirect) { "callDirect requires direct ByteBuffers" }
        require(!respBuffer.isReadOnly && reqLen in 0..reqBuffer.remaining() && respCap in 0..respBuffer.remaining())
        return AndroidFfiNative.rffiShmCallDirect(
            checkPtr(), opId, reqBuffer.slice(), reqLen, respBuffer.slice(), respCap, spinIters,
            timeout.inWholeNanoseconds.coerceAtLeast(0L),
        )
    }

    fun serveOnce(rtHandle: Long, spinIters: Int = 2048, sleepTimeoutUs: Int = 5000): Int =
        AndroidFfiNative.rffiShmServeOnce(checkPtr(), rtHandle, spinIters, sleepTimeoutUs)

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        AndroidFfiNative.rffiShmClose(nativePtr, unlinkOnClose)
    }

    companion object {
        /** Creates an anonymous `ASharedMemory_create` ring channel (SELinux-clean, zero `/tmp` dependency). */
        fun createAnonymous(
            label: String = "rffi_shm",
            ringEntries: Int = 256,
            arenaBytes: Int = 4 * 1024 * 1024,
        ): AndroidShmChannel {
            check(AndroidFfiNative.isAvailable) { "libReaktorFFI.so is not available" }
            val ptr = AndroidFfiNative.rffiShmCreateFd(label, ringEntries, arenaBytes)
            check(ptr != 0L) { "rffi_shm_create_fd failed for label=$label" }
            return AndroidShmChannel(ptr, unlinkOnClose = false)
        }

        /** Attaches to an existing `ASharedMemory` / `ParcelFileDescriptor` fd (duplicates internally). */
        fun attachFd(fd: Int): AndroidShmChannel {
            check(AndroidFfiNative.isAvailable) { "libReaktorFFI.so is not available" }
            val ptr = AndroidFfiNative.rffiShmAttachFd(fd)
            check(ptr != 0L) { "rffi_shm_attach_fd failed for fd=$fd" }
            return AndroidShmChannel(ptr, unlinkOnClose = false)
        }

        /** Compare the mapping nonce with the value delivered by the trusted Binder peer. */
        fun attachFd(fd: Int, expectedIdentity: ByteArray): AndroidShmChannel {
            require(expectedIdentity.size == 16)
            check(AndroidFfiNative.isAvailable)
            val ptr = AndroidFfiNative.rffiShmAttachVerified(fd, expectedIdentity)
            check(ptr != 0L) { "SHM identity mismatch or invalid descriptor" }
            return AndroidShmChannel(ptr, unlinkOnClose = false)
        }

        fun attachParcelFd(pfd: ParcelFileDescriptor, expectedIdentity: ByteArray): AndroidShmChannel =
            attachFd(pfd.fd, expectedIdentity)

        fun attachParcelFd(pfd: ParcelFileDescriptor): AndroidShmChannel = attachFd(pfd.fd)

        fun createFile(
            path: String,
            ringEntries: Int = 256,
            arenaBytes: Int = 4 * 1024 * 1024,
            unlinkOnClose: Boolean = true,
        ): AndroidShmChannel {
            check(AndroidFfiNative.isAvailable) { "libReaktorFFI.so is not available" }
            val ptr = AndroidFfiNative.rffiShmCreate(path, ringEntries, arenaBytes)
            check(ptr != 0L) { "rffi_shm_create failed for path=$path" }
            return AndroidShmChannel(ptr, unlinkOnClose = unlinkOnClose)
        }

        fun attachFile(path: String): AndroidShmChannel {
            check(AndroidFfiNative.isAvailable) { "libReaktorFFI.so is not available" }
            val ptr = AndroidFfiNative.rffiShmAttach(path)
            check(ptr != 0L) { "rffi_shm_attach failed for path=$path" }
            return AndroidShmChannel(ptr, unlinkOnClose = false)
        }

        fun sendFd(unixSockFd: Int, fdToSend: Int): Boolean =
            AndroidFfiNative.rffiShmSendFd(unixSockFd, fdToSend) == 0

        fun recvFd(unixSockFd: Int): Int = AndroidFfiNative.rffiShmRecvFd(unixSockFd)
    }
}

/**
 * Tier-2 Android `reaktor-service` [Link] over an [AndroidShmChannel] (`ASharedMemory` ring IPC).
 */
class AndroidShmIpcLink(
    val channel: AndroidShmChannel,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    private val spinIters: Int = 4096,
    private val initialSlabCap: Int = 65_536,
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    init {
        require(initialSlabCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(spinIters >= 0)
    }

    override val transport: String get() = "ffi-shm-android"
    override val supportsFastPath: Boolean get() = true

    override fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        if (!canFastDispatchSync(operation)) {
            throw UnsupportedOperationException(
                "Cannot invoke callSync on ${operation.id} while interceptors are active",
            )
        }
        return invokeShm(operation, request)
    }

    override fun <In, Out> directHandle(operation: Call<In, Out>): DirectCallHandle<In, Out>? {
        if (!canFastDispatchSync(operation)) return null
        val reqCodec = operation.requestBinary ?: return null
        val respCodec = operation.responseBinary ?: return null
        val mappedOpId = opIdMapper(operation)
        val scratch = ThreadLocal.withInitial { ByteArray(initialSlabCap) to ByteArray(initialSlabCap) }
        return DirectCallHandle(
            opId = operation.opId,
            slotIndex = operation.slotIndex,
            invoker = { req ->
                val (scratchReq, scratchResp) = scratch.get()!!
                val reqLen = reqCodec.encodeInto(req, scratchReq, 0)
                val n = channel.callRaw(
                    mappedOpId, scratchReq, 0, reqLen, scratchResp, 0, scratchResp.size, spinIters, deadline,
                )
                if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
                respCodec.decode(scratchResp, 0, n)
            },
            rawInvoker = { req, reqOff, reqLen, respDst, respOff ->
                val n = channel.callRaw(
                    mappedOpId,
                    req,
                    reqOff,
                    reqLen,
                    respDst,
                    respOff,
                    respDst.size - respOff,
                    spinIters,
                    deadline,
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
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidShmIpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidShmIpcLink")
        val reqBytes = reqCodec.encode(request)
        require(reqBytes.size <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val cap = initialSlabCap.coerceAtLeast(reqBytes.size + 1024).coerceAtMost(RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val respBuf = ByteArray(cap)
        val remaining = minOf(budget, deadline) - started.elapsedNow()
        val opId = opIdMapper(operation)
        val n = channel.callRaw(opId, reqBytes, 0, reqBytes.size, respBuf, 0, cap, spinIters, remaining)
        if (n < 0) throw RffiProtocol.toCallFailure(-n, operation.id)
        return respCodec.decode(respBuf, 0, n)
    }

    override fun close() {
        channel.close()
    }
}
