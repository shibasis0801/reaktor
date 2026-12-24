package dev.shibasis.reaktor.ffi.tier3

import dev.shibasis.reaktor.remote.wire.Envelope
import dev.shibasis.reaktor.ffi.protocol.RffiFrame
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.BidiStream
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.ClientStream
import dev.shibasis.reaktor.service.contract.CreditWindow
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Stream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

/**
 * Tier-3 multiplexed binary RFFI/1 client. Use [overAuthenticatedTcp] for a native listener.
 *
 * Features:
 * - 16-byte little-endian `RffiFrameHeader` + verified binary payload (zero JSON)
 * - Concurrent in-flight request/response multiplexing keyed by `correlationId` (zero head-of-line blocking)
 * - TCP_NODELAY, Unix Domain Sockets (`AF_UNIX`), and arbitrary `InputStream`/`OutputStream` transports
 * - Cap'n Proto / CapnWeb-style 1-RTT Promise Pipelining ([callPipelineRaw])
 * - Server-pushed `KIND_EVENT` subscriptions ([onPushEvent])
 * - Bijective 4-way reaktor-service Outcome error mapping
 */
class NetRpcLink private constructor(
    val host: String,
    val port: Int,
    private val connection: RffiMultiplexedConnection,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    val creditWindow: CreditWindow = CreditWindow(),
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    constructor(
        host: String,
        port: Int,
        opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
        creditWindow: CreditWindow = CreditWindow(),
        deadline: Duration = DefaultDeadline,
    ) : this(
        host = host,
        port = port,
        connection = openTcpConnection(host, port),
        opIdMapper = opIdMapper,
        creditWindow = creditWindow,
        deadline = deadline,
    )

    override val transport: String get() = "ffi-net"
    override val supportsFastPath: Boolean get() = true

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeNetSuspend(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeNetSuspend(operation, exchange.request)

    override fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> = flow {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val reqBytes = reqCodec.encode(exchange.request)
        val credits = creditWindow.maxItems.coerceAtLeast(1)
        val byteCredits = creditWindow.maxBytes.coerceAtLeast(1)
        var lastImage: ByteArray? = null
        connection.openStreamFlowFramed(
            opId = operation.opId.toInt(),
            payload = reqBytes,
            subject = operation.id,
            initialCredits = credits,
            maxBytes = byteCredits,
        ).collect { (payload, flags) ->
            val block = if ((flags and RffiProtocol.FLAG_RS_DELTA) != 0) {
                val base = lastImage ?: throw IllegalStateException("Received RS_DELTA without initial snapshot on ${operation.id}")
                require(operation.deltaSync) { "Unnegotiated delta on stream" }
                RffiDeltaCodec.applyLegacy(base, payload)
            } else {
                payload.copyOf()
            }
            val decoded = respCodec.decode(block, 0, block.size)
            lastImage = block
            emit(decoded)
        }
    }

    override suspend fun <In, Out> clientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respBytes = connection.callClientStream(
            opId = operation.opId.toInt(),
            items = requests.map { reqCodec.encode(it) },
            subject = operation.id,
        )
        return respCodec.decode(respBytes, 0, respBytes.size)
    }

    override fun <In, Out> bidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> = flow {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val credits = creditWindow.maxItems.coerceAtLeast(1)
        val byteCredits = creditWindow.maxBytes.coerceAtLeast(1)
        connection.openBidiStreamFlow(
            opId = operation.opId.toInt(),
            requests = requests.map { reqCodec.encode(it) },
            subject = operation.id,
            initialCredits = credits,
            maxBytes = byteCredits,
        ).collect { (payload, _) ->
            emit(respCodec.decode(payload, 0, payload.size))
        }
    }

    override fun <In, Out> callSync(operation: Call<In, Out>, request: In): Out {
        if (!canFastDispatch(operation)) {
            throw UnsupportedOperationException("Cannot invoke callSync on ${operation.id} while interceptors are active")
        }
        return invokeNetBlocking(operation, request)
    }

    private fun <In, Out> invokeNetBlocking(operation: Call<In, Out>, request: In): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val reqBytes = reqCodec.encode(request)
        val respBytes = callRaw(opIdMapper(operation), reqBytes, operation.id)
        return respCodec.decode(respBytes, 0, respBytes.size)
    }

    private suspend fun <In, Out> invokeNetSuspend(operation: Call<In, Out>, request: In): Out {
        val interceptor = currentCoroutineContext()[ContinuationInterceptor]
        if (interceptor != null && interceptor.javaClass.name.startsWith("kotlinx.coroutines.test.")) {
            return invokeNetBlocking(operation, request)
        }
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for Tier-3 NetRpcLink")
        val reqBytes = reqCodec.encode(request)
        val respBytes = connection.callSuspend(opIdMapper(operation), reqBytes, subject = operation.id)
        return respCodec.decode(respBytes, 0, respBytes.size)
    }

    fun callRaw(opId: Int, reqBytes: ByteArray, subject: String = "op#$opId"): ByteArray =
        connection.call(opId, reqBytes, timeoutMillis = deadline.inWholeMilliseconds.coerceAtLeast(1_000L), subject = subject)

    fun callRawAsync(opId: Int, reqBytes: ByteArray, subject: String = "op#$opId"): CompletableFuture<ByteArray> =
        connection.callAsync(opId, reqBytes).thenApply { frame ->
            if (frame.kind != RffiProtocol.KIND_ANSWER) {
                throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, subject)
            }
            if (frame.opIdOrStatus != RffiProtocol.OK) {
                throw RffiProtocol.toCallFailure(frame.opIdOrStatus, subject)
            }
            frame.payload
        }

    /**
     * Cap'n Proto-style 1-RTT Promise Pipelining: flushes all [opIds] in one single network flight,
     * chaining each server promise output directly into the next hop in server RAM!
     */
    fun callPipelineRaw(opIds: IntArray, firstRequest: ByteArray, subject: String = "pipeline"): ByteArray =
        connection.callPipeline(
            opIds = opIds,
            firstRequest = firstRequest,
            timeoutMillis = deadline.inWholeMilliseconds.coerceAtLeast(1_000L),
            subject = subject,
        )

    fun onPushEvent(listener: (RffiFrame) -> Unit): AutoCloseable = connection.onPushEvent(listener)

    fun ping(timeoutMillis: Long = 5_000): Boolean = connection.ping(timeoutMillis)

    override fun close() {
        connection.close()
    }

    companion object {
        private fun openTcpConnection(host: String, port: Int): RffiMultiplexedConnection {
            val socket = Socket(host, port).apply { tcpNoDelay = true }
            return tcpConnection(socket, host, port)
        }

        private fun tcpConnection(socket: Socket, host: String, port: Int): RffiMultiplexedConnection {
            val channel = StreamRffiFrameChannel(socket.getInputStream(), socket.getOutputStream(), socket)
            return RffiMultiplexedConnection(channel, name = "rffi-net-$host:$port")
        }

        fun overAuthenticatedTcp(host: String, port: Int, authenticationKey: ByteArray): NetRpcLink {
            val socket = Socket()
            return runCatching {
                val address = InetSocketAddress(host, port)
                require(address.address?.isLoopbackAddress == true) { "Native RFFI TCP requires loopback" }
                socket.connect(address, NativeNetHello.TIMEOUT_MILLIS)
                socket.tcpNoDelay = true
                NativeNetHello.authenticate(socket, authenticationKey)
                NetRpcLink(host, port, tcpConnection(socket, host, port))
            }.onFailure { socket.close() }.getOrThrow()
        }

        fun overUnixSocket(
            socketPath: Path,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            creditWindow: CreditWindow = CreditWindow(),
            deadline: Duration = DefaultDeadline,
        ): NetRpcLink {
            val channel = UnixDomainRffiClient.connect(socketPath)
            val connection = RffiMultiplexedConnection(channel, name = "rffi-uds-${socketPath.fileName}")
            return NetRpcLink("unix:${socketPath.fileName}", 0, connection, opIdMapper, creditWindow, deadline)
        }

        fun overStreams(
            input: InputStream,
            output: OutputStream,
            closeable: AutoCloseable? = null,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            creditWindow: CreditWindow = CreditWindow(),
            deadline: Duration = DefaultDeadline,
        ): NetRpcLink {
            val channel = StreamRffiFrameChannel(input, output, closeable)
            val connection = RffiMultiplexedConnection(channel, name = "rffi-stream")
            return NetRpcLink("stream", 0, connection, opIdMapper, creditWindow, deadline)
        }

        fun overConnection(
            connection: RffiMultiplexedConnection,
            host: String = "custom",
            port: Int = 0,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            creditWindow: CreditWindow = CreditWindow(),
            deadline: Duration = DefaultDeadline,
        ): NetRpcLink = NetRpcLink(host, port, connection, opIdMapper, creditWindow, deadline)
    }
}

