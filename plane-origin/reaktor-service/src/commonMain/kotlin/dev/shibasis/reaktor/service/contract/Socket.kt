package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.io.network.websocket.ConnectionState
import dev.shibasis.reaktor.io.network.websocket.WebSocket
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel as Buffer

@Serializable
sealed class SocketFrame {
    abstract val id: Long

    @Serializable
    @SerialName("ask")
    data class Ask(override val id: Long, val operation: String, val body: JsonElement = JsonNull, val metadata: Map<String, String> = emptyMap()) : SocketFrame()

    @Serializable
    @SerialName("answer")
    data class Answer(override val id: Long, val status: Int, val body: JsonElement = JsonNull, val retryAfter: Long? = null) : SocketFrame()

    @Serializable
    @SerialName("open")
    data class Open(override val id: Long, val operation: String, val body: JsonElement = JsonNull, val metadata: Map<String, String> = emptyMap()) : SocketFrame()

    @Serializable
    @SerialName("item")
    data class Item(override val id: Long, val body: JsonElement) : SocketFrame()

    @Serializable
    @SerialName("end")
    data class End(override val id: Long, val status: Int = 200, val body: JsonElement = JsonNull) : SocketFrame()

    @Serializable
    @SerialName("cancel")
    data class Cancel(override val id: Long) : SocketFrame()

    @Serializable
    @SerialName("subscribe")
    data class Subscribe(override val id: Long, val channel: String) : SocketFrame()

    @Serializable
    @SerialName("publish")
    data class Publish(override val id: Long, val channel: String, val message: JsonElement, val metadata: Map<String, String> = emptyMap()) : SocketFrame()

    @Serializable
    @SerialName("deliver")
    data class Deliver(override val id: Long, val message: JsonElement, val metadata: Map<String, String> = emptyMap()) : SocketFrame()

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        fun decode(text: String): SocketFrame = json.decodeFromString(serializer(), text)
    }
}

interface SocketTransport {
    val incoming: Flow<String>
    val connection: StateFlow<Int>
    suspend fun send(text: String)
}

fun WebSocket.transport(scope: CoroutineScope): SocketTransport = object : SocketTransport {
    override val incoming: Flow<String> = receiver.textFrames.map { it.readText() }
    override val connection: StateFlow<Int> = state.filterIsInstance<ConnectionState.Open>().runningFold(0) { opened, _ -> opened + 1 }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    override suspend fun send(text: String) {
        sender.send(text).getOrElse { throw Unavailable("The socket is not open", 503, cause = it) }
    }
}

interface Feed {
    fun <M> feed(channel: Channel<M>): Flow<Envelope<M>>
}

