package dev.shibasis.reaktor.remote.protocol

internal class SessionControl(
    private val local: Hello,
    private val epochFence: SessionEpochFence,
    private val requiredContracts: List<ServiceContract>,
) {
    private var peerEpoch: Long? = null
    var phase: SessionPhase = SessionPhase.NEW
        private set
    var negotiated: Negotiated? = null
        private set
    val calls = SessionCalls()
    val decoder = RffiFrameDecoder()
    val terminal: Boolean get() = phase == SessionPhase.FENCED || phase == SessionPhase.CLOSED
    val limits: SessionLimits get() = requireNotNull(negotiated).limits

    fun start(): RffiFrame {
        check(fenceIfSuperseded() == null) { "Session epoch superseded during authentication" }
        phase = SessionLifecycle.step(phase, SessionLifecycle.hello)
        if (phase == SessionPhase.ACTIVE) activateDecoder()
        val payload = local.encode()
        return RffiFrame(RffiHeader(RffiProtocol.KIND_HANDSHAKE, 0, 0, 0, payload.size), payload)
    }

    fun receiveHello(frame: RffiFrame): SessionEvent {
        if (!SessionLifecycle.isOpen(phase, SessionLifecycle.receive)) return reject(RffiProtocol.ERR_BAD_FRAME)
        validateHeader(frame.header, RffiProtocol.PREAUTH_FRAME_BYTES)
        val peer = Hello.decode(frame.payload)
        negotiated = agreeOnHello(local, peer, requiredContracts) ?: return reject(RffiProtocol.ERR_CONTRACT_DRIFT)
        peerEpoch = peer.epoch
        phase = SessionLifecycle.step(phase, SessionLifecycle.receive)
        decoder.receivedHello()
        return SessionEvent.Authenticate(peer)
    }

    fun authenticate(verdict: Authentication): SessionEvent? {
        check(SessionLifecycle.isOpen(phase, SessionLifecycle.authenticate)) { "No pending peer authentication" }
        return when (verdict) {
            is Authentication.Accepted -> activate(verdict.epoch)
            Authentication.Rejected -> reject(RffiProtocol.ERR_UNAUTHORIZED)
        }
    }

    private fun activate(epoch: Long): SessionEvent? {
        if (epoch != peerEpoch || epoch != local.epoch || !epochFence.advance(epoch)) return fence()
        peerEpoch = null
        phase = SessionLifecycle.step(phase, SessionLifecycle.authenticate)
        if (phase == SessionPhase.ACTIVE) activateDecoder()
        return null
    }

    private fun activateDecoder() = decoder.authenticate(limits.maxFrameBytes)

    fun fenceIfSuperseded(): SessionEvent? {
        val epoch = negotiated?.epoch ?: return null
        val authenticated = phase == SessionPhase.PEER_VERIFIED ||
            phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING
        return if (authenticated && !epochFence.isCurrent(epoch)) fence() else null
    }

    fun drain() {
        if (phase == SessionPhase.ACTIVE) phase = SessionLifecycle.step(phase, SessionLifecycle.drain)
    }

    fun finishDraining() {
        if (phase == SessionPhase.DRAINING && calls.empty) close()
    }

    fun fence(): SessionEvent {
        phase = SessionLifecycle.step(phase, SessionLifecycle.fence)
        release()
        return SessionEvent.Rejected(RffiProtocol.ERR_FENCED)
    }

    fun reject(status: Int): SessionEvent {
        close()
        return SessionEvent.Rejected(status)
    }

    fun close() {
        if (phase != SessionPhase.CLOSED) phase = SessionLifecycle.step(phase, SessionLifecycle.close)
        release()
    }

    private fun release() {
        peerEpoch = null
        calls.clear()
        decoder.reset()
    }
}
