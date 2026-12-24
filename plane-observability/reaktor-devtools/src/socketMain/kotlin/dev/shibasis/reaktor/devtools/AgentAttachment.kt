package dev.shibasis.reaktor.devtools

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import dev.shibasis.reaktor.core.framework.Async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

/**
 * The workbench's end of the link.
 *
 * Reaching an agent is two steps that belong to different layers: something has to put a host port
 * onto the device — `adb forward`, `idb forward`, or nothing at all for a simulator — and then this
 * connects to that port. Keeping them apart is what lets one attachment implementation serve
 * Android, Apple and desktop agents without knowing which it is talking to.
 */
class AgentAttachment(
    private val scope: CoroutineScope,
    private val dial: suspend () -> PeerChannel,
    private val authenticate: (suspend (CarrierFrame.AuthChallenge) -> CarrierFrame.AuthResponse)? = null,
) : AutoCloseable {

    constructor(
        host: String,
        port: Int,
        scope: CoroutineScope,
        authenticate: (suspend (CarrierFrame.AuthChallenge) -> CarrierFrame.AuthResponse)? = null,
    ) : this(scope, { dialTcp(host, port) }, authenticate)

    private val client = DevToolsService()

    private val descriptorState = MutableStateFlow<AgentDescriptor?>(null)
    val descriptor: StateFlow<AgentDescriptor?> = descriptorState

    private val factFlow = MutableSharedFlow<Pair<String, AgentFact>>(extraBufferCapacity = 1024)
    val facts: SharedFlow<Pair<String, AgentFact>> = factFlow

    private val droppedState = MutableStateFlow(0L)

    private val connectedState = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = connectedState

    private val farewellState = MutableStateFlow<String?>(null)
    val farewell: StateFlow<String?> = farewellState

    private val wireProtocolState = MutableStateFlow(DevToolsProtocol.WireJsonV1)
    val wireProtocol: StateFlow<String> = wireProtocolState

    private val rsDeltaHitsState = MutableStateFlow(0L)
    val rsDeltaHits: StateFlow<Long> = rsDeltaHitsState

    private val creditGrantsSentState = MutableStateFlow(0L)
    val creditGrantsSent: StateFlow<Long> = creditGrantsSentState

    private val pongs = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Facts the agent discarded before we read them. Surfaced, never hidden. */
    val dropped: StateFlow<Long> = droppedState

    private var channel: PeerChannel? = null
    private var peer: PeerServiceClient? = null
    private var reader: Job? = null
    private var telemetryJobs: List<Job> = emptyList()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun attach(): AgentDescriptor {
        val opened = dial()
        channel = opened
        val authResultDeferred = kotlinx.coroutines.CompletableDeferred<CarrierFrame.AuthResult>()
        lateinit var peerClient: PeerServiceClient
        peerClient = PeerServiceClient(opened, scope) { frame ->
            when (frame) {
                is CarrierFrame.Hello -> {
                    descriptorState.value = frame.descriptor
                    if (!authResultDeferred.isCompleted) {
                        authResultDeferred.complete(CarrierFrame.AuthResult(true, "No authentication required"))
                    }
                }
                is CarrierFrame.Facts -> {
                    if (frame.droppedSinceCursor > 0) droppedState.value = frame.droppedSinceCursor
                    frame.facts.forEach { factFlow.emit(frame.capability to it) }
                }

                is CarrierFrame.Goodbye -> {
                    farewellState.value = frame.reason
                    if (!authResultDeferred.isCompleted && frame.reason == CarrierFrame.Goodbye.Unauthorized) {
                        authResultDeferred.complete(CarrierFrame.AuthResult(false, "Unauthorized"))
                    }
                }
                is CarrierFrame.Ping -> pongs.tryEmit(frame.token)
                is CarrierFrame.AuthChallenge -> {
                    val signer = authenticate
                    if (signer == null) {
                        authResultDeferred.complete(CarrierFrame.AuthResult(false, "Agent requires authentication"))
                    } else {
                        val response = runCatching { signer(frame) }.getOrNull()
                        if (response == null) {
                            authResultDeferred.complete(CarrierFrame.AuthResult(false, "Failed to sign authentication challenge"))
                        } else {
                            peerClient.emit(response)
                        }
                    }
                }
                is CarrierFrame.AuthResult -> {
                    if (!authResultDeferred.isCompleted) authResultDeferred.complete(frame)
                }
                else -> Unit
            }
        }
        peer = peerClient
        telemetryJobs.forEach { it.cancel() }
        telemetryJobs = listOf(
            scope.launch { peerClient.wireProtocol.collect { wireProtocolState.value = it } },
            scope.launch { peerClient.rsDeltaHits.collect { rsDeltaHitsState.value = it } },
            scope.launch { peerClient.creditGrantsSent.collect { creditGrantsSentState.value = it } },
        )
        reader = peerClient.start().also { job -> job.invokeOnCompletion { connectedState.value = false } }
        connectedState.value = true
        peerClient.negotiateBinary()
        if (authenticate != null) {
            val verdict = withTimeoutOrNull(3_000L) { authResultDeferred.await() }
                ?: error("Timed out waiting for authentication result from agent")
            check(verdict.accepted) { "Authentication rejected: ${verdict.reason}" }
        } else if (authResultDeferred.isCompleted) {
            val verdict = authResultDeferred.getCompleted()
            check(verdict.accepted) { "Authentication rejected: ${verdict.reason}" }
        }
        return peerClient.call(client.describe, DescribeRequest())
            .descriptor
            .also { descriptorState.value = it }
    }

    suspend fun ping(timeoutMillis: Long): Boolean {
        val token = Uuid.random().toString()
        val activePeer = requirePeer()
        if (wireProtocolState.value == DevToolsProtocol.WireRffi1) {
            return activePeer.pingBinary(token, timeoutMillis)
        }
        return withTimeoutOrNull(timeoutMillis) {
            coroutineScope {
                val reply = async(start = CoroutineStart.UNDISPATCHED) { pongs.first { it == token } }
                activePeer.emit(CarrierFrame.Ping(token))
                reply.await()
            }
        } != null
    }

    suspend fun describe(): AgentDescriptor =
        requirePeer().call(client.describe, DescribeRequest()).descriptor.also { descriptorState.value = it }

    suspend fun semantics(
        rootId: String = "",
        maxDepth: Int = 64,
        maxNodes: Int = 4096,
    ): SemanticsSnapshot =
        requirePeer().call(client.semantics, SemanticsRequest(rootId, maxDepth, maxNodes)).tree

    suspend fun logs(sinceSequence: Long = 0, limit: Int = 500): LogsResponse =
        requirePeer().call(client.logs, LogsRequest(sinceSequence, limit))

    suspend fun screenshot(): ScreenshotResponse =
        requirePeer().call(client.screenshot, ScreenshotRequest())

    suspend fun execute(
        capability: String,
        action: String,
        arguments: Map<String, String> = emptyMap(),
    ): AgentCommandResult = requirePeer()
        .call(client.command, CommandRequest(AgentCommand(Uuid.random().toString(), capability, action, arguments)))
        .result

    suspend fun subscribe(
        capability: String,
        sinceSequence: Long = 0,
        initialCredits: Int = if (capability == AgentCapability.Screen) {
            DevToolsRffi.DEFAULT_SCREEN_CREDITS
        } else {
            DevToolsRffi.DEFAULT_TELEMETRY_CREDITS
        },
    ) = requirePeer().openStream(capability, sinceSequence, initialCredits)

    suspend fun unsubscribe(capability: String) =
        requirePeer().closeStream(capability)

    private fun requirePeer(): PeerServiceClient =
        peer ?: error("Not attached; call attach() first")

    /** Closes the link cleanly. Prefer this to [close] when the caller can suspend. */
    suspend fun detach() {
        telemetryJobs.forEach { it.cancel() }
        telemetryJobs = emptyList()
        reader?.cancel()
        connectedState.value = false
        peer = null
        runCatching { channel?.close() }
        channel = null
    }

    override fun close() {
        telemetryJobs.forEach { it.cancel() }
        telemetryJobs = emptyList()
        reader?.cancel()
        connectedState.value = false
        peer = null
        val open = channel
        channel = null
        scope.launch { runCatching { open?.close() } }
    }
}