class SocketLink(
    private val socket: SocketTransport,
    private val workers: CoroutineScope,
    deadline: Duration = DefaultDeadline,
) : Link(deadline), Feed {
    override val transport: String get() = "socket"

    private val ids = atomic(0L)
    private val waitingLock = SynchronizedObject()
    private val waiting = HashMap<Long, Pending>()
    private val reader = workers.launch(start = CoroutineStart.LAZY) {
        launch {
            socket.incoming.collect { text ->
                runCatching { SocketFrame.decode(text) }.getOrNull()?.let { frame ->
                    synchronized(waitingLock) { waiting[frame.id] }?.inbox?.trySend(frame)
                }
            }
        }
        socket.connection.drop(1).collect { reopened(it) }
    }

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out {
        val answer = session({ id -> SocketFrame.Ask(id, operation.id, json.encodeToJsonElement(operation.request, exchange.request), exchange.metadata.toMap()) }) { it.receive() }
        if (answer !is SocketFrame.Answer || answer.status !in 200..299) throw failed(answer, operation.id)
        return try {
            json.decodeFromJsonElement(operation.response, answer.body)
        } catch (unreadable: IllegalArgumentException) {
            throw ContractDrift("${operation.id} answered in a shape this client cannot read", answer.status, unreadable)
        }
    }

    override fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> = flow {
        session({ id -> SocketFrame.Open(id, operation.id, json.encodeToJsonElement(operation.request, exchange.request), exchange.metadata.toMap()) }) { inbox ->
            for (frame in inbox) when (frame) {
                is SocketFrame.Item -> emit(json.decodeFromJsonElement(operation.response, frame.body))
                is SocketFrame.End -> if (frame.status in 200..299) break else throw failed(frame, operation.id)
                else -> Unit
            }
        }
    }

    override suspend fun <M> deliver(channel: Channel<M>, exchange: Exchange<M, Unit>) {
        val answer = session({ id -> SocketFrame.Publish(id, channel.id, json.encodeToJsonElement(channel.message, exchange.request), exchange.metadata.toMap()) }) { it.receive() }
        if (answer !is SocketFrame.Answer || answer.status !in 200..299) throw failed(answer, channel.id)
    }

    override fun <M> feed(channel: Channel<M>): Flow<Envelope<M>> = flow {
        session({ id -> SocketFrame.Subscribe(id, channel.id) }, resubscribe = true) { inbox ->
            for (frame in inbox) when (frame) {
                is SocketFrame.Deliver -> {
                    val message = json.decodeFromJsonElement(channel.message, frame.message)
                    emit(Envelope(message, Metadata(frame.metadata), channel.keyOf(message)))
                }
                is SocketFrame.End -> if (frame.status in 200..299) break else throw failed(frame, channel.id)
                else -> Unit
            }
        }
    }

    fun <M> subscribe(channel: Channel<M>): Flow<M> = feed(channel).map { it.message }

    private suspend fun <T> session(frame: (Long) -> SocketFrame, resubscribe: Boolean = false, block: suspend (ReceiveChannel<SocketFrame>) -> T): T {
        reader.start()
        val id = ids.incrementAndGet()
        val opening = frame(id)
        val inbox = Buffer<SocketFrame>(Buffer.UNLIMITED)
        synchronized(waitingLock) { waiting[id] = Pending(inbox, opening.takeIf { resubscribe }, socket.connection.value) }
        try {
            socket.send(opening.encode())
            return block(inbox)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { runCatching { socket.send(SocketFrame.Cancel(id).encode()) } }
            throw cancelled
        } finally {
            synchronized(waitingLock) { waiting.remove(id) }
        }
    }

    private fun reopened(connection: Int) {
        val snapshot = synchronized(waitingLock) { waiting.entries.map { it.key to it.value } }
        snapshot.forEach { (id, pending) ->
            if (pending.connection >= connection) return@forEach
            val again = pending.resubscribe
            if (again == null) pending.inbox.close(OutcomeUnknown("The socket reconnected before exchange $id finished"))
            else workers.launch { runCatching { socket.send(again.encode()) } }
        }
    }

    private fun failed(frame: SocketFrame, subject: String): CallFailure = when (frame) {
        is SocketFrame.Answer -> failureOf(frame.status, frame.body, subject, frame.retryAfter?.seconds)
        is SocketFrame.End -> failureOf(frame.status, frame.body, subject)
        else -> ContractDrift("$subject answered with an unexpected ${frame::class.simpleName}", 502)
    }

    private class Pending(val inbox: SendChannel<SocketFrame>, val resubscribe: SocketFrame?, val connection: Int)
}

