package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.contract.Call
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid
import dev.shibasis.reaktor.service.contract.Served

/**
 * The server half of [DevToolsService], answered by a live [DevToolsAgent].
 *
 * Declaring the handlers here rather than in the agent keeps the agent free of the protocol: the
 * agent knows how to take a screenshot, this knows what a screenshot request looks like.
 */
class DevToolsHostService(private val agent: DevToolsAgent) : DevToolsService() {
    override val describe = super.describe.handle { DescribeResponse(agent.describe()) }

    override val semantics = super.semantics.handle { request -> SemanticsResponse(agent.semantics(request)) }

    override val logs = super.logs.handle { request ->
        val page = agent.logs.since(request.sinceSequence, request.limit)
        val entries = page.facts.filterIsInstance<AgentFact.Log>()
            .filter { it.level.ordinal >= request.minimumLevel.ordinal }
            .filter { request.subsystem.isBlank() || it.subsystem == request.subsystem }
        LogsResponse(entries, page.droppedSinceCursor)
    }

    override val screenshot = super.screenshot.handle { agent.screenshot() }

    override val command = super.command.handle { request -> CommandResponse(agent.execute(request.command)) }
}

/**
 * A place the workbench can connect to.
 *
 * The agent listens and the desktop dials, rather than the reverse, because that is what the
 * platform forwarding primitives already do: `adb forward` and usbmux both open a host-side socket
 * onto a device-side listener. Nothing here needs to discover an IP address.
 */
interface AgentTransport {
    /** Human-readable, and precise enough to tell the developer what to forward. */
    val description: String

    /** Suspends until a workbench connects. */
    suspend fun accept(): PeerChannel

    fun close()
}

expect fun devToolsTransport(port: Int = DevToolsProtocol.DefaultLoopbackPort): AgentTransport

expect fun devToolsTransport(applicationId: String): AgentTransport

expect fun devToolsTransport(applicationId: String, mode: DevToolsMode): AgentTransport

/**
 * Serves one agent over one transport.
 *
 * Connections are handled one at a time on purpose. Two workbenches attached to one app would both
 * be issuing writes into the same process with no arbitration between them, and a tool that lets
 * that happen silently is worse than one that makes the second developer wait.
 */
