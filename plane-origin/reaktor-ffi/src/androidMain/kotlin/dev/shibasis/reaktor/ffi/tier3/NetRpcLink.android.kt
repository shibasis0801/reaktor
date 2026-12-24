package dev.shibasis.reaktor.ffi.tier3

import android.net.LocalSocket
import android.net.LocalSocketAddress
import dev.shibasis.reaktor.ffi.protocol.RffiFrame
import dev.shibasis.reaktor.ffi.protocol.RffiFrameDecoder
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.CreditWindow
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Stream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Android API 26+ Tier-3 multiplexed binary RFFI/1 client ([Link]).
 *
 * Works over dual-stack TCP sockets (`InetSocketAddress`, supporting IPv6/IPv4) OR Android
 * `android.net.LocalSocket` (abstract or filesystem Unix-domain IPC without JDK 21 APIs),
 * using a dedicated reader thread on an [ExecutorService] (zero Virtual Thread dependency).
 */
class AndroidNetRpcLink private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    val creditWindow: CreditWindow = CreditWindow(),
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    override val transport: String get() = "ffi-net-android"
    override val supportsFastPath: Boolean get() = true

    private class BoundedStreamInbox(
        val maxItems: Int,
        val maxBytes: Int,
        val subject: String,
    ) {
        val items: Channel<RffiFrame> = Channel(capacity = maxItems.coerceAtLeast(1))
        private val queuedBytes = AtomicLong(0L)
        private val endFrame = AtomicReference<RffiFrame?>(null)
        private val closed = AtomicBoolean(false)

        fun tryOfferItem(frame: RffiFrame): Boolean {
            if (closed.get()) return true
            val size = frame.payload.size.toLong()
            if (size > maxBytes.toLong()) {
                fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_BAD_FRAME, subject))
                return false
            }
            while (true) {
                val cur = queuedBytes.get()
                if (cur + size > maxBytes.toLong()) {
                    fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_BAD_FRAME, subject))
                    return false
                }
                if (queuedBytes.compareAndSet(cur, cur + size)) break
            }
            if (items.trySend(frame).isSuccess) return true
            queuedBytes.addAndGet(-size)
            if (!closed.get()) {
                fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_BAD_FRAME, subject))
                return false
            }
            return true
        }

        fun releaseBytes(size: Int) {
            if (size > 0) queuedBytes.addAndGet(-size.toLong())
        }

        fun complete(frame: RffiFrame) {
            if (closed.compareAndSet(false, true)) {
                endFrame.compareAndSet(null, frame)
                items.close()
            }
        }

        fun fail(error: Throwable) {
            if (closed.compareAndSet(false, true)) {
                items.close(error)
            }
        }

        fun terminalFrame(): RffiFrame? = endFrame.get()

        fun closeLocally() {
            if (closed.compareAndSet(false, true)) {
                items.close()
            }
        }
    }

    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val nextCallId = AtomicInteger(1)
    private val pendingUnary = ConcurrentHashMap<Int, CancellableContinuation<ByteArray>>()
    private val pendingStreams = ConcurrentHashMap<Int, BoundedStreamInbox>()
    private val readerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "reaktor-rffi-android-rx").apply { isDaemon = true }
    }

    init {
        readerExecutor.execute(::readLoop)
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeUnary(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeUnary(operation, exchange.request)

    override fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> = flow {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidNetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidNetRpcLink")
        val reqBytes = reqCodec.encode(exchange.request)
        val credits = creditWindow.maxItems.coerceAtLeast(1)
        val byteCredits = creditWindow.maxBytes.coerceAtLeast(1)
        val callId = nextCallId.getAndIncrement()
        val inbox = BoundedStreamInbox(credits, byteCredits, operation.id)
        pendingStreams[callId] = inbox
        try {
            sendFrame(RffiProtocol.KIND_OPEN, RffiProtocol.FLAG_CREDIT_FLOW, callId, operation.opId.toInt(), reqBytes)
            sendCredit(callId, credits, byteCredits)
            val lowWaterItems = (credits / 2).coerceAtLeast(1)
            val lowWaterBytes = (byteCredits / 2).coerceAtLeast(1)
            var consumedItems = 0
            var consumedBytes = 0
            while (true) {
                val immediate = inbox.items.tryReceive()
                val frame = if (immediate.isSuccess) {
                    immediate.getOrThrow()
                } else {
                    if (immediate.isClosed) {
                        immediate.exceptionOrNull()?.let { throw it }
                        break
                    }
                    if (consumedItems > 0) {
                        sendCredit(callId, consumedItems, consumedBytes)
                        consumedItems = 0
                        consumedBytes = 0
                    }
                    val next = inbox.items.receiveCatching()
                    if (next.isClosed) {
                        next.exceptionOrNull()?.let { throw it }
                        break
                    }
                    next.getOrThrow()
                }
                inbox.releaseBytes(frame.payload.size)
                emit(respCodec.decode(frame.payload, 0, frame.payload.size))
                consumedItems++
                consumedBytes += frame.payload.size
                if (consumedItems >= lowWaterItems || consumedBytes >= lowWaterBytes) {
                    sendCredit(callId, consumedItems, consumedBytes)
                    consumedItems = 0
                    consumedBytes = 0
                }
            }
            val end = inbox.terminalFrame()
            if (end != null && end.opIdOrStatus != RffiProtocol.OK) {
                throw RffiProtocol.toCallFailure(end.opIdOrStatus, operation.id)
            }
        } finally {
            if (pendingStreams.remove(callId, inbox) && !closed.get()) {
                try {
                    sendFrame(RffiProtocol.KIND_CANCEL, RffiProtocol.FLAG_NONE, callId, 0, RffiProtocol.EMPTY_BYTES)
                } catch (_: IOException) {
                } catch (_: IllegalStateException) {
                }
            }
            inbox.closeLocally()
        }
    }

    /** Sends a Cap'n Proto-style 1-RTT promise-pipelined chain of unary ops. */
    suspend fun callPipelineRaw(opIds: IntArray, firstRequest: ByteArray): ByteArray {
        require(opIds.isNotEmpty()) { "opIds must not be empty" }
        val callIds = IntArray(opIds.size) { nextCallId.getAndIncrement() }
        val finalCallId = callIds.last()
        return suspendCancellableCoroutine { cont ->
            pendingUnary[finalCallId] = cont
            cont.invokeOnCancellation { pendingUnary.remove(finalCallId) }
            try {
                synchronized(writeLock) {
                    for (i in opIds.indices) {
                        val frame = if (i == 0) {
                            RffiProtocol.encodeFrame(
                                kind = RffiProtocol.KIND_ASK,
                                flags = RffiProtocol.FLAG_NONE,
                                correlationId = callIds[i],
                                opIdOrStatus = opIds[i],
                                payload = firstRequest,
                            )
                        } else {
                            val ref = ByteArray(RffiProtocol.PROMISE_REF_BYTES)
                            RffiProtocol.putI32LE(ref, 0, callIds[i - 1])
                            RffiProtocol.putU16LE(ref, 4, 0xFFFF)
                            RffiProtocol.putU16LE(ref, 6, 0)
                            RffiProtocol.encodeFrame(
                                kind = RffiProtocol.KIND_ASK,
                                flags = RffiProtocol.FLAG_PIPELINED,
                                correlationId = callIds[i],
                                opIdOrStatus = opIds[i],
                                payload = ref,
                            )
                        }
                        output.write(frame)
                    }
                    output.flush()
                }
            } catch (e: IOException) {
                if (pendingUnary.remove(finalCallId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("Pipeline send failed: ${e.message}"))
                }
            } catch (e: IllegalStateException) {
                if (pendingUnary.remove(finalCallId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("Pipeline send failed: ${e.message}"))
                }
            }
        }
    }

    private suspend fun <In, Out> invokeUnary(operation: Call<In, Out>, request: In): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidNetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for AndroidNetRpcLink")
        val reqBytes = reqCodec.encode(request)
        val respBytes = sendUnaryRaw(opIdMapper(operation), reqBytes, operation.id)
        return respCodec.decode(respBytes, 0, respBytes.size)
    }

    private suspend fun sendUnaryRaw(opId: Int, reqBytes: ByteArray, subject: String): ByteArray {
        val callId = nextCallId.getAndIncrement()
        return suspendCancellableCoroutine { cont ->
            pendingUnary[callId] = cont
            cont.invokeOnCancellation { pendingUnary.remove(callId) }
            try {
                sendFrame(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_NONE, callId, opId, reqBytes)
            } catch (e: IOException) {
                if (pendingUnary.remove(callId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("$subject send failed: ${e.message}"))
                }
            } catch (e: IllegalStateException) {
                if (pendingUnary.remove(callId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("$subject send failed: ${e.message}"))
                }
            }
        }
    }

    private fun sendCredit(callId: Int, deltaItems: Int, deltaBytes: Int) {
        val payload = if (deltaBytes > 0) {
            ByteArray(CREDIT_PAYLOAD_BYTES).also { RffiProtocol.putI32LE(it, 0, deltaBytes) }
        } else {
            RffiProtocol.EMPTY_BYTES
        }
        sendFrame(RffiProtocol.KIND_CREDIT, RffiProtocol.FLAG_NONE, callId, deltaItems, payload)
    }

    private fun sendFrame(kind: Int, flags: Int, callId: Int, opIdOrStatus: Int, payload: ByteArray) {
        val encoded = RffiProtocol.encodeFrame(kind, flags, callId, opIdOrStatus, payload)
        synchronized(writeLock) {
            output.write(encoded)
            output.flush()
        }
    }

    private fun readLoop() {
        val decoder = RffiFrameDecoder()
        val chunk = ByteArray(16_384)
        try {
            while (!closed.get()) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                decoder.feed(chunk, 0, n) { frame -> dispatchFrame(frame) }
            }
        } catch (e: ContractDrift) {
            failAllPending(e)
            return
        } catch (e: IOException) {
            failAllPending(OutcomeUnknown("RFFI Android connection closed: ${e.message}"))
            return
        } catch (e: IllegalArgumentException) {
            failAllPending(OutcomeUnknown("RFFI Android connection closed: ${e.message}"))
            return
        }
        failAllPending(OutcomeUnknown("RFFI Android connection closed"))
    }

    private fun dispatchFrame(frame: RffiFrame) {
        when (frame.kind) {
            RffiProtocol.KIND_ANSWER -> {
                val cont = pendingUnary.remove(frame.correlationId) ?: return
                if (!cont.isActive) return
                if (frame.opIdOrStatus == RffiProtocol.OK) {
                    cont.resume(frame.payload)
                } else {
                    cont.resumeWithException(RffiProtocol.toCallFailure(frame.opIdOrStatus, "rffi-android"))
                }
            }
            RffiProtocol.KIND_ITEM -> {
                val inbox = pendingStreams[frame.correlationId] ?: return
                if (!inbox.tryOfferItem(frame)) {
                    pendingStreams.remove(frame.correlationId, inbox)
                    runCatching {
                        sendFrame(
                            RffiProtocol.KIND_CANCEL,
                            RffiProtocol.FLAG_NONE,
                            frame.correlationId,
                            0,
                            RffiProtocol.EMPTY_BYTES,
                        )
                    }
                }
            }
            RffiProtocol.KIND_END -> {
                val inbox = pendingStreams.remove(frame.correlationId) ?: return
                inbox.complete(frame)
            }
            RffiProtocol.KIND_PING -> {
                runCatching {
                    sendFrame(RffiProtocol.KIND_PONG, RffiProtocol.FLAG_NONE, frame.correlationId, 0, frame.payload)
                }
            }
        }
    }

    private fun failAllPending(error: Throwable) {
        for ((id, cont) in pendingUnary.entries) {
            if (pendingUnary.remove(id, cont) && cont.isActive) cont.resumeWithException(error)
        }
        for ((id, inbox) in pendingStreams.entries) {
            if (pendingStreams.remove(id, inbox)) inbox.fail(error)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { closeTransport() }
        failAllPending(OutcomeUnknown("AndroidNetRpcLink closed"))
        readerExecutor.shutdownNow()
    }

    companion object {
        private const val CREDIT_PAYLOAD_BYTES: Int = 8

        /** Connects over dual-stack IPv6/IPv4 TCP with `TCP_NODELAY`. */
        fun connectTcp(
            host: String,
            port: Int,
            connectTimeoutMs: Int = 5_000,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            creditWindow: CreditWindow = CreditWindow(),
            deadline: Duration = DefaultDeadline,
        ): AndroidNetRpcLink {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            return AndroidNetRpcLink(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                closeTransport = { socket.close() },
                opIdMapper = opIdMapper,
                creditWindow = creditWindow,
                deadline = deadline,
            )
        }

        /** Connects over Android's native `LocalSocket` (`ABSTRACT` or `FILESYSTEM` Unix-domain namespace). */
        fun connectLocalSocket(
            name: String,
            namespace: LocalSocketAddress.Namespace = LocalSocketAddress.Namespace.ABSTRACT,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            creditWindow: CreditWindow = CreditWindow(),
            deadline: Duration = DefaultDeadline,
        ): AndroidNetRpcLink {
            val socket = LocalSocket()
            socket.connect(LocalSocketAddress(name, namespace))
            return AndroidNetRpcLink(
                input = socket.inputStream,
                output = socket.outputStream,
                closeTransport = { socket.close() },
                opIdMapper = opIdMapper,
                creditWindow = creditWindow,
                deadline = deadline,
            )
        }
    }
}