class SocketSession(
    val name: String,
    private val served: List<Served<*>>,
    private val channels: List<Broker<*>>,
    private val scope: CoroutineScope,
    private val attributes: Map<String, Any?> = emptyMap(),
    private val send: suspend (String) -> Unit,
) {
    private val runningLock = SynchronizedObject()
    private val running = HashMap<Long, () -> Unit>()
    private val operationsById: Map<String, Pair<Served<*>, Operation<*, *>>> = buildMap {
        for (owner in served) {
            for (operation in owner.service.operations) {
                put(operation.id, owner to operation)
            }
        }
    }

    val open: Int get() = synchronized(runningLock) { running.size }

    suspend fun receive(text: String) {
        val frame = try {
            SocketFrame.decode(text)
        } catch (unreadable: IllegalArgumentException) {
            return reply(SocketFrame.End(0, 400, Reply.of(400, "Unreadable frame: ${unreadable.message ?: "malformed"}").body))
        }
        when (frame) {
            is SocketFrame.Ask -> track(frame.id) { reply(answer(frame)) }
            is SocketFrame.Open -> track(frame.id) { stream(frame) }
            is SocketFrame.Publish -> track(frame.id) { reply(publish(frame)) }
            is SocketFrame.Subscribe -> subscribe(frame)
            is SocketFrame.Cancel -> cancel(frame.id)
            is SocketFrame.Answer, is SocketFrame.Item, is SocketFrame.End, is SocketFrame.Deliver -> Unit
        }
    }

    fun close() {
        val cancels = synchronized(runningLock) { running.values.toList().also { running.clear() } }
        cancels.forEach { it() }
    }

    private suspend fun answer(frame: SocketFrame.Ask): SocketFrame.Answer {
        val (owner, operation) = find(frame.operation) ?: return refusal(frame.id, 404, "Nothing here serves ${frame.operation}")
        val outbound = owner.handle(operation, Inbound(headers = frame.metadata, body = frame.body.toString(), attributes = attributes))
        return SocketFrame.Answer(frame.id, outbound.status, json.parseToJsonElement(outbound.body), outbound.headers[Metadata.RetryAfter]?.toLongOrNull())
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun stream(frame: SocketFrame.Open) {
        val (owner, operation) = find(frame.operation) ?: return reply(SocketFrame.End(frame.id, 404, Reply.of(404, "Nothing here streams ${frame.operation}").body))
        val stream = operation as? Stream<Any?, Any?> ?: return reply(SocketFrame.End(frame.id, 405, Reply.of(405, "${operation.id} is not a stream").body))
        try {
            val request = json.decodeFromJsonElement(stream.request, frame.body)
            owner.stream(stream, request, Metadata(frame.metadata), attributes).collect {
                reply(SocketFrame.Item(frame.id, json.encodeToJsonElement(stream.response, it)))
            }
            reply(SocketFrame.End(frame.id))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val unreadable = failure as? IllegalArgumentException
            val refusal = unreadable?.let { Rejected(400, it.message ?: "Unreadable request") } ?: failure
            val outcome = refusal.reply(stream.id, owner.service.failureDisclosure)
            reply(SocketFrame.End(frame.id, outcome.status, outcome.body))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun publish(frame: SocketFrame.Publish): SocketFrame.Answer {
        val broker = channels.firstOrNull { it.channel.id == frame.channel } as Broker<Any?>?
            ?: return refusal(frame.id, 404, "Nothing here accepts ${frame.channel}")
        return try {
            broker.accept(json.decodeFromJsonElement(broker.channel.message, frame.message), Metadata(frame.metadata))
            SocketFrame.Answer(frame.id, 202)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val outcome = (if (failure is IllegalArgumentException) Rejected(400, failure.message ?: "Unreadable message") else failure).reply(frame.channel)
            SocketFrame.Answer(frame.id, outcome.status, outcome.body, outcome.retryAfter?.inWholeSeconds)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun subscribe(frame: SocketFrame.Subscribe) {
        cancel(frame.id)
        val broker = channels.firstOrNull { it.channel.id == frame.channel } as Broker<Any?>?
            ?: return reply(SocketFrame.End(frame.id, 404, Reply.of(404, "Nothing here publishes ${frame.channel}").body))
        val subscription = broker.subscribe("socket:$name:${frame.id}") { message ->
            reply(SocketFrame.Deliver(frame.id, json.encodeToJsonElement(broker.channel.message, message), exchangeOrNull()?.metadata?.toMap().orEmpty()))
        }
        synchronized(runningLock) { running[frame.id] = { subscription.cancel() } }
    }

    private fun cancel(id: Long) {
        synchronized(runningLock) { running.remove(id) }?.invoke()
    }

    private fun track(id: Long, block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                synchronized(runningLock) { running.remove(id) }
            }
        }
        synchronized(runningLock) { running[id] = { job.cancel() } }
        job.start()
    }

    private fun find(operation: String): Pair<Served<*>, Operation<*, *>>? =
        operationsById[operation] ?: served.firstNotNullOfOrNull { owner ->
            owner.service.operations.firstOrNull { it.id == operation }?.let { owner to it }
        }

    private fun refusal(id: Long, status: Int, message: String) = SocketFrame.Answer(id, status, Reply.of(status, message).body)

    private suspend fun reply(frame: SocketFrame) = send(frame.encode())
}

// ---- Binary RFFI/1 over WebSocket Transport (16-byte LE header, zero JSON, bit-compatible with @reaktor/ffi WsRffiTransport) ----

interface BinarySocketTransport {
    val incomingBinary: Flow<ByteArray>
    val connection: StateFlow<Int>
    suspend fun sendBinary(bytes: ByteArray)
}

fun WebSocket.binaryTransport(scope: CoroutineScope): BinarySocketTransport = object : BinarySocketTransport {
    override val incomingBinary: Flow<ByteArray> = receiver.binaryFrames.map { it.readBytes() }
    override val connection: StateFlow<Int> = state.filterIsInstance<ConnectionState.Open>().runningFold(0) { opened, _ -> opened + 1 }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    override suspend fun sendBinary(bytes: ByteArray) {
        sender.send(bytes).getOrElse { throw Unavailable("The binary socket is not open", 503, cause = it) }
    }
}

internal object WsRffiWire {
    const val MAGIC_LO = 0x52
    const val MAGIC_HI = 0x46
    const val VERSION = 1
    const val HEADER_BYTES = 16
    const val KIND_ASK = 0x1
    const val KIND_ANSWER = 0x2
    const val KIND_OPEN = 0x3
    const val KIND_ITEM = 0x4
    const val KIND_END = 0x5
    const val KIND_CANCEL = 0x6
    const val KIND_CREDIT = 0x7
    const val KIND_PING = 0x9
    const val KIND_PONG = 0xA
    const val FLAG_CLIENT_STREAM = 0x40
    const val OK = 0
    const val ERR_REJECTED = 100
    const val ERR_UNKNOWN_OP = 101
    const val ERR_CONTRACT_DRIFT = 400

    fun encode(kind: Int, flags: Int, callId: Int, word2: Int, body: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(HEADER_BYTES + body.size)
        out[0] = MAGIC_LO.toByte()
        out[1] = MAGIC_HI.toByte()
        out[2] = (((VERSION and 0x0F) shl 4) or (kind and 0x0F)).toByte()
        out[3] = (flags and 0xFF).toByte()
        putI32LE(out, 4, callId)
        putI32LE(out, 8, word2)
        putI32LE(out, 12, body.size)
        if (body.isNotEmpty()) body.copyInto(out, HEADER_BYTES)
        return out
    }

    data class Decoded(val kind: Int, val flags: Int, val callId: Int, val word2: Int, val body: ByteArray)

    fun decode(bytes: ByteArray): Decoded? {
        if (bytes.size < HEADER_BYTES) return null
        if ((bytes[0].toInt() and 0xFF) != MAGIC_LO || (bytes[1].toInt() and 0xFF) != MAGIC_HI) return null
        val kind = bytes[2].toInt() and 0x0F
        val flags = bytes[3].toInt() and 0xFF
        val callId = getI32LE(bytes, 4)
        val word2 = getI32LE(bytes, 8)
        val len = getI32LE(bytes, 12)
        if (len < 0 || len > bytes.size - HEADER_BYTES) return null
        val body = if (len == 0) ByteArray(0) else bytes.copyOfRange(HEADER_BYTES, HEADER_BYTES + len)
        return Decoded(kind, flags, callId, word2, body)
    }

    private fun getI32LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun putI32LE(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }
}

/**
 * Binary RFFI/1 over WebSocket [Link] — carries `reaktor-struct` Rev 4.1 binary payloads
 * directly inside WebSocket binary frames with zero JSON/text serialization overhead.
 */
class BinarySocketLink(
    private val socket: BinarySocketTransport,
    private val workers: CoroutineScope,
    deadline: Duration = DefaultDeadline,
) : Link(deadline) {
    override val transport: String get() = "ws-rffi"
    override val supportsFastPath: Boolean get() = true

    private val ids = atomic(0)
    private val lock = SynchronizedObject()
    private val waiting = HashMap<Int, Buffer<WsRffiWire.Decoded>>()

    private val reader = workers.launch(start = CoroutineStart.LAZY) {
        try {
            socket.incomingBinary.collect { raw ->
                val frame = WsRffiWire.decode(raw) ?: return@collect
                if (frame.kind == WsRffiWire.KIND_PING) {
                    runCatchingCancellable {
                        socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_PONG, 0, frame.callId, 0))
                    }
                    return@collect
                }
                synchronized(lock) { waiting[frame.callId] }?.trySend(frame)
            }
        } finally {
            failAllWaiting(Unavailable("Binary socket stream closed", 503))
        }
    }

    private val connectionWatcher = workers.launch(start = CoroutineStart.LAZY) {
        var lastConnection = socket.connection.value
        socket.connection.drop(1).collect { nextConnection ->
            if (lastConnection != 0 && nextConnection != lastConnection) {
                failAllWaiting(Unavailable("Binary socket reconnected", 503))
            }
            lastConnection = nextConnection
        }
    }

    private fun ensureStarted() {
        reader.start()
        connectionWatcher.start()
    }

    private fun failAllWaiting(cause: Throwable) {
        val pending = synchronized(lock) {
            waiting.values.toList().also { waiting.clear() }
        }
        for (inbox in pending) {
            inbox.close(cause)
        }
    }

    fun close() {
        reader.cancel()
        connectionWatcher.cancel()
        failAllWaiting(Unavailable("Binary socket link closed", 503))
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out = invokeUnary(operation, request)
    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out = invokeUnary(operation, exchange.request)

    private suspend fun <In, Out> invokeUnary(operation: Call<In, Out>, request: In): Out {
        val reqCodec = operation.requestBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec for BinarySocketLink", 502)
        val respCodec = operation.responseBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec for BinarySocketLink", 502)
        ensureStarted()
        val id = ids.incrementAndGet()
        val inbox = Buffer<WsRffiWire.Decoded>(Buffer.UNLIMITED)
        synchronized(lock) { waiting[id] = inbox }
        try {
            socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_ASK, 0, id, operation.opId.toInt(), reqCodec.encode(request)))
            val ans = inbox.receive()
            if (ans.kind != WsRffiWire.KIND_ANSWER || ans.word2 != WsRffiWire.OK) {
                throw Rejected(400, "${operation.id} failed over ws-rffi (status=${ans.word2})")
            }
            return respCodec.decode(ans.body, 0, ans.body.size)
        } finally {
            synchronized(lock) { waiting.remove(id) }
            inbox.close()
        }
    }

    override fun <In, Out> open(operation: Stream<In, Out>, exchange: Exchange<In, Flow<Out>>): Flow<Out> = flow {
        val reqCodec = operation.requestBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        val respCodec = operation.responseBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        ensureStarted()
        val id = ids.incrementAndGet()
        val inbox = Buffer<WsRffiWire.Decoded>(Buffer.UNLIMITED)
        synchronized(lock) { waiting[id] = inbox }
        try {
            socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_OPEN, 0, id, operation.opId.toInt(), reqCodec.encode(exchange.request)))
            for (frame in inbox) when (frame.kind) {
                WsRffiWire.KIND_ITEM -> emit(respCodec.decode(frame.body, 0, frame.body.size))
                WsRffiWire.KIND_END -> if (frame.word2 == WsRffiWire.OK) break else throw Rejected(400, "${operation.id} stream failed status=${frame.word2}")
                else -> Unit
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatchingCancellable { socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_CANCEL, 0, id, 0)) }
            }
            throw cancelled
        } finally {
            synchronized(lock) { waiting.remove(id) }
            inbox.close()
        }
    }

    override suspend fun <In, Out> clientStream(operation: ClientStream<In, Out>, requests: Flow<In>): Out {
        val reqCodec = operation.requestBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        val respCodec = operation.responseBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        ensureStarted()
        val id = ids.incrementAndGet()
        val inbox = Buffer<WsRffiWire.Decoded>(Buffer.UNLIMITED)
        synchronized(lock) { waiting[id] = inbox }
        try {
            sendRequests(id, operation.opId, reqCodec, requests)
            val ans = inbox.receive()
            if (ans.kind != WsRffiWire.KIND_ANSWER || ans.word2 != WsRffiWire.OK) {
                throw Rejected(400, "${operation.id} clientStream failed status=${ans.word2}")
            }
            return respCodec.decode(ans.body, 0, ans.body.size)
        } finally {
            synchronized(lock) { waiting.remove(id) }
            inbox.close()
        }
    }

    override fun <In, Out> bidiStream(operation: BidiStream<In, Out>, requests: Flow<In>): Flow<Out> = flow {
        val reqCodec = operation.requestBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        val respCodec = operation.responseBinary ?: throw ContractDrift("${operation.id} requires BinaryCodec", 502)
        ensureStarted()
        val id = ids.incrementAndGet()
        val inbox = Buffer<WsRffiWire.Decoded>(Buffer.UNLIMITED)
        synchronized(lock) { waiting[id] = inbox }
        val senderJob = workers.launch {
            runCatchingCancellable { sendRequests(id, operation.opId, reqCodec, requests) }
                .onFailure { inbox.close(it) }
        }
        try {
            for (frame in inbox) when (frame.kind) {
                WsRffiWire.KIND_ITEM -> emit(respCodec.decode(frame.body, 0, frame.body.size))
                WsRffiWire.KIND_END -> if (frame.word2 == WsRffiWire.OK) break else throw Rejected(400, "${operation.id} bidi failed status=${frame.word2}")
                else -> Unit
            }
        } finally {
            senderJob.cancel()
            synchronized(lock) { waiting.remove(id) }
            inbox.close()
        }
    }

    /** Opens client-streaming call [id] as [opId], then sends each of [requests] and the end of the stream. */
    private suspend fun <In> sendRequests(id: Int, opId: UInt, codec: BinaryCodec<In>, requests: Flow<In>) {
        socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_OPEN, WsRffiWire.FLAG_CLIENT_STREAM, id, opId.toInt()))
        requests.collect { item ->
            socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_ITEM, 0, id, WsRffiWire.OK, codec.encode(item)))
        }
        socket.sendBinary(WsRffiWire.encode(WsRffiWire.KIND_END, 0, id, WsRffiWire.OK))
    }
}