class DevToolsHost(
    private val agent: DevToolsAgent,
    private val transport: AgentTransport,
    private val scope: CoroutineScope = agent.scope(),
    private val authenticator: DevToolsAuthenticator? = if (agent.policy.allowedPublicKeys.isNotEmpty()) {
        DevToolsAuthenticator(
            agentId = agent.agentId,
            mode = agent.policy.mode,
            allowedKeys = agent.policy.allowedPublicKeys,
            nowMillis = agent::epochMillis,
        )
    } else null,
) {
    private class ActiveConnection(
        val channel: PeerChannel,
        @Volatile var binary: Boolean = false,
    )

    private val service = Served(DevToolsHostService(agent))
    private val serviceCalls by lazy { service.calls.associateBy { it.name } }
    private var connection: Job? = null
    private var current: ActiveConnection? = null
    private var listening: Job? = null
    private var sleepWatcher: Job? = null

    fun start(): Job = scope.launch {
        if (agent.policy.mode == DevToolsMode.Disabled) return@launch
        sleepWatcher?.cancel()
        sleepWatcher = scope.launch {
            var wasAwake = agent.awake.value
            agent.awake.collect { isAwake ->
                if (wasAwake && !isAwake) {
                    runCatching { transport.close() }
                    connection?.cancel()
                    connection = null
                    current?.let { active -> runCatching { active.channel.close() } }
                    current = null
                }
                wasAwake = isAwake
            }
        }
        var failures = 0
        while (isActive) {
            if (!agent.awake.value) {
                agent.awake.first { it }
            }
            val channel = try {
                transport.accept()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                delay(RelistenBackoffMillis shl failures.coerceAtMost(MaxBackoffDoublings))
                failures++
                continue
            }
            failures = 0
            if (!agent.awake.value) {
                runCatching { channel.close() }
                continue
            }
            current?.let { previous ->
                emitDirect(previous, CarrierFrame.Goodbye(CarrierFrame.Goodbye.Replaced))
                delay(GoodbyeGraceMillis)
            }
            connection?.cancelAndJoin()
            val active = ActiveConnection(channel)
            current = active
            connection = launch { serve(active) }
        }
    }.also { listening = it }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun serve(active: ActiveConnection) {
        val channel = active.channel
        if (channel !is BinaryPeerChannel) {
            serveNdjson(active, initialLine = null, preBuffered = null)
            return
        }
        val inbox = Channel<WireMessage>(capacity = 256)
        val pump = scope.launch {
            try {
                channel.incomingWire.collect { inbox.send(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            } finally {
                inbox.close()
            }
        }
        val first = withTimeoutOrNull(BinaryNegotiateMillis) { inbox.receiveCatching().getOrNull() }
        if (first is WireMessage.Binary && first.frame.kind == DevToolsRffi.KIND_HANDSHAKE) {
            active.binary = true
            try {
                val accepted = DevToolsRffi.negotiate(first.frame) ?: return
                serveBinary(active, channel, inbox, accepted)
            } finally {
                pump.cancelAndJoin()
                inbox.close()
            }
        } else {
            val initialLine = (first as? WireMessage.Text)?.text
            try {
                serveNdjson(active, initialLine = initialLine, preBuffered = inbox)
            } finally {
                pump.cancelAndJoin()
                inbox.close()
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun serveBinary(
        active: ActiveConnection,
        channel: BinaryPeerChannel,
        inbox: Channel<WireMessage>,
        accepted: Int,
    ) {
        val deltas = accepted and DevToolsRffi.FLAG_RS_DELTA != 0
        val scheduler = PriorityWireScheduler<DevToolsRffiFrame>()
        val writerJob = scheduler.start(scope) { frame ->
            runCatching { channel.sendBinary(frame) }
        }

        val auth = authenticator
        val authenticated = CompletableDeferred<Boolean>()
        if (auth == null || !auth.required) {
            authenticated.complete(true)
        }
        var activeChallenge: CarrierFrame.AuthChallenge? = null

        val subscriptions = mutableMapOf<String, Job>()
        val streamIdByCapability = mutableMapOf<String, Int>()
        val capabilityByStreamId = mutableMapOf<Int, String>()
        val creditGates = mutableMapOf<Int, StreamCreditGate>()
        val subLock = Mutex()
        val rpcSemanticsLock = Mutex()
        var lastRpcSemanticsBlock: ByteArray? = null

        fun carrierFrame(frame: CarrierFrame): DevToolsRffiFrame = DevToolsRffiFrame(
            kind = DevToolsRffi.KIND_EVENT,
            flags = DevToolsRffi.FLAG_NONE,
            callId = 0,
            opIdOrStatus = DevToolsRffi.OP_CARRIER,
            payload = json.encodeToString(CarrierFrame.serializer(), frame).encodeToByteArray(),
        )

        suspend fun emitCarrier(priority: WirePriority, frame: CarrierFrame) {
            runCatching { scheduler.send(priority, carrierFrame(frame)) }
        }

        suspend fun cancelBinaryStream(capability: String) {
            val (job, gate) = subLock.withLock {
                val oldId = streamIdByCapability.remove(capability)
                if (oldId != null) capabilityByStreamId.remove(oldId)
                subscriptions.remove(capability) to oldId?.let { creditGates.remove(it) }
            }
            gate?.close()
            job?.cancel()
        }

        suspend fun openBinaryStream(streamId: Int, capability: String, sinceSequence: Long, initialCredits: Int) {
            if (capability == AgentCapability.Screen &&
                agent.policy.mode != DevToolsMode.DebugFull &&
                !agent.policy.captureScreenInRelease
            ) {
                scheduler.send(
                    WirePriority.Control,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_END,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.ERR_UNAUTHORIZED,
                    ),
                )
                return
            }
            val stream = agent.stream(capability) ?: run {
                scheduler.send(
                    WirePriority.Control,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_END,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.ERR_UNKNOWN_OP,
                    ),
                )
                return
            }
            cancelBinaryStream(capability)
            val effectiveCredits = if (initialCredits > 0) initialCredits else {
                if (capability == AgentCapability.Screen) DevToolsRffi.DEFAULT_SCREEN_CREDITS
                else DevToolsRffi.DEFAULT_TELEMETRY_CREDITS
            }
            val gate = StreamCreditGate(effectiveCredits)
            val priority = priorityForCapability(capability)
            val opId = DevToolsRffi.opIdForCapability(capability)

            val job = scope.launch {
                val liveCapacity = if (capability == AgentCapability.Screen) 1 else 512
                val live = Channel<AgentFact>(capacity = liveCapacity, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    stream.facts.collect { live.trySend(it) }
                }
                var lastScreenSemanticsBlock: ByteArray? = null
                var lastScreenSemanticsDigest: ByteArray = ByteArray(0)
                try {
                    val backlog = stream.since(sinceSequence)
                    var lastSent = sinceSequence
                    if (backlog.facts.isNotEmpty()) {
                        if (capability == AgentCapability.Screen) {
                            val latest = backlog.facts.last()
                            lastSent = latest.sequence
                            if (gate.acquire()) {
                                val (nextBlock, nextDigest) = sendBinaryFact(
                                    scheduler = scheduler,
                                    priority = priority,
                                    streamId = streamId,
                                    opId = opId,
                                    capability = capability,
                                    fact = latest,
                                    lastSemanticsBlock = lastScreenSemanticsBlock.takeIf { deltas },
                                    lastSemanticsDigest = lastScreenSemanticsDigest,
                                )
                                lastScreenSemanticsBlock = nextBlock
                                lastScreenSemanticsDigest = nextDigest
                            }
                        } else if (capability == AgentCapability.FrameVitals ||
                            capability == AgentCapability.MemoryVitals ||
                            capability == AgentCapability.FfiCalls
                        ) {
                            for (fact in backlog.facts) {
                                lastSent = fact.sequence
                                if (!gate.acquire()) return@launch
                                sendBinaryFact(
                                    scheduler = scheduler,
                                    priority = priority,
                                    streamId = streamId,
                                    opId = opId,
                                    capability = capability,
                                    fact = fact,
                                    lastSemanticsBlock = null,
                                    lastSemanticsDigest = ByteArray(0),
                                )
                            }
                        } else {
                            lastSent = backlog.facts.last().sequence
                            if (!gate.acquire()) return@launch
                            val batch = CarrierFrame.Facts(capability, backlog.facts, backlog.droppedSinceCursor)
                            scheduler.send(
                                priority,
                                DevToolsRffiFrame(
                                    kind = DevToolsRffi.KIND_ITEM,
                                    flags = DevToolsRffi.FLAG_NONE,
                                    callId = streamId,
                                    opIdOrStatus = opId,
                                    payload = json.encodeToString(CarrierFrame.Facts.serializer(), batch).encodeToByteArray(),
                                ),
                            )
                        }
                    }
                    agent.subscribed(capability)
                    for (fact in live) {
                        if (fact.sequence > lastSent) {
                            lastSent = fact.sequence
                            if (!gate.acquire()) break
                            val (nextBlock, nextDigest) = sendBinaryFact(
                                scheduler = scheduler,
                                priority = priority,
                                streamId = streamId,
                                opId = opId,
                                capability = capability,
                                fact = fact,
                                lastSemanticsBlock = lastScreenSemanticsBlock.takeIf { deltas },
                                lastSemanticsDigest = lastScreenSemanticsDigest,
                            )
                            lastScreenSemanticsBlock = nextBlock
                            lastScreenSemanticsDigest = nextDigest
                        }
                    }
                } finally {
                    collector.cancel()
                    live.close()
                }
            }
            subLock.withLock {
                subscriptions[capability] = job
                streamIdByCapability[capability] = streamId
                capabilityByStreamId[streamId] = capability
                creditGates[streamId] = gate
            }
        }

        suspend fun handleBinaryAsk(frame: DevToolsRffiFrame) {
            val isAuthed = authenticated.isCompleted && authenticated.getCompleted()
            if (!isAuthed) {
                scheduler.send(
                    WirePriority.Control,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ANSWER,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = frame.callId,
                        opIdOrStatus = DevToolsRffi.ERR_UNAUTHORIZED,
                        payload = "Authentication required".encodeToByteArray(),
                    ),
                )
                return
            }
            val (opName, reqBytes) = if ((frame.flags and DevToolsRffi.FLAG_NAMED_OP) != 0) {
                DevToolsRffi.decodeNamedCall(frame.payload)?.takeIf {
                    DevToolsRffi.opIdForService(it.first) == frame.opIdOrStatus
                } ?: run {
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.ERR_BAD_FRAME,
                            payload = "Malformed named op payload".encodeToByteArray(),
                        ),
                    )
                    return
                }
            } else {
                val resolved = DevToolsRffi.serviceForOpId(frame.opIdOrStatus)
                if (resolved == null) {
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.ERR_UNKNOWN_OP,
                            payload = "Unknown binary opId ${frame.opIdOrStatus}".encodeToByteArray(),
                        ),
                    )
                    return
                }
                resolved to frame.payload
            }
            val operation = serviceCalls[opName]
            if (operation == null) {
                scheduler.send(
                    WirePriority.Control,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ANSWER,
                        callId = frame.callId,
                        opIdOrStatus = DevToolsRffi.ERR_UNKNOWN_OP,
                        payload = "No handler for operation '$opName'".encodeToByteArray(),
                    ),
                )
                return
            }
            if (opName == DevToolsService.Semantics) {
                runCatchingCancellable {
                    val request = json.decodeFromString(SemanticsRequest.serializer(), reqBytes.decodeToString())
                    val snapshot = agent.semantics(request)
                    val fullBlock = DevToolsBinaryCodecs.encodeSemanticsSnapshot(snapshot)
                    val (flags, payload) = rpcSemanticsLock.withLock {
                        val delta = lastRpcSemanticsBlock?.takeIf { deltas }?.let {
                            DevToolsStructBlock.diffDelta(it, fullBlock)
                        }
                        lastRpcSemanticsBlock = fullBlock
                        if (delta != null) {
                            (DevToolsRffi.FLAG_STRUCT_BLOCK or DevToolsRffi.FLAG_RS_DELTA) to delta
                        } else {
                            DevToolsRffi.FLAG_STRUCT_BLOCK to fullBlock
                        }
                    }
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            flags = flags,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.OK,
                            payload = payload,
                        ),
                    )
                }.onFailure { err ->
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.ERR_REJECTED,
                            payload = (err.message ?: err.toString()).encodeToByteArray(),
                        ),
                    )
                }
                return
            }
            runCatchingCancellable {
                invokeServiceJson(operation, reqBytes.decodeToString())
            }.fold(
                onSuccess = { responseJson ->
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            flags = DevToolsRffi.FLAG_NONE,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.OK,
                            payload = responseJson.encodeToByteArray(),
                        ),
                    )
                },
                onFailure = { err ->
                    scheduler.send(
                        WirePriority.Control,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ANSWER,
                            flags = DevToolsRffi.FLAG_NONE,
                            callId = frame.callId,
                            opIdOrStatus = DevToolsRffi.ERR_REJECTED,
                            payload = (err.message ?: err.toString()).encodeToByteArray(),
                        ),
                    )
                },
            )
        }

        val reader = scope.launch {
            for (msg in inbox) {
                val frame = (msg as? WireMessage.Binary)?.frame ?: continue
                when (frame.kind) {
                    DevToolsRffi.KIND_PING -> {
                        val decoded = DevToolsRffi.decodePing(frame.payload)
                        val token = decoded?.first ?: frame.payload.decodeToString()
                        scheduler.send(
                            WirePriority.Control,
                            DevToolsRffiFrame(
                                kind = DevToolsRffi.KIND_PONG,
                                flags = DevToolsRffi.FLAG_NONE,
                                callId = frame.callId,
                                opIdOrStatus = DevToolsRffi.OK,
                                payload = DevToolsRffi.encodePing(token, DevToolsClock.nanos()),
                            ),
                        )
                    }

                    DevToolsRffi.KIND_ASK -> {
                        launch { handleBinaryAsk(frame) }
                    }

                    DevToolsRffi.KIND_OPEN -> {
                        if (!(authenticated.isCompleted && authenticated.getCompleted())) continue
                        val req = DevToolsRffi.decodeStreamOpen(frame.payload) ?: continue
                        if (DevToolsRffi.opIdForCapability(req.capability) != frame.opIdOrStatus) continue
                        if (accepted and DevToolsRffi.FLAG_CREDIT_FLOW == 0) continue
                        openBinaryStream(frame.callId, req.capability, req.sinceSequence, req.initialCredits)
                    }

                    DevToolsRffi.KIND_CREDIT -> {
                        val gate = subLock.withLock { creditGates[frame.callId] }
                        gate?.grant(frame.opIdOrStatus)
                    }

                    DevToolsRffi.KIND_CANCEL -> {
                        val cap = subLock.withLock {
                            capabilityByStreamId[frame.callId] ?: DevToolsRffi.capabilityForOpId(frame.opIdOrStatus)
                        }
                        if (cap != null) cancelBinaryStream(cap)
                    }

                    DevToolsRffi.KIND_EVENT -> {
                        if (frame.opIdOrStatus != DevToolsRffi.OP_CARRIER) continue
                        val carrier = runCatching {
                            json.decodeFromString(CarrierFrame.serializer(), frame.payload.decodeToString())
                        }.getOrNull() ?: continue
                        if (!(authenticated.isCompleted && authenticated.getCompleted())) {
                            if (carrier is CarrierFrame.AuthResponse && auth != null) {
                                val challenge = activeChallenge
                                val verdict = if (challenge != null) auth.verify(challenge, carrier)
                                else AuthVerification(false, "No active authentication challenge")
                                emitCarrier(
                                    WirePriority.Control,
                                    CarrierFrame.AuthResult(verdict.accepted, verdict.detail, agent.leaseDeadlineMillis.value),
                                )
                                authenticated.complete(verdict.accepted)
                            }
                            continue
                        }
                        when (carrier) {
                            is CarrierFrame.Subscribe -> {
                                val fallbackStreamId = -DevToolsRffi.opIdForCapability(carrier.subscription.capability).let {
                                    if (it == 0) 1 else kotlin.math.abs(it)
                                }
                                openBinaryStream(
                                    streamId = fallbackStreamId,
                                    capability = carrier.subscription.capability,
                                    sinceSequence = carrier.subscription.sinceSequence,
                                    initialCredits = Int.MAX_VALUE / 4,
                                )
                            }
                            is CarrierFrame.Unsubscribe -> cancelBinaryStream(carrier.capability)
                            is CarrierFrame.Command -> {
                                val result = agent.execute(carrier.request)
                                emitCarrier(WirePriority.Control, CarrierFrame.Result(result))
                            }
                            is CarrierFrame.Ping -> emitCarrier(
                                WirePriority.Control,
                                CarrierFrame.Ping(carrier.token, DevToolsClock.nanos()),
                            )
                            else -> Unit
                        }
                    }

                    else -> Unit
                }
            }
        }

        try {
            // Acknowledge RFFI/1 binary session immediately on the Control lane.
            scheduler.send(
                WirePriority.Control,
                DevToolsRffiFrame(
                    kind = DevToolsRffi.KIND_HANDSHAKE,
                    flags = accepted,
                    callId = 0,
                    opIdOrStatus = DevToolsRffi.VERSION,
                ),
            )
            if (auth != null && auth.required) {
                if (auth.isLockedOut()) {
                    emitCarrier(WirePriority.Control, CarrierFrame.AuthResult(false, "Authenticator temporarily locked out"))
                    emitCarrier(WirePriority.Control, CarrierFrame.Goodbye(CarrierFrame.Goodbye.Unauthorized))
                    delay(GoodbyeGraceMillis)
                    return
                }
                val challenge = auth.issueChallenge().also { activeChallenge = it }
                emitCarrier(WirePriority.Control, challenge)
                val ok = withTimeoutOrNull(AuthDeadlineMillis) { authenticated.await() } == true
                if (!ok) {
                    emitCarrier(WirePriority.Control, CarrierFrame.Goodbye(CarrierFrame.Goodbye.Unauthorized))
                    delay(GoodbyeGraceMillis)
                    return
                }
            }

            emitCarrier(WirePriority.Control, CarrierFrame.Hello(agent.describe()))
            val pending = agent.crashes.latest()
            if (pending.facts.isNotEmpty()) {
                emitCarrier(WirePriority.Telemetry, CarrierFrame.Facts(AgentCapability.Crash, pending.facts))
                agent.crashes.clear()
            }
            reader.join()
        } finally {
            subLock.withLock {
                creditGates.values.forEach { it.close() }
                creditGates.clear()
                subscriptions.values.forEach { it.cancel() }
                subscriptions.clear()
                streamIdByCapability.clear()
                capabilityByStreamId.clear()
            }
            withContext(NonCancellable) {
                scheduler.close()
                writerJob.cancelAndJoin()
                channel.close()
                reader.cancelAndJoin()
            }
            if (current === active) current = null
            if (agent.policy.dormant) {
                val deadline = agent.leaseDeadlineMillis.value
                if (deadline == null || agent.epochMillis() >= deadline) agent.sleep()
            }
        }
    }

    private suspend fun sendBinaryFact(
        scheduler: PriorityWireScheduler<DevToolsRffiFrame>,
        priority: WirePriority,
        streamId: Int,
        opId: Int,
        capability: String,
        fact: AgentFact,
        lastSemanticsBlock: ByteArray?,
        lastSemanticsDigest: ByteArray,
    ): Pair<ByteArray?, ByteArray> {
        when (fact) {
            is AgentFact.Screen -> {
                var nextBlock = lastSemanticsBlock
                var nextDigest = lastSemanticsDigest
                val nodes = fact.nodes
                if (nodes != null) {
                    val fullTree = DevToolsBinaryCodecs.encodeSemanticsSnapshot(
                        SemanticsSnapshot(nodes = nodes, capturedAtNanos = fact.monotonicNanos),
                    )
                    val treeDigest = fullTree.copyOfRange(
                        DevToolsStructBlock.HDR_OFF_DIGEST,
                        DevToolsStructBlock.HDR_SIZE,
                    )
                    val delta = lastSemanticsBlock?.let { DevToolsStructBlock.diffDelta(it, fullTree) }
                    val (treeFlags, treePayload) = if (delta != null) {
                        (DevToolsRffi.FLAG_STRUCT_BLOCK or DevToolsRffi.FLAG_RS_DELTA) to delta
                    } else {
                        DevToolsRffi.FLAG_STRUCT_BLOCK to fullTree
                    }
                    scheduler.send(
                        priority,
                        DevToolsRffiFrame(
                            kind = DevToolsRffi.KIND_ITEM,
                            flags = treeFlags,
                            callId = streamId,
                            opIdOrStatus = DevToolsRffi.OP_SEMANTICS,
                            payload = treePayload,
                        ),
                    )
                    nextBlock = fullTree
                    nextDigest = treeDigest
                }
                val rawBytes = fact.resolvedJpegBytes() ?: ByteArray(0)
                val encodedScreen = DevToolsBinaryCodecs.encodeScreenFrame(
                    DevToolsBinaryCodecs.BinaryScreenFrame(
                        sequence = fact.sequence,
                        monotonicNanos = fact.monotonicNanos,
                        widthPixels = fact.widthPixels,
                        heightPixels = fact.heightPixels,
                        imageWidth = fact.imageWidth,
                        imageHeight = fact.imageHeight,
                        density = fact.density,
                        jpegBytes = rawBytes,
                        treeDigest128 = if (nodes != null) nextDigest else ByteArray(0),
                        perturbed = fact.perturbed,
                    ),
                    includeDigest = false,
                )
                scheduler.send(
                    priority,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ITEM,
                        flags = DevToolsRffi.FLAG_STRUCT_BLOCK,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.OP_STREAM_SCREEN,
                        payload = encodedScreen,
                    ),
                )
                return nextBlock to nextDigest
            }

            is AgentFact.Frame -> {
                scheduler.send(
                    priority,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ITEM,
                        flags = DevToolsRffi.FLAG_STRUCT_BLOCK,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.OP_STREAM_FRAMES,
                        payload = DevToolsBinaryCodecs.encodeFrameVital(fact),
                    ),
                )
            }

            is AgentFact.Memory -> {
                scheduler.send(
                    priority,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ITEM,
                        flags = DevToolsRffi.FLAG_STRUCT_BLOCK,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.OP_STREAM_MEMORY,
                        payload = DevToolsBinaryCodecs.encodeMemoryVital(fact),
                    ),
                )
            }

            is AgentFact.FfiCall -> {
                scheduler.send(
                    priority,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ITEM,
                        flags = DevToolsRffi.FLAG_STRUCT_BLOCK,
                        callId = streamId,
                        opIdOrStatus = DevToolsRffi.OP_STREAM_FFI,
                        payload = DevToolsBinaryCodecs.encodeFfiCall(fact),
                    ),
                )
            }

            else -> {
                val batch = CarrierFrame.Facts(capability, listOf(fact))
                scheduler.send(
                    priority,
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_ITEM,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = streamId,
                        opIdOrStatus = opId,
                        payload = json.encodeToString(CarrierFrame.Facts.serializer(), batch).encodeToByteArray(),
                    ),
                )
            }
        }
        return lastSemanticsBlock to lastSemanticsDigest
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun invokeServiceJson(operation: Call<*, *>, payload: String): String {
        val typed = operation as Call<Any?, Any?>
        val response = service.call(typed, json.decodeFromString(typed.request, payload))
        return json.encodeToString(typed.response, response)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun serveNdjson(
        active: ActiveConnection,
        initialLine: String?,
        preBuffered: Channel<WireMessage>?,
    ) {
        val channel = active.channel
        val scheduler = PriorityWireScheduler<String>()
        val writerJob = scheduler.start(scope) { encoded ->
            runCatching { channel.send(encoded) }
        }
        val textFlow: Flow<String> = if (preBuffered != null) {
            flow {
                if (initialLine != null) emit(initialLine)
                for (msg in preBuffered) {
                    if (msg is WireMessage.Text) emit(msg.text)
                }
            }
        } else {
            channel.incoming
        }
        val prioritizedChannel = object : PeerChannel {
            override val incoming: Flow<String> = textFlow
            override suspend fun send(message: String) {
                // RPC replies always travel on the Control lane so they never wait behind screen frames.
                scheduler.send(WirePriority.Control, message)
            }
            override suspend fun close() = channel.close()
        }

        val auth = authenticator
        val authenticated = CompletableDeferred<Boolean>()
        if (auth == null || !auth.required) {
            authenticated.complete(true)
        }
        var activeChallenge: CarrierFrame.AuthChallenge? = null

        val gatedChannel = if (auth == null || !auth.required) prioritizedChannel else {
            object : PeerChannel {
                override val incoming: Flow<String> = flow {
                    textFlow.collect { raw ->
                        if (authenticated.isCompleted && authenticated.getCompleted()) {
                            emit(raw)
                            return@collect
                        }
                        val env = runCatching { json.decodeFromString<PeerEnvelope>(raw) }.getOrNull()
                        val frame = (env as? PeerEnvelope.Carrier)?.frame
                        if (frame is CarrierFrame.AuthResponse) {
                            val challenge = activeChallenge
                            val verdict = if (challenge != null) auth.verify(challenge, frame)
                            else AuthVerification(false, "No active authentication challenge")
                            emitScheduled(
                                scheduler,
                                WirePriority.Control,
                                CarrierFrame.AuthResult(verdict.accepted, verdict.detail, agent.leaseDeadlineMillis.value),
                            )
                            authenticated.complete(verdict.accepted)
                        } else if (env is PeerEnvelope.Call) {
                            val reject = PeerEnvelope.Reply(env.id, "", "Authentication required")
                            scheduler.send(WirePriority.Control, json.encodeToString<PeerEnvelope>(reject))
                        }
                    }
                }
                override suspend fun send(message: String) = prioritizedChannel.send(message)
                override suspend fun close() = prioritizedChannel.close()
            }
        }

        val subscriptions = mutableMapOf<String, Job>()
        val host = PeerServiceHost(service, gatedChannel, scope) { frame ->
            when (frame) {
                is CarrierFrame.Subscribe -> subscribe(frame.subscription, scheduler, subscriptions)
                is CarrierFrame.Unsubscribe -> subscriptions.remove(frame.capability)?.cancel()
                is CarrierFrame.Command -> {
                    val result = agent.execute(frame.request)
                    emitScheduled(scheduler, WirePriority.Control, CarrierFrame.Result(result))
                }

                is CarrierFrame.Ping -> emitScheduled(
                    scheduler,
                    WirePriority.Control,
                    CarrierFrame.Ping(frame.token, DevToolsClock.nanos()),
                )

                else -> Unit
            }
        }
        val reader = host.start()

        try {
            if (auth != null && auth.required) {
                if (auth.isLockedOut()) {
                    emitScheduled(
                        scheduler,
                        WirePriority.Control,
                        CarrierFrame.AuthResult(false, "Authenticator temporarily locked out"),
                    )
                    emitScheduled(scheduler, WirePriority.Control, CarrierFrame.Goodbye(CarrierFrame.Goodbye.Unauthorized))
                    delay(GoodbyeGraceMillis)
                    return
                }
                val challenge = auth.issueChallenge().also { activeChallenge = it }
                emitScheduled(scheduler, WirePriority.Control, challenge)
                val ok = withTimeoutOrNull(AuthDeadlineMillis) { authenticated.await() } == true
                if (!ok) {
                    emitScheduled(
                        scheduler,
                        WirePriority.Control,
                        CarrierFrame.Goodbye(CarrierFrame.Goodbye.Unauthorized),
                    )
                    delay(GoodbyeGraceMillis)
                    return
                }
            }

            emitScheduled(scheduler, WirePriority.Control, CarrierFrame.Hello(agent.describe()))
            // Anything the app crashed on since the last attach is delivered before live facts, so the
            // first thing a developer sees is the failure rather than whatever happened after it.
            val pending = agent.crashes.latest()
            if (pending.facts.isNotEmpty()) {
                emitScheduled(scheduler, WirePriority.Telemetry, CarrierFrame.Facts(AgentCapability.Crash, pending.facts))
                agent.crashes.clear()
            }
            reader.join()
        } finally {
            subscriptions.values.forEach { it.cancel() }
            withContext(NonCancellable) {
                scheduler.close()
                writerJob.cancelAndJoin()
                channel.close()
                reader.cancelAndJoin()
            }
            if (current === active) current = null
            if (agent.policy.dormant) {
                val deadline = agent.leaseDeadlineMillis.value
                if (deadline == null || agent.epochMillis() >= deadline) agent.sleep()
            }
        }
    }

    private fun subscribe(
        subscription: StreamSubscription,
        scheduler: PriorityWireScheduler<String>,
        subscriptions: MutableMap<String, Job>,
    ) {
        if (subscription.capability == AgentCapability.Screen &&
            agent.policy.mode != DevToolsMode.DebugFull &&
            !agent.policy.captureScreenInRelease
        ) {
            return
        }
        val stream = agent.stream(subscription.capability) ?: return
        val priority = priorityForCapability(subscription.capability)
        subscriptions.remove(subscription.capability)?.cancel()
        subscriptions[subscription.capability] = scope.launch {
            // Subscribe to live facts BEFORE reading the backlog so concurrent emissions are never
            // lost between `since()` and `collect()`. Deduplicate by monotonic sequence.
            val live = Channel<AgentFact>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                stream.facts.collect { live.trySend(it) }
            }
            try {
                val backlog = stream.since(subscription.sinceSequence)
                var lastSent = subscription.sinceSequence
                if (backlog.facts.isNotEmpty()) {
                    lastSent = backlog.facts.last().sequence
                    val normalized = backlog.facts.map { if (it is AgentFact.Screen) it.withBase64() else it }
                    emitScheduled(
                        scheduler,
                        priority,
                        CarrierFrame.Facts(subscription.capability, normalized, backlog.droppedSinceCursor),
                    )
                }
                agent.subscribed(subscription.capability)
                for (fact in live) {
                    if (fact.sequence > lastSent) {
                        lastSent = fact.sequence
                        val normalized = if (fact is AgentFact.Screen) fact.withBase64() else fact
                        emitScheduled(scheduler, priority, CarrierFrame.Facts(subscription.capability, listOf(normalized)))
                    }
                }
            } finally {
                collector.cancel()
                live.close()
            }
        }
    }

    private fun priorityForCapability(capability: String): WirePriority = when (capability) {
        AgentCapability.Screen, AgentCapability.GraphShape -> WirePriority.BulkMedia
        else -> WirePriority.Telemetry
    }

    private suspend fun emitScheduled(
        scheduler: PriorityWireScheduler<String>,
        priority: WirePriority,
        frame: CarrierFrame,
    ) {
        val envelope = PeerEnvelope.Carrier(Uuid.random().toString(), frame)
        runCatching {
            scheduler.send(priority, json.encodeToString<PeerEnvelope>(envelope))
        }
    }

    private suspend fun emitDirect(active: ActiveConnection, frame: CarrierFrame) {
        runCatching {
            if (active.binary && active.channel is BinaryPeerChannel) {
                active.channel.sendBinary(
                    DevToolsRffiFrame(
                        kind = DevToolsRffi.KIND_EVENT,
                        flags = DevToolsRffi.FLAG_NONE,
                        callId = 0,
                        opIdOrStatus = DevToolsRffi.OP_CARRIER,
                        payload = json.encodeToString(CarrierFrame.serializer(), frame).encodeToByteArray(),
                    ),
                )
            } else {
                val envelope = PeerEnvelope.Carrier(Uuid.random().toString(), frame)
                active.channel.send(json.encodeToString<PeerEnvelope>(envelope))
            }
        }
    }

    fun stop() {
        sleepWatcher?.cancel()
        sleepWatcher = null
        listening?.cancel()
        connection?.cancel()
        transport.close()
    }
}

private const val RelistenBackoffMillis = 250L
private const val GoodbyeGraceMillis = 100L
private const val MaxBackoffDoublings = 4
private const val AuthDeadlineMillis = 2_500L
private const val BinaryNegotiateMillis = 50L
