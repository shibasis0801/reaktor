package dev.shibasis.reaktor.ffi.tier3

import dev.shibasis.reaktor.remote.lifecycle.GenerationDrain
import dev.shibasis.reaktor.remote.wire.Envelope
import dev.shibasis.reaktor.ffi.protocol.RffiFrame
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.ContractDrift
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Bidirectional RFFI/1 binary frame channel abstraction shared across:
 * - JDK 25 Unix Domain Sockets (`AF_UNIX` via [SocketChannelRffiFrameChannel])
 * - TCP sockets & stdio / pipe streams ([StreamRffiFrameChannel])
 */
interface RffiFrameChannel : AutoCloseable {
    fun readFrame(): RffiFrame?

    fun writeFrame(
        kind: Int,
        flags: Int,
        correlationId: Int,
        opIdOrStatus: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        offset: Int = 0,
        length: Int = payload.size - offset,
    )

    fun writeFrames(frames: List<RffiFrame>) {
        for (frame in frames) {
            writeFrame(frame.kind, frame.flags, frame.correlationId, frame.opIdOrStatus, frame.payload)
        }
        flush()
    }

    fun flush()
}

/**
 * Multiplexed binary RFFI/1 frame channel backed by arbitrary JVM [InputStream]/[OutputStream]
 * (TCP sockets, process pipes, or in-memory test pipes).
 *
 * Uses a write-only lock so the reader thread and concurrent writers never block each other.
 */
class StreamRffiFrameChannel(
    input: InputStream,
    output: OutputStream,
    private val closeable: AutoCloseable? = null,
    private val maxPayloadBytes: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
    bufferSize: Int = 65_536,
) : RffiFrameChannel {
    private val bufferedIn = if (input is BufferedInputStream) input else BufferedInputStream(input, bufferSize)
    private val dataIn = DataInputStream(bufferedIn)
    private val bufferedOut = if (output is BufferedOutputStream) output else BufferedOutputStream(output, bufferSize)
    private val writeLock = Any()
    private val readHdr = ByteArray(RffiProtocol.HEADER_BYTES)
    private val writeHdr = ByteArray(RffiProtocol.HEADER_BYTES)

    override fun readFrame(): RffiFrame? {
        val first = bufferedIn.read()
        if (first < 0) return null
        readHdr[0] = first.toByte()
        dataIn.readFully(readHdr, 1, RffiProtocol.HEADER_BYTES - 1)
        val w0 = RffiProtocol.getI32LE(readHdr, 0)
        if (!RffiProtocol.isValidWord0(w0)) {
            throw ContractDrift("Invalid RFFI stream frame header word0=0x${w0.toUInt().toString(16)}", 502)
        }
        val correlationId = RffiProtocol.getI32LE(readHdr, 4)
        val opIdOrStatus = RffiProtocol.getI32LE(readHdr, 8)
        val len = RffiProtocol.getI32LE(readHdr, 12)
        if (len < 0 || len > maxPayloadBytes) {
            throw ContractDrift("Invalid RFFI stream payload length=$len", 502)
        }
        val payload = if (len == 0) RffiProtocol.EMPTY_BYTES else ByteArray(len).also { dataIn.readFully(it) }
        return RffiFrame(RffiProtocol.kindOf(w0), RffiProtocol.flagsOf(w0), correlationId, opIdOrStatus, payload)
    }

    override fun writeFrame(
        kind: Int,
        flags: Int,
        correlationId: Int,
        opIdOrStatus: Int,
        payload: ByteArray,
        offset: Int,
        length: Int,
    ) {
        synchronized(writeLock) {
            RffiProtocol.writeHeader(writeHdr, 0, kind, flags, correlationId, opIdOrStatus, length)
            bufferedOut.write(writeHdr)
            if (length > 0) bufferedOut.write(payload, offset, length)
            bufferedOut.flush()
        }
    }

    override fun writeFrames(frames: List<RffiFrame>) {
        synchronized(writeLock) {
            for (frame in frames) {
                RffiProtocol.writeHeader(
                    writeHdr,
                    0,
                    frame.kind,
                    frame.flags,
                    frame.correlationId,
                    frame.opIdOrStatus,
                    frame.payload.size,
                )
                bufferedOut.write(writeHdr)
                if (frame.payload.isNotEmpty()) bufferedOut.write(frame.payload)
            }
            bufferedOut.flush()
        }
    }

    override fun flush() {
        synchronized(writeLock) {
            bufferedOut.flush()
        }
    }

    override fun close() {
        runCatching { closeable?.close() }
        runCatching { bufferedIn.close() }
        runCatching { bufferedOut.close() }
    }
}

/**
 * Zero-copy-friendly NIO [SocketChannel] RFFI/1 frame channel supporting both JDK 25
 * Unix Domain Sockets (`StandardProtocolFamily.UNIX`) and TCP channels.
 *
 * Uses a single reusable 64 KiB read buffer on the reader thread and single-syscall batched
 * or gathering writes under a short write-only lock.
 */
