package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.core.concurrent.CallTable

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.Served
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.concurrent.Volatile

/**
 * A duplex, message-framed link between an agent and the workbench.
 *
 * Deliberately not HTTP. A phone reached through `adb forward` has one socket and no reason to
 * carry a server; framing newline-delimited JSON over it costs nothing and keeps the agent's
 * footprint to the serializer the app already has. HTTP stays available for agents that are
 * genuinely servers — desktop and browser — through the same [DevToolsService] declarations.
 */
interface PeerChannel {
    val incoming: Flow<String>
    suspend fun send(message: String)
    suspend fun close()
}

/**
 * One message on a [PeerChannel].
 *
 * Requests and streamed facts share the link, which is why the envelope exists at all: a fact
 * arriving between a request and its reply must not be mistaken for the reply.
 */
@Serializable
sealed interface PeerEnvelope {
    val id: String

    @Serializable
    @SerialName("request")
    data class Call(
        override val id: String,
        val operation: String,
        val payload: String,
    ) : PeerEnvelope

    @Serializable
    @SerialName("reply")
    data class Reply(
        override val id: String,
        val payload: String,
        val failure: String? = null,
    ) : PeerEnvelope

    /** Carrier traffic — subscriptions, facts, commands — multiplexed onto the same link. */
    @Serializable
    @SerialName("carrier")
    data class Carrier(
        override val id: String,
        val frame: CarrierFrame,
    ) : PeerEnvelope
}

/**
 * Serves a contract over a channel.
 *
 * Calls are matched on their contract name, which [DevToolsService] pins to the route. An
 * unknown operation is answered with a failure rather than dropped, so a version mismatch reports
 * itself instead of hanging.
 */
