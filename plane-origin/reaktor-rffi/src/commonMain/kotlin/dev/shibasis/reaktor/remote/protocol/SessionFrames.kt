package dev.shibasis.reaktor.remote.protocol

internal class SessionFrames(private val control: SessionControl) {
    fun receive(frame: RffiFrame): SessionEvent {
        val header = frame.header
        if (header.kind == RffiProtocol.KIND_HANDSHAKE) return control.receiveHello(frame)
        if (control.phase != SessionPhase.ACTIVE && control.phase != SessionPhase.DRAINING) {
            return control.reject(RffiProtocol.ERR_UNAUTHORIZED)
        }
        val settings = requireNotNull(control.negotiated)
        validateHeader(header, settings.limits.maxFrameBytes)
        if (!settings.allowsFlags(header.flags)) return control.reject(RffiProtocol.ERR_BAD_FRAME)
        if (header.kind == RffiProtocol.KIND_CANCEL &&
            (header.flags != 0 || header.opIdOrStatus != 0 || header.payloadBytes != 0)
        ) return control.reject(RffiProtocol.ERR_BAD_FRAME)
        if (header.kind == RffiProtocol.KIND_GOAWAY) return receiveGoAway(frame, settings)
        return when (val result = control.calls.receive(frame, settings, control.phase)) {
            CallFrame.Accepted -> {
                control.finishDraining()
                SessionEvent.Frame(frame)
            }

            is CallFrame.Refused -> SessionEvent.Rejected(result.status)

            is CallFrame.Fault -> control.reject(result.status)
        }
    }

    private fun receiveGoAway(frame: RffiFrame, settings: Negotiated): SessionEvent {
        if (!settings.has(Capability.GOAWAY)) return control.reject(RffiProtocol.ERR_BAD_FRAME)
        val notice = GoAway.decode(frame.payload)
        if (notice.epoch != settings.epoch) return control.fence()
        val lastAccepted = control.calls.trim(notice.lastCallId)
        control.drain()
        control.finishDraining()
        return SessionEvent.Draining(notice.copy(lastCallId = lastAccepted))
    }
}
