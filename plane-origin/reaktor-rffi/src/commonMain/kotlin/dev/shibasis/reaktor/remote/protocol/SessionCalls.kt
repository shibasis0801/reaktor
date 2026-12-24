package dev.shibasis.reaktor.remote.protocol

internal sealed interface CallFrame {
    data object Accepted : CallFrame
    data class Refused(val status: Int) : CallFrame
    data class Fault(val status: Int) : CallFrame
}

internal class SessionCalls {
    private val streams = mutableMapOf<Int, StreamWindows>()
    private val pendingCalls = mutableSetOf<Int>()
    private val peerCalls = mutableSetOf<Int>()
    private var lastLocal = 0u
    private var lastPeer = 0u
    private var cutoff = UInt.MAX_VALUE
    var lastAcceptedPeer = 0
        private set
    val empty: Boolean get() = streams.isEmpty() && pendingCalls.isEmpty() && peerCalls.isEmpty()

    fun begin(id: Int, limits: SessionLimits): Boolean {
        if (!acceptLocal(id, limits)) return false
        pendingCalls.add(id)
        return true
    }

    fun open(id: Int, limits: SessionLimits): CreditWindow? {
        if (!acceptLocal(id, limits)) return null
        val windows = StreamWindows(limits, StreamOrigin.LOCAL)
        streams[id] = windows
        return windows.send
    }

    fun sendWindow(id: Int): CreditWindow? = streams[id]?.send

    fun acknowledge(id: Int, bytes: Int, items: Int): Credit =
        requireNotNull(streams[id]).receive.release(bytes, items)

    fun end(id: Int) {
        streams.remove(id)
        pendingCalls.remove(id)
        peerCalls.remove(id)
    }

    fun receive(frame: RffiFrame, settings: Negotiated, phase: SessionPhase): CallFrame {
        val id = frame.header.callId
        return when (frame.header.kind) {
            RffiProtocol.KIND_ASK -> receiveStart(id, settings.limits, phase, CallKind.UNARY)
            RffiProtocol.KIND_OPEN -> receiveStart(id, settings.limits, phase, CallKind.STREAM)
            RffiProtocol.KIND_ANSWER -> requireCall(pendingCalls.remove(id))
            RffiProtocol.KIND_END -> requireCall(streams.remove(id) != null)
            RffiProtocol.KIND_ITEM -> receiveItem(id, frame.header.payloadBytes)
            RffiProtocol.KIND_CREDIT -> receiveCredit(frame, settings)
            RffiProtocol.KIND_CANCEL -> requireCall(
                id in streams || (settings.has(Capability.CANCEL_ANY) && id in peerCalls),
            )
            else -> CallFrame.Accepted
        }
    }

    private fun receiveStart(id: Int, limits: SessionLimits, phase: SessionPhase, kind: CallKind): CallFrame {
        if (phase == SessionPhase.DRAINING) return CallFrame.Refused(RffiProtocol.ERR_UNAVAILABLE)
        if (id.toUInt() <= lastPeer || contains(id)) return CallFrame.Fault(RffiProtocol.ERR_BAD_FRAME)
        lastPeer = id.toUInt()
        if (!hasCapacity(limits)) return CallFrame.Refused(RffiProtocol.ERR_BACKPRESSURED)
        when (kind) {
            CallKind.UNARY -> peerCalls.add(id)
            CallKind.STREAM -> streams[id] = StreamWindows(limits, StreamOrigin.PEER)
        }
        lastAcceptedPeer = id
        return CallFrame.Accepted
    }

    private fun receiveItem(id: Int, bytes: Int): CallFrame {
        val window = streams[id]?.receive ?: return CallFrame.Fault(RffiProtocol.ERR_BAD_FRAME)
        if (!window.tryConsume(bytes)) return CallFrame.Fault(RffiProtocol.ERR_BACKPRESSURED)
        return CallFrame.Accepted
    }

    private fun receiveCredit(frame: RffiFrame, settings: Negotiated): CallFrame {
        if (!settings.has(Capability.CREDIT_BYTES)) return CallFrame.Fault(RffiProtocol.ERR_BAD_FRAME)
        val window = sendWindow(frame.header.callId) ?: return CallFrame.Fault(RffiProtocol.ERR_BAD_FRAME)
        window.grant(Credit.decode(frame.payload))
        return CallFrame.Accepted
    }

    fun trim(lastCallId: Int): Int {
        cutoff = minOf(cutoff, lastCallId.toUInt())
        streams.entries.removeAll { it.value.origin == StreamOrigin.LOCAL && it.key.toUInt() > cutoff }
        pendingCalls.retainAll { it.toUInt() <= cutoff }
        return cutoff.toInt()
    }

    fun clear() {
        streams.clear()
        pendingCalls.clear()
        peerCalls.clear()
    }

    private fun acceptLocal(id: Int, limits: SessionLimits): Boolean {
        if (id.toUInt() <= lastLocal || contains(id) || !hasCapacity(limits)) return false
        lastLocal = id.toUInt()
        return true
    }

    private fun contains(id: Int): Boolean = id in streams || id in pendingCalls || id in peerCalls

    private fun hasCapacity(limits: SessionLimits): Boolean =
        streams.size + pendingCalls.size + peerCalls.size < limits.maxStreams

    private fun requireCall(accepted: Boolean): CallFrame =
        if (accepted) CallFrame.Accepted else CallFrame.Fault(RffiProtocol.ERR_BAD_FRAME)

    private enum class CallKind { UNARY, STREAM }
    private enum class StreamOrigin { LOCAL, PEER }
    private class StreamWindows(limits: SessionLimits, val origin: StreamOrigin) {
        val send = CreditWindow(limits.streamWindowBytes, limits.streamWindowItems)
        val receive = CreditWindow(limits.streamWindowBytes, limits.streamWindowItems)
    }
}