class PeerServiceHost(
    private val served: Served<*>,
    private val channel: PeerChannel,
    private val scope: CoroutineScope,
    private val onCarrierFrame: suspend (CarrierFrame) -> Unit = {},
) {
    private val calls by lazy { served.calls.associateBy { it.name } }

    fun start(): Job = scope.launch {
        try {
            channel.incoming.collect { message ->
                val envelope = runCatching { json.decodeFromString<PeerEnvelope>(message) }.getOrNull()
                    ?: return@collect
                when (envelope) {
                    is PeerEnvelope.Call -> respond(envelope)
                    is PeerEnvelope.Carrier -> onCarrierFrame(envelope.frame)
                    is PeerEnvelope.Reply -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Logger.w(error) { "PeerServiceHost receive loop failed" }
        }
    }

    private suspend fun respond(call: PeerEnvelope.Call) {
        val operation = calls[call.operation]
        val reply = if (operation == null) {
            PeerEnvelope.Reply(call.id, "", "No handler for operation '${call.operation}'")
        } else {
            runCatchingCancellable { invoke(operation, call.payload) }.fold(
                onSuccess = { PeerEnvelope.Reply(call.id, it) },
                onFailure = { PeerEnvelope.Reply(call.id, "", it.message ?: it.toString()) },
            )
        }
        channel.send(json.encodeToString<PeerEnvelope>(reply))
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun invoke(operation: Call<*, *>, payload: String): String {
        val typed = operation as Call<Any?, Any?>
        val response = served.call(typed, json.decodeFromString(typed.request, payload))
        return json.encodeToString(typed.response, response)
    }

    suspend fun emit(frame: CarrierFrame, id: String) =
        channel.send(json.encodeToString<PeerEnvelope>(PeerEnvelope.Carrier(id, frame)))
}

/**
 * Calls a remote contract over a channel.
 *
 * Automatically speaks native `RFFI/1` binary framing (`RKSTRUCT` + `RSDLTA01` + `KIND_CREDIT`)
 * when paired with a [BinaryPeerChannel] whose peer acknowledges `KIND_HANDSHAKE`, and falls back
 * transparently to legacy NDJSON for older agents or plain [PeerChannel] implementations.
 */
class PeerServiceClient(
    private val channel: PeerChannel,
    private val runner: CoroutineScope,
    private val onCarrierFrame: suspend (CarrierFrame) -> Unit = {},
) : Link() {
    override val transport: String get() = if (binaryActive) DevToolsProtocol.WireRffi1 else "peer"

    private data class StreamCreditTracker(
        val streamId: Int,
        val capability: String,
        val window: Int,
        var pendingReplenish: Int = 0,
    )

    private val pending = CallTable<String, PeerEnvelope.Reply>()
    private val pendingBinary = CallTable<Int, DevToolsRffiFrame>()
    private val activeStreams = mutableMapOf<String, StreamCreditTracker>()
    private val streamById = mutableMapOf<Int, StreamCreditTracker>()
    private val lock = Mutex()
    private val semanticsLock = Mutex()
    private var counter = 0L
    private var binaryCallCounter = 0
    private var lastRpcSemanticsBlock: ByteArray? = null
    private var lastScreenSemanticsBlock: ByteArray? = null
    private var pendingScreenNodes: List<SemanticsNodeFact>? = null
    private var pendingScreenTreeDigest: ByteArray = ByteArray(0)

    @Volatile
    private var binaryActive: Boolean = false
    private val negotiated = CompletableDeferred<Boolean>()
    private var acceptedFlags = 0
    private var offeredBinary = false
    private val binaryPongs = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private val wireProtocolState = MutableStateFlow(DevToolsProtocol.WireJsonV1)
    val wireProtocol: StateFlow<String> = wireProtocolState

    private val rsDeltaHitsState = MutableStateFlow(0L)
    val rsDeltaHits: StateFlow<Long> = rsDeltaHitsState

    private val creditGrantsSentState = MutableStateFlow(0L)
    val creditGrantsSent: StateFlow<Long> = creditGrantsSentState

    fun start(): Job = runner.launch {
        try {
            if (channel is BinaryPeerChannel) {
                channel.incomingWire.collect { packet ->
                    when (packet) {
                        is WireMessage.Binary -> handleBinaryFrame(packet.frame)
                        is WireMessage.Text -> {
                            if (!negotiated.isCompleted) {
                                binaryActive = false
                                wireProtocolState.value = DevToolsProtocol.WireJsonV1
                                negotiated.complete(false)
                                // Flush any leading 16-byte handshake bytes out of a legacy line reader.
                                runCatching { channel.send("") }
                            }
                            handleTextMessage(packet.text)
                        }
                    }
                }
            } else {
                if (!negotiated.isCompleted) negotiated.complete(false)
                channel.incoming.collect { message -> handleTextMessage(message) }
            }
        } finally {
            if (!negotiated.isCompleted) negotiated.complete(false)
            withContext(NonCancellable) {
                lock.withLock {
                    activeStreams.clear()
                    streamById.clear()
                }
                pending.completeAll(PeerEnvelope.Reply("", "", "Channel closed before the reply arrived"))
                pendingBinary.completeAll(
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ANSWER,
                        opIdOrStatus = DevToolsRffi.ERR_UNAVAILABLE,
                        payload = "Channel closed before the reply arrived".encodeToByteArray(),
                    ),
                )
            }
        }
    }

    /**
     * Initiates `RFFI/1` binary wire negotiation when connected over a [BinaryPeerChannel].
     * Returns `true` if binary framing is active, or `false` if talking to a legacy NDJSON peer.
     */
    suspend fun negotiateBinary(timeoutMillis: Long = 1_500L): Boolean {
        val binary = channel as? BinaryPeerChannel ?: return false
        offeredBinary = true
        runCatching {
            binary.sendBinary(
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_HANDSHAKE,
                    flags = DevToolsRffi.OFFER,
                    callId = 0,
                    opIdOrStatus = DevToolsRffi.VERSION,
                ),
            )
        }.onFailure {
            if (!negotiated.isCompleted) negotiated.complete(false)
            return false
        }
        return withTimeoutOrNull(timeoutMillis) { negotiated.await() } ?: false
    }

    private suspend fun handleTextMessage(message: String) {
        val envelope = runCatching { json.decodeFromString<PeerEnvelope>(message) }.getOrNull()
            ?: return
        when (envelope) {
            is PeerEnvelope.Reply -> pending.complete(envelope.id, envelope)
            is PeerEnvelope.Carrier -> onCarrierFrame(envelope.frame)
            is PeerEnvelope.Call -> Unit
        }
    }

    private suspend fun handleBinaryFrame(frame: DevToolsRffiFrame) {
        if (!negotiated.isCompleted) {
            if (!offeredBinary) return
            val accepted = DevToolsRffi.negotiate(frame) ?: return
            if (accepted != frame.flags || accepted and DevToolsRffi.FLAG_CREDIT_FLOW == 0) return
            acceptedFlags = accepted
            binaryActive = true
            wireProtocolState.value = DevToolsProtocol.WireRffi1
            negotiated.complete(true)
        }
        if (!binaryActive) return
        if (frame.flags and DevToolsRffi.FLAG_RS_DELTA != 0 && acceptedFlags and DevToolsRffi.FLAG_RS_DELTA == 0) {
            throw IllegalArgumentException("Unnegotiated RFFI delta")
        }
        when (frame.kind) {
            DevToolsRffi.KIND_HANDSHAKE -> Unit

            DevToolsRffi.KIND_PONG -> {
                val token = DevToolsRffi.decodePing(frame.payload)?.first ?: frame.payload.decodeToString()
                binaryPongs.tryEmit(token)
            }

            DevToolsRffi.KIND_ANSWER -> {
                pendingBinary.complete(frame.callId, frame)
            }

            DevToolsRffi.KIND_EVENT -> {
                if (frame.opIdOrStatus == DevToolsRffi.OP_CARRIER) {
                    val carrier = runCatching {
                        json.decodeFromString(CarrierFrame.serializer(), frame.payload.decodeToString())
                    }.getOrNull() ?: return
                    onCarrierFrame(carrier)
                }
            }

            DevToolsRffi.KIND_ITEM -> handleBinaryItem(frame)

            DevToolsRffi.KIND_END -> {
                lock.withLock {
                    val removed = streamById.remove(frame.callId)
                    if (removed != null && activeStreams[removed.capability]?.streamId == frame.callId) {
                        activeStreams.remove(removed.capability)
                    }
                }
            }

            else -> Unit
        }
    }

    private suspend fun handleBinaryItem(frame: DevToolsRffiFrame) {
        val isStruct = (frame.flags and DevToolsRffi.FLAG_STRUCT_BLOCK) != 0
        val isDelta = (frame.flags and DevToolsRffi.FLAG_RS_DELTA) != 0

        if (isStruct && frame.opIdOrStatus == DevToolsRffi.OP_SEMANTICS) {
            val fullBlock = semanticsLock.withLock {
                if (isDelta) {
                    val base = lastScreenSemanticsBlock ?: return
                    val patched = DevToolsStructBlock.applyDelta(base, frame.payload) ?: return
                    rsDeltaHitsState.value = rsDeltaHitsState.value + 1
                    lastScreenSemanticsBlock = patched
                    patched
                } else {
                    lastScreenSemanticsBlock = frame.payload
                    frame.payload
                }
            }
            // Delta blocks were already digest-verified by applyDelta(); full blocks verify once here.
            val slice = DevToolsStructBlock.verifySlice(fullBlock, verifyDigest = !isDelta) ?: return
            val snapshot = DevToolsBinaryCodecs.decodeSemanticsSnapshot(fullBlock, verifyDigest = false) ?: return
            semanticsLock.withLock {
                pendingScreenNodes = snapshot.nodes
                pendingScreenTreeDigest = slice.digest128
            }
            return
        }

        val emitted: CarrierFrame.Facts? = if (isStruct) {
            when (frame.opIdOrStatus) {
                DevToolsRffi.OP_STREAM_SCREEN -> {
                    val screen = DevToolsBinaryCodecs.decodeScreenFrame(frame.payload) ?: return
                    val attachedNodes = semanticsLock.withLock {
                        if (screen.treeDigest128.isNotEmpty() &&
                            screen.treeDigest128.contentEquals(pendingScreenTreeDigest)
                        ) {
                            pendingScreenNodes.also { pendingScreenNodes = null }
                        } else if (screen.treeDigest128.isEmpty() && pendingScreenNodes != null) {
                            pendingScreenNodes.also { pendingScreenNodes = null }
                        } else {
                            null
                        }
                    }
                    CarrierFrame.Facts(
                        capability = AgentCapability.Screen,
                        facts = listOf(
                            AgentFact.Screen(
                                sequence = screen.sequence,
                                monotonicNanos = screen.monotonicNanos,
                                widthPixels = screen.widthPixels,
                                heightPixels = screen.heightPixels,
                                imageWidth = screen.imageWidth,
                                imageHeight = screen.imageHeight,
                                jpegBase64 = "",
                                density = screen.density,
                                nodes = attachedNodes,
                                perturbed = screen.perturbed,
                                jpegBytes = screen.jpegBytes,
                            ),
                        ),
                    )
                }

                DevToolsRffi.OP_STREAM_FRAMES -> DevToolsBinaryCodecs.decodeFrameVital(frame.payload)?.let {
                    CarrierFrame.Facts(AgentCapability.FrameVitals, listOf(it))
                }

                DevToolsRffi.OP_STREAM_MEMORY -> DevToolsBinaryCodecs.decodeMemoryVital(frame.payload)?.let {
                    CarrierFrame.Facts(AgentCapability.MemoryVitals, listOf(it))
                }

                DevToolsRffi.OP_STREAM_FFI -> DevToolsBinaryCodecs.decodeFfiCall(frame.payload)?.let {
                    CarrierFrame.Facts(AgentCapability.FfiCalls, listOf(it))
                }

                else -> null
            }
        } else {
            runCatching {
                json.decodeFromString(CarrierFrame.Facts.serializer(), frame.payload.decodeToString())
            }.getOrNull()
        }

        if (emitted != null) {
            onCarrierFrame(emitted)
        }
        maybeReplenishCredit(frame.callId)
    }

    private suspend fun maybeReplenishCredit(streamId: Int) {
        val binary = channel as? BinaryPeerChannel ?: return
        val grant = lock.withLock {
            val tracker = streamById[streamId] ?: return@withLock 0
            tracker.pendingReplenish++
            val threshold = (tracker.window / 2).coerceAtLeast(1)
            if (tracker.pendingReplenish >= threshold) {
                val toGrant = tracker.pendingReplenish
                tracker.pendingReplenish = 0
                toGrant
            } else {
                0
            }
        }
        if (grant > 0) {
            creditGrantsSentState.value = creditGrantsSentState.value + 1
            runCatching {
                binary.sendBinary(
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_CREDIT,
                        flags = DevToolsRffi.FLAG_CREDIT_FLOW,
                        callId = streamId,
                        opIdOrStatus = grant,
                    ),
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out {
        val binary = channel as? BinaryPeerChannel
        if (binaryActive && binary != null) {
            val callId = lock.withLock {
                var next = ++binaryCallCounter
                if (next == 0) next = ++binaryCallCounter
                next
            }
            val reqUtf8 = json.encodeToString(operation.request, exchange.request).encodeToByteArray()
            val knownOpId = DevToolsRffi.opIdForService(operation.name)
            val isKnown = DevToolsRffi.serviceForOpId(knownOpId) == operation.name
            val askFrame = if (isKnown) {
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_ASK,
                    flags = DevToolsRffi.FLAG_NONE,
                    callId = callId,
                    opIdOrStatus = knownOpId,
                    payload = reqUtf8,
                )
            } else {
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_ASK,
                    flags = DevToolsRffi.FLAG_NAMED_OP,
                    callId = callId,
                    opIdOrStatus = knownOpId,
                    payload = DevToolsRffi.encodeNamedCall(operation.name, reqUtf8),
                )
            }
            val answer = pendingBinary.call(callId) { binary.sendBinary(askFrame) }
            if (answer.opIdOrStatus != DevToolsRffi.OK) {
                error(answer.payload.decodeToString().ifBlank { "Binary RPC failed (${answer.opIdOrStatus})" })
            }
            if ((answer.flags and DevToolsRffi.FLAG_STRUCT_BLOCK) != 0 && operation.name == DevToolsService.Semantics) {
                val isDelta = (answer.flags and DevToolsRffi.FLAG_RS_DELTA) != 0
                val fullBlock = semanticsLock.withLock {
                    if (isDelta) {
                        val base = lastRpcSemanticsBlock
                            ?: error("Received RSDLTA01 semantics delta without a cached base block")
                        val patched = DevToolsStructBlock.applyDelta(base, answer.payload)
                            ?: error("Failed to verify/apply RSDLTA01 semantics delta")
                        rsDeltaHitsState.value = rsDeltaHitsState.value + 1
                        lastRpcSemanticsBlock = patched
                        patched
                    } else {
                        lastRpcSemanticsBlock = answer.payload
                        answer.payload
                    }
                }
                val snapshot = DevToolsBinaryCodecs.decodeSemanticsSnapshot(fullBlock, verifyDigest = !isDelta)
                    ?: error("Failed to verify/decode RKSTRUCT semantics snapshot")
                return SemanticsResponse(snapshot) as Out
            }
            return json.decodeFromString(operation.response, answer.payload.decodeToString())
        }

        val id = lock.withLock { (++counter).toString() }
        val reply = pending.call(id) {
            channel.send(json.encodeToString<PeerEnvelope>(PeerEnvelope.Call(id, operation.name, json.encodeToString(operation.request, exchange.request))))
        }
        reply.failure?.let { error(it) }
        return json.decodeFromString(operation.response, reply.payload)
    }

    internal suspend fun pendingCount(): Int = pending.size + pendingBinary.size

    suspend fun emit(frame: CarrierFrame) {
        val binary = channel as? BinaryPeerChannel
        if (binaryActive && binary != null) {
            binary.sendBinary(
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_EVENT,
                    flags = DevToolsRffi.FLAG_NONE,
                    callId = 0,
                    opIdOrStatus = DevToolsRffi.OP_CARRIER,
                    payload = json.encodeToString(CarrierFrame.serializer(), frame).encodeToByteArray(),
                ),
            )
            return
        }
        val id = lock.withLock { (++counter).toString() }
        channel.send(json.encodeToString<PeerEnvelope>(PeerEnvelope.Carrier(id, frame)))
    }

    suspend fun openStream(
        capability: String,
        sinceSequence: Long = 0,
        initialCredits: Int = if (capability == AgentCapability.Screen) {
            DevToolsRffi.DEFAULT_SCREEN_CREDITS
        } else {
            DevToolsRffi.DEFAULT_TELEMETRY_CREDITS
        },
    ) {
        val binary = channel as? BinaryPeerChannel
        if (binaryActive && binary != null) {
            val tracker = lock.withLock {
                activeStreams.remove(capability)?.let { old -> streamById.remove(old.streamId) }
                var id = ++binaryCallCounter
                if (id == 0) id = ++binaryCallCounter
                StreamCreditTracker(id, capability, initialCredits.coerceAtLeast(1)).also {
                    activeStreams[capability] = it
                    streamById[id] = it
                }
            }
            binary.sendBinary(
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_OPEN,
                    flags = DevToolsRffi.FLAG_CREDIT_FLOW,
                    callId = tracker.streamId,
                    opIdOrStatus = DevToolsRffi.opIdForCapability(capability),
                    payload = DevToolsRffi.encodeStreamOpen(capability, sinceSequence, tracker.window),
                ),
            )
            return
        }
        emit(CarrierFrame.Subscribe(StreamSubscription(capability, sinceSequence)))
    }

    suspend fun closeStream(capability: String) {
        val binary = channel as? BinaryPeerChannel
        if (binaryActive && binary != null) {
            val streamId = lock.withLock {
                val removed = activeStreams.remove(capability)
                if (removed != null) streamById.remove(removed.streamId)
                removed?.streamId ?: 0
            }
            binary.sendBinary(
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_CANCEL,
                    flags = DevToolsRffi.FLAG_NONE,
                    callId = streamId,
                    opIdOrStatus = DevToolsRffi.opIdForCapability(capability),
                ),
            )
            return
        }
        emit(CarrierFrame.Unsubscribe(capability))
    }

    suspend fun pingBinary(token: String, timeoutMillis: Long): Boolean {
        val binary = channel as? BinaryPeerChannel ?: return false
        if (!binaryActive) return false
        return withTimeoutOrNull(timeoutMillis) {
            coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    binaryPongs.first { it == token }
                }
                binary.sendBinary(
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_PING,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = 0,
                        opIdOrStatus = DevToolsRffi.OK,
                        payload = DevToolsRffi.encodePing(token),
                    ),
                )
                waiter.await()
            }
        } != null
    }
}