class SocketChannelRffiFrameChannel(
    val channel: SocketChannel,
    private val maxPayloadBytes: Int = RffiProtocol.MAX_FRAME_PAYLOAD_BYTES,
    bufferSize: Int = 65_536,
) : RffiFrameChannel {
    private val readBuf: ByteBuffer = ByteBuffer.allocate(bufferSize).order(ByteOrder.LITTLE_ENDIAN).apply { limit(0) }
    private val writeLock = Any()
    private val writeBuf: ByteBuffer = ByteBuffer.allocate(bufferSize).order(ByteOrder.LITTLE_ENDIAN)
    private val gatherHdr: ByteBuffer = ByteBuffer.allocate(RffiProtocol.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    override fun readFrame(): RffiFrame? {
        if (!ensureReadable(RffiProtocol.HEADER_BYTES)) return null
        val w0 = readBuf.getInt()
        val correlationId = readBuf.getInt()
        val opIdOrStatus = readBuf.getInt()
        val len = readBuf.getInt()
        if (!RffiProtocol.isValidWord0(w0)) {
            throw ContractDrift("Invalid RFFI channel frame header word0=0x${w0.toUInt().toString(16)}", 502)
        }
        if (len < 0 || len > maxPayloadBytes) {
            throw ContractDrift("Invalid RFFI channel payload length=$len", 502)
        }
        val payload = if (len == 0) {
            RffiProtocol.EMPTY_BYTES
        } else {
            val out = ByteArray(len)
            var copied = minOf(len, readBuf.remaining())
            if (copied > 0) readBuf.get(out, 0, copied)
            if (copied < len) {
                val dst = ByteBuffer.wrap(out, copied, len - copied)
                while (dst.hasRemaining()) {
                    val n = channel.read(dst)
                    if (n < 0) throw EOFException("Truncated RFFI payload (expected $len, got ${dst.position()})")
                }
            }
            out
        }
        return RffiFrame(RffiProtocol.kindOf(w0), RffiProtocol.flagsOf(w0), correlationId, opIdOrStatus, payload)
    }

    private fun ensureReadable(required: Int): Boolean {
        if (readBuf.remaining() >= required) return true
        readBuf.compact()
        while (readBuf.position() < required) {
            val n = channel.read(readBuf)
            if (n < 0) {
                if (readBuf.position() == 0) {
                    readBuf.flip()
                    return false
                }
                throw EOFException("Truncated RFFI header (${readBuf.position()} bytes)")
            }
        }
        readBuf.flip()
        return true
    }

    override fun writeFrame(
        kind: Int,
        flags: Int,
        correlationId: Int,
        opIdOrStatus: Int,
        payload: ByteArray,
        offset: Int,
        length: Int,
    ) {
        synchronized(writeLock) {
            val total = RffiProtocol.HEADER_BYTES + length
            if (total <= writeBuf.capacity()) {
                writeBuf.clear()
                putHeader(writeBuf, kind, flags, correlationId, opIdOrStatus, length)
                if (length > 0) writeBuf.put(payload, offset, length)
                writeBuf.flip()
                writeFully(writeBuf)
            } else {
                gatherHdr.clear()
                putHeader(gatherHdr, kind, flags, correlationId, opIdOrStatus, length)
                gatherHdr.flip()
                val bodyBuf = ByteBuffer.wrap(payload, offset, length)
                val pair = arrayOf(gatherHdr, bodyBuf)
                while (gatherHdr.hasRemaining() || bodyBuf.hasRemaining()) {
                    channel.write(pair)
                }
            }
        }
    }

    override fun writeFrames(frames: List<RffiFrame>) {
        if (frames.isEmpty()) return
        synchronized(writeLock) {
            writeBuf.clear()
            for (frame in frames) {
                val total = RffiProtocol.HEADER_BYTES + frame.payload.size
                if (total > writeBuf.remaining() && writeBuf.position() > 0) {
                    writeBuf.flip()
                    writeFully(writeBuf)
                    writeBuf.clear()
                }
                if (total <= writeBuf.capacity()) {
                    putHeader(writeBuf, frame.kind, frame.flags, frame.correlationId, frame.opIdOrStatus, frame.payload.size)
                    if (frame.payload.isNotEmpty()) writeBuf.put(frame.payload)
                } else {
                    gatherHdr.clear()
                    putHeader(gatherHdr, frame.kind, frame.flags, frame.correlationId, frame.opIdOrStatus, frame.payload.size)
                    gatherHdr.flip()
                    val bodyBuf = ByteBuffer.wrap(frame.payload)
                    val pair = arrayOf(gatherHdr, bodyBuf)
                    while (gatherHdr.hasRemaining() || bodyBuf.hasRemaining()) {
                        channel.write(pair)
                    }
                }
            }
            if (writeBuf.position() > 0) {
                writeBuf.flip()
                writeFully(writeBuf)
            }
        }
    }

    override fun flush() {
        // SocketChannel writes directly to the kernel socket buffer.
    }

    override fun close() {
        runCatching { channel.close() }
    }

    private fun putHeader(buf: ByteBuffer, kind: Int, flags: Int, correlationId: Int, opIdOrStatus: Int, payloadLen: Int) {
        buf.putInt(RffiProtocol.packWord0(kind, flags))
        buf.putInt(correlationId)
        buf.putInt(opIdOrStatus)
        buf.putInt(payloadLen)
    }

    private fun writeFully(buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }
}

/**
 * JDK 25 Unix Domain Socket (`AF_UNIX`) listener for RFFI/1 binary framed IPC.
 *
 * Enforces owner-only `0700` parent directory and `0600` socket file permissions by default
 * and removes the socket path on [close].
 */
class UnixDomainRffiServer(
    val socketPath: Path,
    ownerOnly: Boolean = true,
) : AutoCloseable {
    private val serverChannel: ServerSocketChannel

    init {
        val parent = socketPath.toAbsolutePath().parent
        val supportsPosix = parent?.let {
            Files.getFileStore(if (Files.exists(it)) it else it.root).supportsFileAttributeView(PosixFileAttributeView::class.java)
        } ?: false
        if (parent != null) {
            if (!Files.isDirectory(parent)) {
                if (ownerOnly && supportsPosix) {
                    Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                } else {
                    Files.createDirectories(parent)
                }
            } else if (ownerOnly && supportsPosix) {
                // Tighten existing directory permissions before binding so the socket cannot be raced during bind().
                runCatching {
                    val perms = Files.getPosixFilePermissions(parent)
                    if (perms.any { it.name.startsWith("OTHERS_") || it.name.startsWith("GROUP_") }) {
                        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
                    }
                }
            }
        }
        Files.deleteIfExists(socketPath)
        serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            serverChannel.bind(UnixDomainSocketAddress.of(socketPath))
            if (ownerOnly && supportsPosix) {
                Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"))
            }
        } catch (failure: Throwable) {
            runCatching { serverChannel.close() }
            runCatching { Files.deleteIfExists(socketPath) }
            throw failure
        }
    }

    val isOpen: Boolean get() = serverChannel.isOpen

    fun accept(): SocketChannelRffiFrameChannel = SocketChannelRffiFrameChannel(serverChannel.accept())

    override fun close() {
        runCatching { serverChannel.close() }
        runCatching { Files.deleteIfExists(socketPath) }
    }
}

