package dev.shibasis.reaktor.remote.protocol

/** Single-owner session. Share [epochFence] across successive sessions for the same authenticated peer. */
class RffiSession(
    local: Hello = Hello(),
    epochFence: SessionEpochFence = SessionEpochFence(),
    requiredContracts: List<ServiceContract> = local.contracts,
) {
    init {
        require(local.contracts.containsAll(requiredContracts)) { "Required contracts must be advertised" }
    }

    private val control = SessionControl(local, epochFence, requiredContracts.toList())
    private val frames = SessionFrames(control)
    val phase: SessionPhase get() = control.phase
    val negotiated: Negotiated? get() = control.negotiated

    fun start(): RffiFrame = control.start()

    fun feed(bytes: ByteArray): List<SessionEvent> = buildList { feed(bytes) { add(it) } }

    fun feed(bytes: ByteArray, onEvent: (SessionEvent) -> Unit) {
        if (control.terminal) return
        control.fenceIfSuperseded()?.let { return onEvent(it) }
        try {
            control.decoder.feed(bytes, onFrame = { if (!control.terminal) onEvent(receive(it)) })
        } catch (_: IllegalArgumentException) {
            if (!control.terminal) onEvent(control.reject(RffiProtocol.ERR_BAD_FRAME))
        }
    }

    fun receive(frame: RffiFrame): SessionEvent {
        if (control.terminal) return SessionEvent.Rejected(RffiProtocol.ERR_CLOSED)
        control.fenceIfSuperseded()?.let { return it }
        return try {
            frames.receive(frame)
        } catch (_: IllegalArgumentException) {
            control.reject(RffiProtocol.ERR_BAD_FRAME)
        }
    }

    fun authenticate(verdict: Authentication): SessionEvent? = control.authenticate(verdict)

    /** Reserves a local call ID so a pending answer can arrive while draining. */
    fun beginCall(callId: Int): Boolean =
        active() && control.calls.begin(callId, control.limits)

    /** Reserves a stream's send window. */
    fun open(callId: Int): CreditWindow? =
        if (active()) control.calls.open(callId, control.limits) else null

    /** Checks the authenticated generation even when no new frames have arrived. */
    fun active(): Boolean = phase == SessionPhase.ACTIVE && control.fenceIfSuperseded() == null

    fun sendWindow(callId: Int): CreditWindow? =
        if (control.fenceIfSuperseded() == null) control.calls.sendWindow(callId) else null

    /** Releases processed item payloads and returns the negotiated byte credit to send to the peer. */
    fun acknowledgeReceived(callId: Int, bytes: Int, items: Int = 1): Credit? {
        if (control.fenceIfSuperseded() != null) return null
        return control.calls.acknowledge(callId, bytes, items).takeIf {
            requireNotNull(negotiated).has(Capability.CREDIT_BYTES)
        }
    }

    /** Emits a GOAWAY and drains work already accepted by either peer. */
    fun goAway(reason: Int): RffiFrame {
        check(control.fenceIfSuperseded() == null) { "Session epoch superseded" }
        check(phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING)
        val settings = requireNotNull(negotiated)
        check(settings.has(Capability.GOAWAY))
        val payload = GoAway(control.calls.lastAcceptedPeer, reason, settings.epoch).encode()
        control.drain()
        control.finishDraining()
        return RffiFrame(RffiHeader(RffiProtocol.KIND_GOAWAY, 0, 0, 0, payload.size), payload)
    }

    fun end(callId: Int) {
        control.calls.end(callId)
        control.finishDraining()
    }

    fun close() = control.close()
}
