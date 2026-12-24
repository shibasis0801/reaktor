@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.ffi.tier2

import cnames.structs.rffi_shm_channel_t
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.IosFfiRuntime
import dev.shibasis.reaktor.native.rffi_shm_attach
import dev.shibasis.reaktor.native.rffi_shm_attach_fd
import dev.shibasis.reaktor.native.rffi_shm_attach_fd_verified
import dev.shibasis.reaktor.native.rffi_shm_identity
import dev.shibasis.reaktor.native.rffi_shm_base_ptr
import dev.shibasis.reaktor.native.rffi_shm_call_timeout
import dev.shibasis.reaktor.native.rffi_shm_close
import dev.shibasis.reaktor.native.rffi_shm_create
import dev.shibasis.reaktor.native.rffi_shm_create_fd
import dev.shibasis.reaktor.native.rffi_shm_get_fd
import dev.shibasis.reaktor.native.rffi_shm_serve_once
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.DirectCallHandle
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock

/**
 * Tier-2 Same-Machine iOS zero-copy shared-memory channel backed by `libReaktorFFI.a`.
 *
 * Attach duplicates the descriptor. Close defers unmapping until the last pinned operation returns.
 */
class IosShmChannel private constructor(
    private var handle: CPointer<rffi_shm_channel_t>?,
    private val unlinkOnClose: Boolean,
) : AutoCloseable {
    private val lock = NSLock()
    private var active = 0
    private var closing = false

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    private inline fun <T> pinned(block: (CPointer<rffi_shm_channel_t>) -> T): T {
        val current = locked {
            check(!closing) { "Channel closed" }
            checkNotNull(handle).also { active++ }
        }
        return try {
            block(current)
        } finally {
            val last = locked {
                active--
                detachIfIdle()
            }
            if (last != null) rffi_shm_close(last, if (unlinkOnClose) 1 else 0)
        }
    }

    private fun detachIfIdle(): CPointer<rffi_shm_channel_t>? =
        if (closing && active == 0) handle.also { handle = null } else null

    val identity: ByteArray get() = pinned { channel ->
        ByteArray(16).also { bytes ->
            bytes.usePinned { check(rffi_shm_identity(channel, it.addressOf(0).reinterpret()) == 0) }
        }
    }

    val fd: Int get() = pinned { rffi_shm_get_fd(it) }

    fun <T> withMapping(use: (CPointer<UByteVar>, Long) -> T): T = pinned { channel ->
        memScoped {
            val size = alloc<ULongVar>()
            val pointer = checkNotNull(rffi_shm_base_ptr(channel, size.ptr))
            use(pointer, size.value.toLong())
        }
    }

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
    ): Int = pinned { ch ->
        require(reqLen in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqOff in 0..reqBytes.size - reqLen)
        require(respCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && respOff in 0..respDst.size - respCap)
        require(spinIters >= 0)
        if (reqLen == 0) {
            return@pinned respDst.usePinned { respPin ->
                rffi_shm_call_timeout(
                    ch,
                    opId.toUInt(),
                    null,
                    0u,
                    if (respCap > 0) respPin.addressOf(respOff).reinterpret() else null,
                    respCap.toUInt(),
                    spinIters.toUInt(),
                    timeout.inWholeNanoseconds.coerceAtLeast(0L).toULong(),
                )
            }
        }
        reqBytes.usePinned { reqPin ->
            respDst.usePinned { respPin ->
                rffi_shm_call_timeout(
                    ch,
                    opId.toUInt(),
                    reqPin.addressOf(reqOff).reinterpret(),
                    reqLen.toUInt(),
                    if (respCap > 0) respPin.addressOf(respOff).reinterpret() else null,
                    respCap.toUInt(),
                    spinIters.toUInt(),
                    timeout.inWholeNanoseconds.coerceAtLeast(0L).toULong(),
                )
            }
        }
    }

    fun serveOnce(rtHandle: Long, spinIters: Int = 2048, sleepTimeoutUs: Int = 5000): Int = pinned {
        require(spinIters >= 0 && sleepTimeoutUs >= 0)
        rffi_shm_serve_once(it, rtHandle.toULong(), spinIters.toUInt(), sleepTimeoutUs.toUInt())
    }

    override fun close() {
        val current = locked {
            closing = true
            detachIfIdle()
        } ?: return
        rffi_shm_close(current, if (unlinkOnClose) 1 else 0)
    }

    companion object {
        /**
         * Resolves a shared channel path inside an Apple App Group container (suitable for host app
         * <-> Widget / Share / Network Extension zero-copy IPC).
         */
        fun appGroupPath(appGroupId: String, channelName: String): String {
            val container = NSFileManager.defaultManager
                .containerURLForSecurityApplicationGroupIdentifier(appGroupId)
                ?.path
                ?: error("App Group container unavailable for identifier=$appGroupId")
            val clean = channelName.trimStart('/')
            return "$container/rffi_shm_$clean.bin"
        }

        fun createFile(
            path: String,
            ringEntries: Int = 256,
            arenaBytes: Int = 4 * 1024 * 1024,
            unlinkOnClose: Boolean = true,
        ): IosShmChannel {
            require(ringEntries in 16..65536 && ringEntries.countOneBits() == 1)
            require(arenaBytes in 65536..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
            IosFfiRuntime.verifyAbi()
            val ptr = rffi_shm_create(path, ringEntries.toUInt(), arenaBytes.toUInt())
                ?: error("rffi_shm_create failed for path=$path")
            return IosShmChannel(ptr, unlinkOnClose = unlinkOnClose)
        }

        fun attachFile(path: String): IosShmChannel {
            IosFfiRuntime.verifyAbi()
            val ptr = rffi_shm_attach(path) ?: error("rffi_shm_attach failed for path=$path")
            return IosShmChannel(ptr, unlinkOnClose = false)
        }

        fun createAnonymous(
            label: String = "rffi_ios",
            ringEntries: Int = 256,
            arenaBytes: Int = 4 * 1024 * 1024,
        ): IosShmChannel {
            require(ringEntries in 16..65536 && ringEntries.countOneBits() == 1)
            require(arenaBytes in 65536..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
            IosFfiRuntime.verifyAbi()
            val ptr = rffi_shm_create_fd(label, ringEntries.toUInt(), arenaBytes.toUInt(), null)
                ?: error("rffi_shm_create_fd failed for label=$label")
            return IosShmChannel(ptr, unlinkOnClose = false)
        }

        fun attachFd(fd: Int, expectedIdentity: ByteArray): IosShmChannel {
            IosFfiRuntime.verifyAbi()
            require(expectedIdentity.size == 16)
            val channel = expectedIdentity.usePinned {
                rffi_shm_attach_fd_verified(fd, it.addressOf(0).reinterpret())
            }
            return IosShmChannel(checkNotNull(channel), unlinkOnClose = false)
        }

        fun attachFd(fd: Int): IosShmChannel {
            IosFfiRuntime.verifyAbi()
            val ptr = rffi_shm_attach_fd(fd) ?: error("rffi_shm_attach_fd failed for fd=$fd")
            return IosShmChannel(ptr, unlinkOnClose = false)
        }
    }
}

/**
 * Tier-2 iOS `reaktor-service` [Link] over [IosShmChannel].
 */
class IosShmIpcLink(
    val channel: IosShmChannel,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    private val spinIters: Int = 4096,
    private val initialSlabCap: Int = 65_536,
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    init {
        require(initialSlabCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(spinIters >= 0)
    }

    override val transport: String get() = "ffi-shm-ios"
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
        return DirectCallHandle(
            opId = operation.opId,
            slotIndex = operation.slotIndex,
            invoker = { req ->
                val scratchReq = ByteArray(initialSlabCap)
                val scratchResp = ByteArray(initialSlabCap)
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
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for IosShmIpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for IosShmIpcLink")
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