/**
 * Tier-3 Multiplexed Binary RFFI/1 Server hosting any [Service] over TCP or Unix Domain Sockets (`AF_UNIX`),
 * with concurrent out-of-order request execution, causal 1-RTT Promise Pipelining resolution,
 * and server-pushed `KIND_EVENT` broadcasts.
 */
class NetRpcServer private constructor(
    private val service: Service,
    private val tcpServer: ServerSocket?,
    private val unixServer: UnixDomainRffiServer?,
    private val concurrent: Boolean,
    private val inboundCreditWindow: CreditWindow = CreditWindow(DEFAULT_INBOUND_ITEMS, DEFAULT_INBOUND_BYTES),
) : AutoCloseable {
    constructor(
        service: Service,
        port: Int = 0,
    ) : this(
        service = service,
        tcpServer = ServerSocket(port, 64, InetAddress.getLoopbackAddress()),
        unixServer = null,
        concurrent = true,
    )

    val boundPort: Int get() = tcpServer?.localPort ?: 0
    val socketPath: Path? get() = unixServer?.socketPath

    @Volatile
    private var running = false
    private var acceptThread: Thread? = null
    private val activeChannels = CopyOnWriteArrayList<RffiFrameChannel>()
    private val workers: ExecutorService? = if (concurrent) Executors.newVirtualThreadPerTaskExecutor() else null

    fun start(): NetRpcServer {
        running = true
        acceptThread = Thread({
            while (running) {
                val channel = acceptNext() ?: break
                activeChannels.add(channel)
                Thread({
                    try {
                        serveChannel(channel)
                    } finally {
                        activeChannels.remove(channel)
                        runCatching { channel.close() }
                    }
                }, "rffi-net-conn").apply { isDaemon = true; start() }
            }
        }, "rffi-net-accept").apply { isDaemon = true; start() }
        return this
    }

    fun broadcastEvent(
        eventId: Int,
        payload: ByteArray = RffiProtocol.EMPTY_BYTES,
        correlationId: Int = 0,
        flags: Int = RffiProtocol.FLAG_NONE,
    ) {
        for (channel in activeChannels) {
            runCatching {
                channel.writeFrame(RffiProtocol.KIND_EVENT, flags, correlationId, eventId, payload)
            }
        }
    }

    private fun acceptNext(): RffiFrameChannel? {
        val tcp = tcpServer
        if (tcp != null) {
            return runCatching {
                val client = tcp.accept().apply { tcpNoDelay = true }
                StreamRffiFrameChannel(client.getInputStream(), client.getOutputStream(), client)
            }.getOrNull()
        }
        val unix = unixServer
        if (unix != null) {
            return runCatching { unix.accept() }.getOrNull()
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun serveChannel(channel: RffiFrameChannel) {
        val promises = ConcurrentHashMap<Int, CompletableFuture<Pair<Int, ByteArray>>>()
        val recentIds = ArrayDeque<Int>(260)
        val maxInboundItems = inboundCreditWindow.maxItems.coerceAtLeast(1)
        val maxInboundBytes = inboundCreditWindow.maxBytes.coerceAtLeast(1).toLong()
        class ActiveStream(
            val creditControlled: Boolean,
            val isClientUnary: Boolean,
            val cancelled: AtomicBoolean = AtomicBoolean(false),
            val inbound: Channel<ByteArray> = Channel(capacity = maxInboundItems),
            val inboundBytes: AtomicLong = AtomicLong(0L),
            val creditLock: ReentrantLock = ReentrantLock(),
            @Volatile var workerThread: Thread? = null,
        ) {
            val creditAvailable = creditLock.newCondition()
            var itemCredits: Long = 0L
            var byteCredits: Long = 0L
            var byteCreditControlled: Boolean = false

            fun grant(deltaItems: Int, deltaBytes: Int) {
                creditLock.withLock {
                    if (deltaItems > 0) {
                        itemCredits = (itemCredits + deltaItems).coerceAtMost(MAX_STREAM_CREDITS)
                    }
                    if (deltaBytes > 0) {
                        byteCreditControlled = true
                        byteCredits = (byteCredits + deltaBytes).coerceAtMost(MAX_STREAM_BYTE_CREDITS)
                    }
                    creditAvailable.signalAll()
                }
            }

            fun awaitCredit(payloadBytes: Int): Boolean {
                if (!creditControlled) return !cancelled.get()
                creditLock.withLock {
                    while (!cancelled.get() &&
                        (itemCredits <= 0L || (byteCreditControlled && byteCredits < payloadBytes.toLong()))
                    ) {
                        try {
                            creditAvailable.await()
                        } catch (_: InterruptedException) {
                            return false
                        }
                    }
                    if (cancelled.get()) return false
                    itemCredits -= 1L
                    if (byteCreditControlled) {
                        byteCredits = (byteCredits - payloadBytes.toLong()).coerceAtLeast(0L)
                    }
                    return true
                }
            }

            fun tryEnqueueInbound(payload: ByteArray): Boolean {
                if (cancelled.get()) return true
                val size = payload.size.toLong()
                if (size > maxInboundBytes) return false
                while (true) {
                    val cur = inboundBytes.get()
                    if (cur + size > maxInboundBytes) return false
                    if (inboundBytes.compareAndSet(cur, cur + size)) break
                }
                if (inbound.trySend(payload).isSuccess) return true
                inboundBytes.addAndGet(-size)
                return cancelled.get()
            }

            fun releaseInboundBytes(size: Int) {
                if (size > 0) inboundBytes.addAndGet(-size.toLong())
            }

            fun cancel(cause: Throwable? = null) {
                cancelled.set(true)
                if (cause != null) inbound.close(cause) else inbound.close()
                creditLock.withLock { creditAvailable.signalAll() }
                workerThread?.interrupt()
            }
        }
        val activeStreams = ConcurrentHashMap<Int, ActiveStream>()

        fun emitWithCredit(
            callId: Int,
            st: ActiveStream,
            payload: ByteArray,
            flags: Int = RffiProtocol.FLAG_NONE,
        ): Boolean {
            if (!st.awaitCredit(payload.size)) return false
            channel.writeFrame(RffiProtocol.KIND_ITEM, flags, callId, RffiProtocol.OK, payload)
            return true
        }

        fun recordPromise(callId: Int): CompletableFuture<Pair<Int, ByteArray>> {
            val future = CompletableFuture<Pair<Int, ByteArray>>()
            promises[callId] = future
            recentIds.addLast(callId)
            while (recentIds.size > 256) {
                val evicted = recentIds.removeFirst()
                promises.remove(evicted)
            }
            return future
        }

        fun executeCall(opId: Int, callInput: ByteArray): Pair<Int, ByteArray> {
            val op = service.operationById(opId.toUInt()) as? Call<Any?, Any?>
                ?: return RffiProtocol.ERR_UNKNOWN_OP to RffiProtocol.EMPTY_BYTES
            val reqCodec = op.requestBinary
            val respCodec = op.responseBinary
            if (reqCodec == null || respCodec == null) {
                return RffiProtocol.ERR_CONTRACT_DRIFT to RffiProtocol.EMPTY_BYTES
            }
            return try {
                val decoded = reqCodec.decode(callInput, 0, callInput.size)
                val answered = if (op.isFastHandler) op.callSync(decoded) else runBlocking { op(decoded) }
                RffiProtocol.OK to respCodec.encode(answered)
            } catch (_: Throwable) {
                RffiProtocol.ERR_REJECTED to RffiProtocol.EMPTY_BYTES
            }
        }

        fun sendAnswer(callId: Int, result: Pair<Int, ByteArray>) {
            runCatching {
                channel.writeFrame(RffiProtocol.KIND_ANSWER, RffiProtocol.FLAG_NONE, callId, result.first, result.second)
            }
        }

        try {
        while (running) {
            val frame = try {
                channel.readFrame() ?: break
            } catch (_: Throwable) {
                break
            }

            if (frame.kind == RffiProtocol.KIND_PING) {
                runCatching {
                    channel.writeFrame(RffiProtocol.KIND_PONG, RffiProtocol.FLAG_NONE, frame.correlationId, 0, RffiProtocol.EMPTY_BYTES)
                }
                continue
            }
            if (frame.kind == RffiProtocol.KIND_CREDIT) {
                val deltaItems = frame.opIdOrStatus
                val deltaBytes = if (frame.payload.size == CREDIT_PAYLOAD_BYTES) {
                    RffiProtocol.getI32LE(frame.payload, 0)
                } else {
                    0
                }
                if (deltaItems > 0 || deltaBytes > 0) {
                    activeStreams[frame.correlationId]?.grant(deltaItems, deltaBytes)
                }
                continue
            }
            if (frame.kind == RffiProtocol.KIND_CANCEL) {
                activeStreams.remove(frame.correlationId)?.cancel()
                continue
            }
            if (frame.kind == RffiProtocol.KIND_ITEM) {
                val st = activeStreams[frame.correlationId]
                if (st != null && !st.tryEnqueueInbound(frame.payload)) {
                    activeStreams.remove(frame.correlationId, st)
                    val overflow = RffiProtocol.toCallFailure(
                        RffiProtocol.ERR_BACKPRESSURED,
                        "stream#${frame.correlationId}",
                    )
                    st.cancel(overflow)
                    runCatching {
                        if (st.isClientUnary) {
                            sendAnswer(frame.correlationId, RffiProtocol.ERR_BACKPRESSURED to RffiProtocol.EMPTY_BYTES)
                        } else {
                            channel.writeFrame(
                                RffiProtocol.KIND_END,
                                RffiProtocol.FLAG_NONE,
                                frame.correlationId,
                                RffiProtocol.ERR_BACKPRESSURED,
                                RffiProtocol.EMPTY_BYTES,
                            )
                        }
                    }
                }
                continue
            }
            if (frame.kind == RffiProtocol.KIND_END) {
                activeStreams[frame.correlationId]?.inbound?.close()
                continue
            }
            if (frame.kind == RffiProtocol.KIND_OPEN) {
                val callId = frame.correlationId
                val opId = frame.opIdOrStatus
                val creditFlow = (frame.flags and RffiProtocol.FLAG_CREDIT_FLOW) != 0
                val op = service.operationById(opId.toUInt())
                if (op == null) {
                    runCatching { channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.ERR_UNKNOWN_OP, RffiProtocol.EMPTY_BYTES) }
                    continue
                }
                val st = ActiveStream(creditControlled = creditFlow, isClientUnary = op is ClientStream<*, *>)
                activeStreams[callId] = st
                val streamTask = {
                    st.workerThread = Thread.currentThread()
                    try {
                        runBlocking {
                            when (op) {
                                is Stream<*, *> -> {
                                    val sOp = op as Stream<Any?, Any?>
                                    val reqCodec = sOp.requestBinary
                                    val respCodec = sOp.responseBinary
                                    if (reqCodec == null || respCodec == null) {
                                        channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.ERR_CONTRACT_DRIFT, RffiProtocol.EMPTY_BYTES)
                                        return@runBlocking
                                    }
                                    val req = reqCodec.decode(frame.payload, 0, frame.payload.size)
                                    var prevBytes: ByteArray? = null
                                    sOp.invoke(req).collect { out ->
                                        val nextBytes = respCodec.encode(out)
                                        val delta = if (sOp.deltaSync && prevBytes != null) RffiDeltaCodec.diffOrNull(prevBytes!!, nextBytes) else null
                                        prevBytes = nextBytes
                                        val ok = if (delta != null) {
                                            emitWithCredit(callId, st, delta, RffiProtocol.FLAG_RS_DELTA)
                                        } else {
                                            emitWithCredit(callId, st, nextBytes, RffiProtocol.FLAG_NONE)
                                        }
                                        if (!ok) throw CancellationException("cancelled")
                                    }
                                    if (!st.cancelled.get()) {
                                        channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.OK, RffiProtocol.EMPTY_BYTES)
                                    }
                                }
                                is ClientStream<*, *> -> {
                                    val cOp = op as ClientStream<Any?, Any?>
                                    val reqCodec = cOp.requestBinary
                                    val respCodec = cOp.responseBinary
                                    if (reqCodec == null || respCodec == null) {
                                        sendAnswer(callId, RffiProtocol.ERR_CONTRACT_DRIFT to RffiProtocol.EMPTY_BYTES)
                                        return@runBlocking
                                    }
                                    val inFlow = flow {
                                        for (b in st.inbound) {
                                            st.releaseInboundBytes(b.size)
                                            emit(reqCodec.decode(b, 0, b.size))
                                        }
                                    }
                                    val ans = cOp.invoke(inFlow)
                                    if (!st.cancelled.get()) {
                                        sendAnswer(callId, RffiProtocol.OK to respCodec.encode(ans))
                                    }
                                }
                                is BidiStream<*, *> -> {
                                    val bOp = op as BidiStream<Any?, Any?>
                                    val reqCodec = bOp.requestBinary
                                    val respCodec = bOp.responseBinary
                                    if (reqCodec == null || respCodec == null) {
                                        channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.ERR_CONTRACT_DRIFT, RffiProtocol.EMPTY_BYTES)
                                        return@runBlocking
                                    }
                                    val inFlow = flow {
                                        for (b in st.inbound) {
                                            st.releaseInboundBytes(b.size)
                                            emit(reqCodec.decode(b, 0, b.size))
                                        }
                                    }
                                    bOp.invoke(inFlow).collect { out ->
                                        val ok = emitWithCredit(callId, st, respCodec.encode(out))
                                        if (!ok) throw CancellationException("cancelled")
                                    }
                                    if (!st.cancelled.get()) {
                                        channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.OK, RffiProtocol.EMPTY_BYTES)
                                    }
                                }
                                else -> {
                                    channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.ERR_UNKNOWN_OP, RffiProtocol.EMPTY_BYTES)
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        // Cleanly cancelled by peer KIND_CANCEL
                    } catch (_: Throwable) {
                        if (!st.cancelled.get()) {
                            runCatching {
                                if (op is ClientStream<*, *>) sendAnswer(callId, RffiProtocol.ERR_REJECTED to RffiProtocol.EMPTY_BYTES)
                                else channel.writeFrame(RffiProtocol.KIND_END, RffiProtocol.FLAG_NONE, callId, RffiProtocol.ERR_REJECTED, RffiProtocol.EMPTY_BYTES)
                            }
                        }
                    } finally {
                        activeStreams.remove(callId)
                        st.inbound.close()
                    }
                }
                if (workers != null) workers.execute(streamTask) else Thread(streamTask, "rffi-stream-$callId").apply { isDaemon = true; start() }
                continue
            }
            if (frame.kind != RffiProtocol.KIND_ASK) continue

            val callId = frame.correlationId
            val opId = frame.opIdOrStatus
            val pipelined = (frame.flags and RffiProtocol.FLAG_PIPELINED) != 0

            if (pipelined) {
                val reference = Envelope.parent(frame.payload)
                val parentFuture = reference?.id
                    ?.takeUnless { it == callId }
                    ?.let { promises[it] }
                val ownPromise = recordPromise(callId)
                if (parentFuture == null) {
                    val broken = RffiProtocol.ERR_PIPELINE_BROKEN to RffiProtocol.EMPTY_BYTES
                    ownPromise.complete(broken)
                    sendAnswer(callId, broken)
                } else {
                    val runChild = { parent: Pair<Int, ByteArray> ->
                        val selected = reference?.select(parent.second)
                        val result = if (parent.first != RffiProtocol.OK || selected == null) {
                            RffiProtocol.ERR_PIPELINE_BROKEN to RffiProtocol.EMPTY_BYTES
                        } else {
                            executeCall(opId, selected)
                        }
                        ownPromise.complete(result)
                        sendAnswer(callId, result)
                    }
                    if (workers != null) {
                        parentFuture.thenAcceptAsync({ parent -> runChild(parent) }, workers)
                    } else {
                        runChild(parentFuture.join())
                    }
                }
                continue
            }

            val ownPromise = recordPromise(callId)
            val task = {
                val result = executeCall(opId, frame.payload)
                ownPromise.complete(result)
                sendAnswer(callId, result)
            }
            if (workers != null) {
                workers.execute(task)
            } else {
                task()
            }
        }
        } finally {
            val streamIds = activeStreams.keys.toList()
            for (id in streamIds) {
                activeStreams.remove(id)?.cancel()
            }
        }
    }

    override fun close() {
        running = false
        runCatching { tcpServer?.close() }
        runCatching { unixServer?.close() }
        activeChannels.forEach { runCatching { it.close() } }
        activeChannels.clear()
        workers?.shutdownNow()
        acceptThread?.join(500)
    }

    companion object {
        private const val CREDIT_PAYLOAD_BYTES: Int = 8
        private const val DEFAULT_INBOUND_ITEMS: Int = 64
        private const val DEFAULT_INBOUND_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_STREAM_CREDITS: Long = 1_000_000L
        private const val MAX_STREAM_BYTE_CREDITS: Long = 256L * 1024L * 1024L

        fun tcp(
            service: Service,
            port: Int = 0,
            concurrent: Boolean = true,
            inboundCreditWindow: CreditWindow = CreditWindow(DEFAULT_INBOUND_ITEMS, DEFAULT_INBOUND_BYTES),
        ): NetRpcServer = NetRpcServer(
            service,
            ServerSocket(port, 64, InetAddress.getLoopbackAddress()),
            null,
            concurrent,
            inboundCreditWindow,
        )

        fun unix(
            service: Service,
            socketPath: Path,
            ownerOnly: Boolean = true,
            concurrent: Boolean = true,
            inboundCreditWindow: CreditWindow = CreditWindow(DEFAULT_INBOUND_ITEMS, DEFAULT_INBOUND_BYTES),
        ): NetRpcServer = NetRpcServer(
            service,
            null,
            UnixDomainRffiServer(socketPath, ownerOnly),
            concurrent,
            inboundCreditWindow,
        )
    }
}