/**
 * JDK 25 Unix Domain Socket (`AF_UNIX`) client connector for RFFI/1 binary framed IPC.
 */
object UnixDomainRffiClient {
    fun connect(socketPath: Path): SocketChannelRffiFrameChannel {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            channel.connect(UnixDomainSocketAddress.of(socketPath))
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            throw failure
        }
        return SocketChannelRffiFrameChannel(channel)
    }
}

/**
 * Blocking stream handle receiving `KIND_ITEM` chunks until `KIND_END` on a multiplexed connection.
 */
class RffiStreamSubscription internal constructor(
    val correlationId: Int,
    private val subject: String,
    private val onCancel: (Int) -> Unit,
    private val maxItems: Int = DEFAULT_STREAM_MAX_ITEMS,
    private val maxBytes: Int = DEFAULT_STREAM_MAX_BYTES,
) : AutoCloseable {
    private sealed interface Entry {
        data class Item(val payload: ByteArray) : Entry
        data class End(val status: Int, val payload: ByteArray) : Entry
        data class Error(val failure: Throwable) : Entry
    }

    private val queue = LinkedBlockingQueue<Entry>(maxItems.coerceAtLeast(1) + 1)
    private val queuedItems = AtomicInteger(0)
    private val queuedBytes = AtomicLong(0L)
    private val done = AtomicBoolean(false)

    internal fun offerItem(payload: ByteArray): Boolean {
        if (done.get()) return true
        val size = payload.size.toLong()
        if (!reserveCapacity(size)) {
            fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_BACKPRESSURED, subject))
            onCancel(correlationId)
            return false
        }
        if (queue.offer(Entry.Item(payload))) return true
        queuedItems.decrementAndGet()
        queuedBytes.addAndGet(-size)
        if (!done.get()) {
            fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_BACKPRESSURED, subject))
            onCancel(correlationId)
            return false
        }
        return true
    }

    internal fun complete(status: Int, payload: ByteArray) {
        if (done.compareAndSet(false, true)) {
            queue.offer(Entry.End(status, payload))
        }
    }

    internal fun fail(failure: Throwable) {
        if (done.compareAndSet(false, true)) {
            if (!queue.offer(Entry.Error(failure))) {
                queue.clear()
                queuedItems.set(0)
                queuedBytes.set(0L)
                queue.offer(Entry.Error(failure))
            }
        }
    }

    /**
     * Reads the next stream chunk, returning `null` when the stream ends cleanly with [RffiProtocol.OK].
     */
    fun next(timeoutMillis: Long = 30_000): ByteArray? {
        val entry = queue.poll(timeoutMillis, TimeUnit.MILLISECONDS)
            ?: throw RffiProtocol.toCallFailure(RffiProtocol.ERR_TIMEOUT, subject)
        return when (entry) {
            is Entry.Item -> {
                queuedItems.decrementAndGet()
                queuedBytes.addAndGet(-entry.payload.size.toLong())
                entry.payload
            }
            is Entry.End -> if (entry.status == RffiProtocol.OK) null else throw RffiProtocol.toCallFailure(entry.status, subject)
            is Entry.Error -> throw entry.failure
        }
    }

    fun readAll(timeoutMillis: Long = 30_000): List<ByteArray> = buildList {
        while (true) {
            val chunk = next(timeoutMillis) ?: break
            add(chunk)
        }
    }

    fun cancel() {
        if (done.compareAndSet(false, true)) {
            if (!queue.offer(Entry.End(RffiProtocol.OK, RffiProtocol.EMPTY_BYTES))) {
                queue.clear()
                queuedItems.set(0)
                queuedBytes.set(0L)
                queue.offer(Entry.End(RffiProtocol.OK, RffiProtocol.EMPTY_BYTES))
            }
            onCancel(correlationId)
        }
    }

    override fun close() = cancel()

    private fun reserveCapacity(size: Long): Boolean {
        if (size > maxBytes.toLong()) return false
        while (true) {
            val curItems = queuedItems.get()
            if (curItems >= maxItems) return false
            if (queuedItems.compareAndSet(curItems, curItems + 1)) break
        }
        while (true) {
            val curBytes = queuedBytes.get()
            if (curBytes + size > maxBytes.toLong()) {
                queuedItems.decrementAndGet()
                return false
            }
            if (queuedBytes.compareAndSet(curBytes, curBytes + size)) return true
        }
    }

    companion object {
        const val DEFAULT_STREAM_MAX_ITEMS: Int = 64
        const val DEFAULT_STREAM_MAX_BYTES: Int = 4 * 1024 * 1024
    }
}

/**
 * Concurrent multiplexed RFFI/1 connection sharing a single [RffiFrameChannel] across
 * arbitrarily many concurrent JVM threads/coroutines with zero head-of-line blocking.
 *
 * Demultiplexes out-of-order `KIND_ANSWER` replies, `KIND_ITEM`/`KIND_END` streams,
 * `KIND_PONG` heartbeats, and server-pushed `KIND_EVENT` frames by `correlationId`.
 */