/**
 * Server-side binary WebSocket RFFI/1 session hosting one or more [Service]s over binary WebSocket frames.
 */
class BinarySocketSession(
    private val services: List<Service>,
    private val scope: CoroutineScope,
    private val sendBinary: suspend (ByteArray) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val activeCancel = HashMap<Int, () -> Unit>()
    private val inboundStreams = HashMap<Int, Buffer<ByteArray>>()

    fun close() {
        val (cancels, streams) = synchronized(lock) {
            val c = activeCancel.values.toList()
            val s = inboundStreams.values.toList()
            activeCancel.clear()
            inboundStreams.clear()
            c to s
        }
        streams.forEach { it.close() }
        cancels.forEach { it() }
    }

    private fun launchTracked(callId: Int, block: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                synchronized(lock) {
                    inboundStreams.remove(callId)?.close()
                    activeCancel.remove(callId)
                }
            }
        }
        synchronized(lock) { activeCancel[callId] = { job.cancel() } }
        job.start()
    }

    suspend fun receiveBinary(raw: ByteArray) {
        val frame = WsRffiWire.decode(raw) ?: return
        when (frame.kind) {
            WsRffiWire.KIND_PING -> reply(WsRffiWire.KIND_PONG, frame.callId, 0)
            WsRffiWire.KIND_CANCEL -> cancel(frame.callId)
            WsRffiWire.KIND_ITEM -> synchronized(lock) { inboundStreams[frame.callId] }?.trySend(frame.body)
            WsRffiWire.KIND_END -> synchronized(lock) { inboundStreams.remove(frame.callId) }?.close()
            WsRffiWire.KIND_ASK -> ask(frame)
            WsRffiWire.KIND_OPEN -> open(frame)
            else -> Unit
        }
    }

    private fun cancel(callId: Int) {
        synchronized(lock) {
            inboundStreams.remove(callId)?.close()
            activeCancel.remove(callId)
        }?.invoke()
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun ask(frame: WsRffiWire.Decoded) {
        val op = findOp(frame.word2.toUInt()) as? Call<Any?, Any?>
        val reqCodec = op?.requestBinary
        val respCodec = op?.responseBinary
        if (op == null || reqCodec == null || respCodec == null) {
            reply(WsRffiWire.KIND_ANSWER, frame.callId, WsRffiWire.ERR_UNKNOWN_OP)
            return
        }
        launchTracked(frame.callId) {
            answer(frame.callId) { respCodec.encode(op.invoke(reqCodec.decode(frame.body, 0, frame.body.size))) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun open(frame: WsRffiWire.Decoded) {
        when (val op = findOp(frame.word2.toUInt())) {
            is Stream<*, *> -> serveStream(frame, op as Stream<Any?, Any?>)
            is ClientStream<*, *> -> serveClientStream(frame, op as ClientStream<Any?, Any?>)
            is BidiStream<*, *> -> serveBidiStream(frame, op as BidiStream<Any?, Any?>)
            else -> reply(WsRffiWire.KIND_END, frame.callId, WsRffiWire.ERR_UNKNOWN_OP)
        }
    }

    private suspend fun serveStream(frame: WsRffiWire.Decoded, op: Stream<Any?, Any?>) {
        val reqCodec = op.requestBinary
        val respCodec = op.responseBinary
        if (reqCodec == null || respCodec == null) {
            reply(WsRffiWire.KIND_END, frame.callId, WsRffiWire.ERR_CONTRACT_DRIFT)
            return
        }
        launchTracked(frame.callId) {
            stream(frame.callId, respCodec) { op.invoke(reqCodec.decode(frame.body, 0, frame.body.size)) }
        }
    }

    private suspend fun serveClientStream(frame: WsRffiWire.Decoded, op: ClientStream<Any?, Any?>) {
        val reqCodec = op.requestBinary
        val respCodec = op.responseBinary
        if (reqCodec == null || respCodec == null) {
            reply(WsRffiWire.KIND_ANSWER, frame.callId, WsRffiWire.ERR_CONTRACT_DRIFT)
            return
        }
        val requests = inbound(frame.callId, reqCodec)
        launchTracked(frame.callId) { answer(frame.callId) { respCodec.encode(op.invoke(requests)) } }
    }

    private suspend fun serveBidiStream(frame: WsRffiWire.Decoded, op: BidiStream<Any?, Any?>) {
        val reqCodec = op.requestBinary
        val respCodec = op.responseBinary
        if (reqCodec == null || respCodec == null) {
            reply(WsRffiWire.KIND_END, frame.callId, WsRffiWire.ERR_CONTRACT_DRIFT)
            return
        }
        val requests = inbound(frame.callId, reqCodec)
        launchTracked(frame.callId) { stream(frame.callId, respCodec) { op.invoke(requests) } }
    }

    /** Registers the inbound items of client-streaming call [callId], decoded as the operation collects them. */
    private fun <In> inbound(callId: Int, codec: BinaryCodec<In>): Flow<In> {
        val items = Buffer<ByteArray>(Buffer.UNLIMITED)
        synchronized(lock) { inboundStreams[callId] = items }
        return flow {
            for (bytes in items) emit(codec.decode(bytes, 0, bytes.size))
        }
    }

    /** Answers [callId] with the bytes [result] encodes, or with a rejection when computing or sending them fails. */
    private suspend fun answer(callId: Int, result: suspend () -> ByteArray) {
        runCatchingCancellable { reply(WsRffiWire.KIND_ANSWER, callId, WsRffiWire.OK, result()) }
            .onFailure { reply(WsRffiWire.KIND_ANSWER, callId, WsRffiWire.ERR_REJECTED) }
    }

    /** Sends each item of the flow [items] opens to [callId] and then its end, or a rejected end if anything fails. */
    private suspend fun <Out> stream(callId: Int, codec: BinaryCodec<Out>, items: suspend () -> Flow<Out>) {
        runCatchingCancellable {
            items().collect { reply(WsRffiWire.KIND_ITEM, callId, WsRffiWire.OK, codec.encode(it)) }
            reply(WsRffiWire.KIND_END, callId, WsRffiWire.OK)
        }.onFailure { reply(WsRffiWire.KIND_END, callId, WsRffiWire.ERR_REJECTED) }
    }

    private suspend fun reply(kind: Int, callId: Int, status: Int, body: ByteArray = ByteArray(0)) =
        sendBinary(WsRffiWire.encode(kind, 0, callId, status, body))

    private fun findOp(opId: UInt): Operation<*, *>? =
        services.firstNotNullOfOrNull { it.operationById(opId) }
}