private suspend fun dialTcp(host: String, port: Int): PeerChannel {
    val selector = SelectorManager(Dispatchers.Async)
    return try {
        SocketPeerChannel(aSocket(selector).tcp().connect(host, port), selector)
    } catch (failure: Throwable) {
        selector.close()
        throw failure
    }
}

/**
 * Attaches to an agent that is only reachable through a forwarded port.
 *
 * The forwarding step is passed in rather than performed here, because it is the one part that
 * differs per platform — `adb forward` onto an abstract socket, `idb forward` over usbmux, or
 * nothing at all for a simulator — and because it belongs to the device layer, which this module
 * deliberately does not depend on.
 *
 * ```
 * attachThroughForward(scope) { port ->
 *     session.forward(port, RemoteSocket.LocalAbstract(DevToolsProtocol.AndroidSocketName))
 * }
 * ```
 */
suspend fun attachThroughForward(
    scope: CoroutineScope,
    host: String = "127.0.0.1",
    requestedPort: Int = 0,
    forward: suspend (localPort: Int) -> Int,
): Pair<AgentAttachment, AgentDescriptor> {
    val boundPort = forward(requestedPort)
    require(boundPort > 0) { "Forwarding did not report a usable local port" }
    val attachment = AgentAttachment(host, boundPort, scope)
    val descriptor = runCatching { attachment.attach() }.getOrElse { failure ->
        attachment.detach()
        throw IllegalStateException(
            "Port $boundPort is forwarded but no agent answered. Is this a build with DevTools " +
                "enabled, and is the app running?",
            failure,
        )
    }
    return attachment to descriptor
}