class RffiMultiplexedConnection(
    private val channel: RffiFrameChannel,
    name: String = "rffi-mux",
    private val onRequest: ((RffiFrame, RffiMultiplexedConnection) -> Unit)? = null,
) : AutoCloseable {
    private sealed interface FlowEntry {
        data class Item(val payload: ByteArray, val flags: Int) : FlowEntry
        data class End(val status: Int, val payload: ByteArray) : FlowEntry
        data class Error(val failure: Throwable) : FlowEntry
    }

    private class BoundedFlowInbox(
        val maxItems: Int,
        val maxBytes: Int,
        val creditControlled: Boolean,
        val subject: String,
    ) {
        val items: Channel<FlowEntry.Item> = Channel(capacity = maxItems.coerceAtLeast(1))
        private val queuedBytes = AtomicLong(0L)
        private val terminal = AtomicReference<FlowEntry?>(null)
        private val closed = AtomicBoolean(false)

        fun tryOfferItem(payload: ByteArray, flags: Int): Boolean {
            if (closed.get()) return true
            val size = payload.size.toLong()
            if (!reserveBytes(size)) {
                overflow()
                return false
            }
            if (items.trySend(FlowEntry.Item(payload, flags)).isSuccess) return true
            queuedBytes.addAndGet(-size)
            if (!closed.get()) {
                overflow()
                return false
            }
            return true
        }

        fun releaseBytes(size: Int) {
            if (size > 0) queuedBytes.addAndGet(-size.toLong())
        }

        fun complete(status: Int, payload: ByteArray) {
            if (closed.compareAndSet(false, true)) {
                terminal.compareAndSet(null, FlowEntry.End(status, payload))
                items.close()
            }
        }

        fun fail(failure: Throwable) {
            if (closed.compareAndSet(false, true)) {
                terminal.compareAndSet(null, FlowEntry.Error(failure))
                items.close(failure)
            }
        }

        fun terminalOutcome(): FlowEntry? = terminal.get()

        fun closeLocally() {
            if (closed.compareAndSet(false, true)) {
                items.close()
            }
        }

        private fun reserveBytes(size: Long): Boolean {
            if (size > maxBytes.toLong()) return false
            while (true) {
                val cur = queuedBytes.get()
                if (cur + size > maxBytes.toLong()) return false
                if (queuedBytes.compareAndSet(cur, cur + size)) return true
            }
        }

        private fun overflow() {
            val code = if (creditControlled) RffiProtocol.ERR_BAD_FRAME else RffiProtocol.ERR_BACKPRESSURED
            fail(RffiProtocol.toCallFailure(code, subject))
        }
    }

    private class Incoming(val terminal: Int)
    private val admission = GenerationDrain()
    private val incoming = ConcurrentHashMap<Int, Incoming>()
    private val handlers = AtomicInteger()
    private val nextCorrelationId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<RffiFrame>>()
    private val streams = ConcurrentHashMap<Int, RffiStreamSubscription>()
    private val flowStreams = ConcurrentHashMap<Int, BoundedFlowInbox>()
    private val eventListeners = CopyOnWriteArrayList<(RffiFrame) -> Unit>()
    private val closed = AtomicBoolean(false)
    private val requestExecutor: ExecutorService? = if (onRequest != null) {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "$name-worker").apply { isDaemon = true }
        }
    } else {
        null
    }

    val isClosed: Boolean get() = closed.get()
    val inFlightCount: Int get() = pending.size + streams.size + flowStreams.size + admission.active
    val accepting: Boolean get() = !closed.get() && admission.accepting

    /** Stop new work in both directions. Keep the reader alive for terminal replies and cancellation. */
    fun drain(timeoutMillis: Long): Boolean {
        admission.cutoff()
        val started = System.nanoTime()
        val budget = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        while (inFlightCount != 0 || handlers.get() != 0) {
            if (System.nanoTime() - started >= budget || Thread.currentThread().isInterrupted) return false
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000)
        }
        return true
    }

    private val readerThread = Thread({ readLoop() }, "$name-reader").apply {
        isDaemon = true
        start()
    }

    fun allocateCorrelationId(): Int {
        while (true) {
            val id = nextCorrelationId.getAndIncrement()
            if (id != 0) return id
        }
    }

    fun callAsync(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ): CompletableFuture<RffiFrame> {
        val cid = allocateCorrelationId()
        val future = CompletableFuture<RffiFrame>()
        future.whenComplete { _, _ ->
            if (pending.remove(cid, future) && future.isCancelled) cancelStream(cid)
        }
        pending[cid] = future
        if (!accepting) {
            pending.remove(cid, future)
            future.completeExceptionally(RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, "op#$opId"))
            return future
        }
        try {
            channel.writeFrame(RffiProtocol.KIND_ASK, flags, cid, opId, payload)
        } catch (failure: Throwable) {
            pending.remove(cid, future)
            future.completeExceptionally(wrapTransportError(failure, "op#$opId"))
        }
        return future
    }

    fun callNamedAsync(
        operation: String,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ): CompletableFuture<RffiFrame> =
        callAsync(
            opId = dev.shibasis.reaktor.service.contract.fnv1a32(operation).toInt(),
            payload = RffiProtocol.encodeNamedPayload(operation, payload),
            flags = flags or RffiProtocol.FLAG_NAMED_OP,
        )

    fun call(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        timeoutMillis: Long = 30_000,
        flags: Int = RffiProtocol.FLAG_NONE,
        subject: String = "op#$opId",
    ): ByteArray {
        val frame = awaitFuture(callAsync(opId, payload, flags), timeoutMillis, subject)
        return extractAnswerPayload(frame, subject)
    }

    fun callNamed(
        operation: String,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        timeoutMillis: Long = 30_000,
        flags: Int = RffiProtocol.FLAG_NONE,
    ): ByteArray {
        val frame = awaitFuture(callNamedAsync(operation, payload, flags), timeoutMillis, operation)
        return extractAnswerPayload(frame, operation)
    }

    suspend fun callSuspend(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
        subject: String = "op#$opId",
    ): ByteArray {
        val frame = awaitFutureSuspend(callAsync(opId, payload, flags), subject)
        return extractAnswerPayload(frame, subject)
    }

    suspend fun callNamedSuspend(
        operation: String,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ): ByteArray {
        val frame = awaitFutureSuspend(callNamedAsync(operation, payload, flags), operation)
        return extractAnswerPayload(frame, operation)
    }

    /**
     * 1-RTT Cap'n Proto-style promise pipelining over the shared multiplexed connection:
     * registers all hop correlation IDs, flushes all hops in a single burst, and routes each
     * reply by its correlation ID without blocking unrelated concurrent callers.
     */
    fun callPipeline(
        opIds: IntArray,
        firstRequest: ByteArray,
        timeoutMillis: Long = 30_000,
        subject: String = "pipeline",
    ): ByteArray {
        require(opIds.isNotEmpty()) { "opIds must not be empty" }
        val frames = ArrayList<RffiFrame>(opIds.size)
        val futures = ArrayList<CompletableFuture<RffiFrame>>(opIds.size)
        var prevCid = 0

        for (i in opIds.indices) {
            val cid = allocateCorrelationId()
            val future = CompletableFuture<RffiFrame>()
            future.whenComplete { _, _ ->
                if (pending.remove(cid, future) && future.isCancelled) cancelStream(cid)
            }
            pending[cid] = future
            futures.add(future)
            if (i == 0) {
                frames.add(RffiFrame(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_NONE, cid, opIds[i], firstRequest))
            } else {
                val ref = Envelope.wholeParent(prevCid)
                frames.add(RffiFrame(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_PIPELINED, cid, opIds[i], ref))
            }
            prevCid = cid
        }

        if (!accepting) {
            frames.forEach { pending.remove(it.correlationId) }
            throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, subject)
        }

        try {
            channel.writeFrames(frames)
        } catch (failure: Throwable) {
            frames.forEach { pending.remove(it.correlationId) }
            throw wrapTransportError(failure, subject)
        }

        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(1L))
        var finalFrame: RffiFrame? = null
        try {
            for (i in futures.indices) {
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(1L)
                val answer = awaitFuture(futures[i], remMs, subject)
                if (i == futures.lastIndex) finalFrame = answer
            }
        } finally {
            for (i in frames.indices) {
                pending.remove(frames[i].correlationId, futures[i])
            }
        }
        return extractAnswerPayload(finalFrame!!, subject)
    }

    fun openStream(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
        subject: String = "stream#$opId",
    ): RffiStreamSubscription {
        val cid = allocateCorrelationId()
        val sub = RffiStreamSubscription(cid, subject, onCancel = { cancelStream(it) })
        streams[cid] = sub
        if (!accepting) {
            streams.remove(cid)
            sub.fail(RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, subject))
            return sub
        }
        try {
            channel.writeFrame(RffiProtocol.KIND_OPEN, flags, cid, opId, payload)
        } catch (failure: Throwable) {
            streams.remove(cid)
            sub.fail(wrapTransportError(failure, subject))
        }
        return sub
    }

    fun openNamedStream(
        operation: String,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ): RffiStreamSubscription =
        openStream(
            opId = dev.shibasis.reaktor.service.contract.fnv1a32(operation).toInt(),
            payload = RffiProtocol.encodeNamedPayload(operation, payload),
            flags = flags or RffiProtocol.FLAG_NAMED_OP,
            subject = operation,
        )

    fun openStreamFlow(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
        subject: String = "stream#$opId",
        initialCredits: Int = 0,
        maxBytes: Int = 0,
    ): Flow<ByteArray> = openStreamFlowFramed(opId, payload, flags, subject, initialCredits, maxBytes).let { framed ->
        flow { framed.collect { emit(it.first) } }
    }

    /**
     * Opens a server stream yielding `(payload, frameFlags)` pairs with bounded item/byte inbox
     * and optional real `KIND_CREDIT` item + byte flow control.
     */
    fun openStreamFlowFramed(
        opId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
        subject: String = "stream#$opId",
        initialCredits: Int = 0,
        maxBytes: Int = 0,
    ): Flow<Pair<ByteArray, Int>> = flow {
        val cid = allocateCorrelationId()
        val creditControlled = initialCredits > 0
        val byteControlled = creditControlled && maxBytes > 0
        val boundedItems = if (creditControlled) initialCredits else RffiStreamSubscription.DEFAULT_STREAM_MAX_ITEMS
        val boundedBytes = if (maxBytes > 0) maxBytes else RffiStreamSubscription.DEFAULT_STREAM_MAX_BYTES
        val inbox = BoundedFlowInbox(boundedItems, boundedBytes, creditControlled, subject)
        flowStreams[cid] = inbox
        if (!accepting) {
            flowStreams.remove(cid)
            throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, subject)
        }
        val openFlags = if (creditControlled) flags or RffiProtocol.FLAG_CREDIT_FLOW else flags
        val lowWaterItems = (boundedItems / 2).coerceAtLeast(1)
        val lowWaterBytes = (boundedBytes / 2).coerceAtLeast(1)
        var consumedItems = 0
        var consumedBytes = 0
        var opened = false
        try {
            channel.writeFrame(RffiProtocol.KIND_OPEN, openFlags, cid, opId, payload)
            opened = true
            if (creditControlled) {
                sendCredit(cid, initialCredits, if (byteControlled) maxBytes else 0)
            }
            drainBoundedInbox(
                inbox = inbox,
                creditControlled = creditControlled,
                onItem = { item ->
                    emit(item.payload to item.flags)
                    consumedItems++
                    consumedBytes += item.payload.size
                },
                flushCredits = { force ->
                    if (creditControlled && consumedItems > 0 &&
                        (force || consumedItems >= lowWaterItems || (byteControlled && consumedBytes >= lowWaterBytes))
                    ) {
                        sendCredit(cid, consumedItems, if (byteControlled) consumedBytes else 0)
                        consumedItems = 0
                        consumedBytes = 0
                    }
                },
                subject = subject,
            )
        } catch (cancelled: CancellationException) {
            if (opened) cancelStream(cid)
            throw cancelled
        } catch (io: IOException) {
            if (opened) cancelStream(cid)
            throw wrapTransportError(io, subject)
        } finally {
            flowStreams.remove(cid)
            inbox.closeLocally()
        }
    }

    suspend fun callClientStream(
        opId: Int,
        items: Flow<ByteArray>,
        subject: String = "cstream#$opId",
    ): ByteArray {
        val cid = allocateCorrelationId()
        val future = CompletableFuture<RffiFrame>()
        future.whenComplete { _, _ ->
            if (pending.remove(cid, future) && future.isCancelled) cancelStream(cid)
        }
        pending[cid] = future
        if (!accepting) {
            pending.remove(cid, future)
            throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, subject)
        }
        var opened = false
        try {
            channel.writeFrame(RffiProtocol.KIND_OPEN, RffiProtocol.FLAG_CLIENT_STREAM, cid, opId, RffiProtocol.EMPTY_BYTES)
            opened = true
            items.collect { item ->
                channel.writeFrame(RffiProtocol.KIND_ITEM, RffiProtocol.FLAG_NONE, cid, RffiProtocol.OK, item)
            }
            channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, cid, RffiProtocol.OK, RffiProtocol.EMPTY_BYTES)
            val ans = awaitFutureSuspend(future, subject)
            return extractAnswerPayload(ans, subject)
        } catch (cancelled: CancellationException) {
            if (opened) cancelStream(cid)
            throw cancelled
        } catch (failure: Throwable) {
            if (opened) cancelStream(cid)
            throw failure
        } finally {
            pending.remove(cid, future)
        }
    }

    fun openBidiStreamFlow(
        opId: Int,
        requests: Flow<ByteArray>,
        subject: String = "bidi#$opId",
        initialCredits: Int = 0,
        maxBytes: Int = 0,
    ): Flow<Pair<ByteArray, Int>> = kotlinx.coroutines.flow.channelFlow {
        val frameCh = this@RffiMultiplexedConnection.channel
        val cid = allocateCorrelationId()
        val creditControlled = initialCredits > 0
        val byteControlled = creditControlled && maxBytes > 0
        val boundedItems = if (creditControlled) initialCredits else RffiStreamSubscription.DEFAULT_STREAM_MAX_ITEMS
        val boundedBytes = if (maxBytes > 0) maxBytes else RffiStreamSubscription.DEFAULT_STREAM_MAX_BYTES
        val inbox = BoundedFlowInbox(boundedItems, boundedBytes, creditControlled, subject)
        flowStreams[cid] = inbox
        if (!accepting) {
            flowStreams.remove(cid)
            throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CLOSED, subject)
        }
        val openFlags = RffiProtocol.FLAG_CLIENT_STREAM or (if (creditControlled) RffiProtocol.FLAG_CREDIT_FLOW else 0)
        val lowWaterItems = (boundedItems / 2).coerceAtLeast(1)
        val lowWaterBytes = (boundedBytes / 2).coerceAtLeast(1)
        var consumedItems = 0
        var consumedBytes = 0
        var writerJob: kotlinx.coroutines.Job? = null
        var opened = false
        try {
            frameCh.writeFrame(RffiProtocol.KIND_OPEN, openFlags, cid, opId, RffiProtocol.EMPTY_BYTES)
            opened = true
            if (creditControlled) {
                sendCredit(cid, initialCredits, if (byteControlled) maxBytes else 0)
            }
            writerJob = launch {
                try {
                    requests.collect { item ->
                        frameCh.writeFrame(RffiProtocol.KIND_ITEM, RffiProtocol.FLAG_NONE, cid, RffiProtocol.OK, item)
                    }
                    frameCh.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, cid, RffiProtocol.OK, RffiProtocol.EMPTY_BYTES)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    inbox.fail(failure)
                }
            }
            drainBoundedInbox(
                inbox = inbox,
                creditControlled = creditControlled,
                onItem = { item ->
                    send(item.payload to item.flags)
                    consumedItems++
                    consumedBytes += item.payload.size
                },
                flushCredits = { force ->
                    if (creditControlled && consumedItems > 0 &&
                        (force || consumedItems >= lowWaterItems || (byteControlled && consumedBytes >= lowWaterBytes))
                    ) {
                        sendCredit(cid, consumedItems, if (byteControlled) consumedBytes else 0)
                        consumedItems = 0
                        consumedBytes = 0
                    }
                },
                subject = subject,
            )
        } catch (cancelled: CancellationException) {
            if (opened) cancelStream(cid)
            throw cancelled
        } catch (failure: Throwable) {
            if (opened) cancelStream(cid)
            throw failure
        } finally {
            writerJob?.cancel()
            flowStreams.remove(cid)
            inbox.closeLocally()
        }
    }

    private suspend inline fun drainBoundedInbox(
        inbox: BoundedFlowInbox,
        creditControlled: Boolean,
        onItem: (FlowEntry.Item) -> Unit,
        flushCredits: (force: Boolean) -> Unit,
        subject: String,
    ) {
        while (true) {
            val immediate = inbox.items.tryReceive()
            val item = if (immediate.isSuccess) {
                immediate.getOrThrow()
            } else {
                if (immediate.isClosed) {
                    immediate.exceptionOrNull()?.let { throw it }
                    break
                }
                if (creditControlled) flushCredits(true)
                val next = inbox.items.receiveCatching()
                if (next.isClosed) {
                    next.exceptionOrNull()?.let { throw it }
                    break
                }
                next.getOrThrow()
            }
            inbox.releaseBytes(item.payload.size)
            onItem(item)
            if (creditControlled) flushCredits(false)
        }
        when (val outcome = inbox.terminalOutcome()) {
            is FlowEntry.End -> if (outcome.status != RffiProtocol.OK) {
                throw RffiProtocol.toCallFailure(outcome.status, subject)
            }
            is FlowEntry.Error -> throw outcome.failure
            else -> Unit
        }
    }

    fun sendCredit(correlationId: Int, deltaItems: Int, deltaBytes: Int = 0) {
        val payload = if (deltaBytes > 0) {
            ByteArray(CREDIT_PAYLOAD_BYTES).also { RffiProtocol.putI32LE(it, 0, deltaBytes) }
        } else {
            RffiProtocol.EMPTY_BYTES
        }
        channel.writeFrame(RffiProtocol.KIND_CREDIT, RffiProtocol.FLAG_NONE, correlationId, deltaItems, payload)
    }

    fun sendResponse(
        correlationId: Int,
        status: Int = RffiProtocol.OK,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        terminal(correlationId, RffiProtocol.KIND_ANSWER, flags, status, payload)
    }

    fun sendStreamItem(
        correlationId: Int,
        payload: ByteArray,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        val request = incoming[correlationId] ?: return
        synchronized(request) {
            if (incoming[correlationId] === request) {
                channel.writeFrame(RffiProtocol.KIND_ITEM, flags, correlationId, RffiProtocol.OK, payload)
            }
        }
    }

    fun sendStreamEnd(
        correlationId: Int,
        status: Int = RffiProtocol.OK,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        terminal(correlationId, RffiProtocol.KIND_END, flags, status, payload)
    }

    fun sendEvent(
        eventId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        correlationId: Int = 0,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        channel.writeFrame(RffiProtocol.KIND_EVENT, flags, correlationId, eventId, payload)
    }

    fun sendNamedEvent(
        topic: String,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        correlationId: Int = 0,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        channel.writeFrame(
            RffiProtocol.KIND_EVENT,
            flags or RffiProtocol.FLAG_NAMED_OP,
            correlationId,
            dev.shibasis.reaktor.service.contract.fnv1a32(topic).toInt(),
            RffiProtocol.encodeNamedPayload(topic, payload),
        )
    }

    fun onPushEvent(listener: (RffiFrame) -> Unit): AutoCloseable {
        eventListeners.add(listener)
        return AutoCloseable { eventListeners.remove(listener) }
    }

    fun ping(timeoutMillis: Long = 5_000): Boolean {
        val cid = allocateCorrelationId()
        val future = CompletableFuture<RffiFrame>()
        pending[cid] = future
        if (!accepting) {
            pending.remove(cid)
            return false
        }
        return try {
            channel.writeFrame(RffiProtocol.KIND_PING, RffiProtocol.FLAG_NONE, cid, 0, RffiProtocol.EMPTY_BYTES)
            val reply = future.get(timeoutMillis, TimeUnit.MILLISECONDS)
            reply.kind == RffiProtocol.KIND_PONG
        } catch (_: Throwable) {
            pending.remove(cid)
            false
        }
    }

    private fun cancelStream(correlationId: Int) {
        streams.remove(correlationId)
        flowStreams.remove(correlationId)?.closeLocally()
        if (!closed.get()) {
            runCatching {
                channel.writeFrame(RffiProtocol.KIND_CANCEL, RffiProtocol.FLAG_NONE, correlationId, 0, RffiProtocol.EMPTY_BYTES)
            }
        }
    }

    private fun readLoop() {
        var disconnectFailure: CallFailure? = null
        try {
            while (!closed.get()) {
                val frame = channel.readFrame() ?: break
                dispatchFrame(frame)
            }
        } catch (drift: ContractDrift) {
            disconnectFailure = drift
        } catch (_: IOException) {
            // Peer closed or local close() interrupted blocking read.
        } catch (unexpected: Throwable) {
            if (!closed.get()) {
                disconnectFailure = RffiProtocol.toCallFailure(RffiProtocol.ERR_DISCONNECTED, "rffi-mux")
            }
        } finally {
            val wasAlreadyClosed = closed.getAndSet(true)
            requestExecutor?.shutdownNow()
            val failure = disconnectFailure ?: RffiProtocol.toCallFailure(
                if (wasAlreadyClosed) RffiProtocol.ERR_OUTCOME_UNKNOWN else RffiProtocol.ERR_DISCONNECTED,
                "rffi-mux",
            )
            failAllInFlight(failure)
            runCatching { channel.close() }
        }
    }

    private fun terminal(id: Int, kind: Int, flags: Int, status: Int, payload: ByteArray) {
        val request = incoming[id] ?: return
        synchronized(request) {
            if (!incoming.remove(id, request)) return
            try {
                channel.writeFrame(kind, flags, id, status, payload)
            } finally {
                admission.leave()
            }
        }
    }

    private fun receiveRequest(frame: RffiFrame) {
        val id = frame.correlationId
        val cancel = frame.kind == RffiProtocol.KIND_CANCEL
        val handler = onRequest
        val executor = requestExecutor
        if (cancel) {
            val request = incoming[id] ?: return
            // Reserve the cancellation handler before the terminal write releases its admission.
            handlers.incrementAndGet()
            try {
                terminal(id, request.terminal, 0, RffiProtocol.ERR_OUTCOME_UNKNOWN, RffiProtocol.EMPTY_BYTES)
            } catch (failure: Throwable) {
                handlers.decrementAndGet()
                throw failure
            }
        } else {
            val unary = frame.kind == RffiProtocol.KIND_ASK ||
                frame.flags and RffiProtocol.FLAG_CLIENT_STREAM != 0 &&
                frame.flags and RffiProtocol.FLAG_CREDIT_FLOW == 0
            val kind = if (unary) RffiProtocol.KIND_ANSWER else RffiProtocol.KIND_END
            if (handler == null || executor == null || !admission.enter()) {
                channel.writeFrame(kind, 0, id, RffiProtocol.ERR_CLOSED, RffiProtocol.EMPTY_BYTES)
                return
            }
            if (incoming.putIfAbsent(id, Incoming(kind)) != null) {
                admission.leave()
                throw ContractDrift("Duplicate in-flight correlation id", 502)
            }
        }
        if (!cancel) handlers.incrementAndGet()
        try {
            checkNotNull(executor).execute {
                try {
                    if (cancel || incoming.containsKey(id)) checkNotNull(handler)(frame, this)
                } catch (_: Exception) {
                    if (cancel) return@execute
                    val request = incoming[id] ?: return@execute
                    terminal(id, request.terminal, 0, RffiProtocol.ERR_OUTCOME_UNKNOWN, RffiProtocol.EMPTY_BYTES)
                } finally {
                    handlers.decrementAndGet()
                }
            }
        } catch (failure: java.util.concurrent.RejectedExecutionException) {
            handlers.decrementAndGet()
            throw failure
        }
    }

    private fun dispatchFrame(frame: RffiFrame) {
        when (frame.kind) {
            RffiProtocol.KIND_ANSWER, RffiProtocol.KIND_PONG -> {
                pending.remove(frame.correlationId)?.complete(frame)
            }
            RffiProtocol.KIND_ITEM -> {
                val sub = streams[frame.correlationId]
                if (sub != null && !sub.offerItem(frame.payload)) {
                    streams.remove(frame.correlationId, sub)
                }
                val inbox = flowStreams[frame.correlationId]
                if (inbox != null && !inbox.tryOfferItem(frame.payload, frame.flags)) {
                    flowStreams.remove(frame.correlationId, inbox)
                    cancelStream(frame.correlationId)
                }
            }
            RffiProtocol.KIND_END -> {
                streams.remove(frame.correlationId)?.complete(frame.opIdOrStatus, frame.payload)
                flowStreams.remove(frame.correlationId)?.complete(frame.opIdOrStatus, frame.payload)
            }
            RffiProtocol.KIND_EVENT -> {
                for (listener in eventListeners) {
                    runCatching { listener(frame) }
                }
            }
            RffiProtocol.KIND_PING -> {
                runCatching {
                    channel.writeFrame(RffiProtocol.KIND_PONG, RffiProtocol.FLAG_NONE, frame.correlationId, 0, RffiProtocol.EMPTY_BYTES)
                }
            }
            RffiProtocol.KIND_GOAWAY -> admission.cutoff()
            RffiProtocol.KIND_ASK, RffiProtocol.KIND_OPEN, RffiProtocol.KIND_CANCEL -> receiveRequest(frame)
        }
    }

    private fun failAllInFlight(failure: Throwable) {
        admission.retire()
        for (id in incoming.keys) if (incoming.remove(id) != null) admission.leave()
        val pendingKeys = pending.keys.toList()
        for (key in pendingKeys) {
            pending.remove(key)?.completeExceptionally(failure)
        }
        val streamKeys = streams.keys.toList()
        for (key in streamKeys) {
            streams.remove(key)?.fail(failure)
        }
        val flowKeys = flowStreams.keys.toList()
        for (key in flowKeys) {
            flowStreams.remove(key)?.fail(failure)
        }
    }

    private fun awaitFuture(future: CompletableFuture<RffiFrame>, timeoutMillis: Long, subject: String): RffiFrame = try {
        future.get(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        future.cancel(false)
        throw RffiProtocol.toCallFailure(RffiProtocol.ERR_TIMEOUT, subject)
    } catch (exec: ExecutionException) {
        val cause = exec.cause ?: exec
        if (cause is CallFailure) throw cause
        throw wrapTransportError(cause, subject)
    }

    private suspend fun awaitFutureSuspend(future: CompletableFuture<RffiFrame>, subject: String): RffiFrame =
        suspendCancellableCoroutine { cont ->
            future.whenComplete { result, error ->
                if (!cont.isActive) return@whenComplete
                if (error != null) {
                    val cause = (error as? CompletionException)?.cause ?: error
                    cont.resumeWithException(if (cause is CallFailure) cause else wrapTransportError(cause, subject))
                } else {
                    cont.resume(result)
                }
            }
            cont.invokeOnCancellation { future.cancel(false) }
        }

    private fun extractAnswerPayload(frame: RffiFrame, subject: String): ByteArray {
        if (frame.kind != RffiProtocol.KIND_ANSWER) {
            throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, subject)
        }
        if (frame.opIdOrStatus != RffiProtocol.OK) {
            throw RffiProtocol.toCallFailure(frame.opIdOrStatus, subject)
        }
        return frame.payload
    }

    private fun wrapTransportError(failure: Throwable, subject: String): CallFailure =
        failure as? CallFailure ?: RffiProtocol.toCallFailure(RffiProtocol.ERR_DISCONNECTED, subject)

    override fun close() {
        val first = closed.compareAndSet(false, true)
        runCatching { channel.close() }
        requestExecutor?.shutdownNow()
        if (first) {
            failAllInFlight(RffiProtocol.toCallFailure(RffiProtocol.ERR_OUTCOME_UNKNOWN, "rffi-mux"))
        }
        if (Thread.currentThread() !== readerThread) {
            runCatching { readerThread.join(1_000) }
        }
    }

    companion object {
        private const val CREDIT_PAYLOAD_BYTES: Int = 8
    }
}
