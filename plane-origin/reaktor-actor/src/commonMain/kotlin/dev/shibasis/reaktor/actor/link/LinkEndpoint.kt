package dev.shibasis.reaktor.actor.link

import dev.shibasis.reaktor.actor.ActorStatus
import dev.shibasis.reaktor.actor.ActorTerminationReason
import dev.shibasis.reaktor.remote.protocol.Capability
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiFrameEncoder
import dev.shibasis.reaktor.remote.protocol.RffiHeader
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import dev.shibasis.reaktor.remote.protocol.SessionEvent
import dev.shibasis.reaktor.remote.protocol.SessionPhase
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * Owns a dedicated, already authenticated RFFI session. Pipe [outgoing] to the socket in order,
 * [feed] arbitrary incoming fragments and [close] on EOF. No transport callback runs under the session lock.
 */
abstract class LinkEndpoint internal constructor(
    internal val session: RffiSession,
    val identity: ScopedAddress,
    internal val nowMillis: () -> Long,
) : AutoCloseable {
    internal val lock = SynchronizedObject()
    private val settings = checkNotNull(session.negotiated)
    internal val limits = settings.limits
    internal val capacity = minOf(limits.streamWindowItems, limits.maxStreams - 1)
    internal val maxContent = minOf(limits.streamWindowBytes, limits.maxFrameBytes - RffiProtocol.HEADER_BYTES)
    private val encoder = RffiFrameEncoder(limits.maxFrameBytes)
    private val output = Channel<ByteArray>(capacity * 3 + 8)
    val outgoing: ReceiveChannel<ByteArray> get() = output

    init {
        val required = Capability.CREDIT_BYTES or Capability.CANCEL_ANY or Capability.DEADLINE
        require(settings.capabilities and required == required && capacity > 0)
        require(session.active() && identity.epoch == settings.epoch)
        output.invokeOnClose {
            synchronized(lock) {
                session.close()
                disconnected()
            }
        }
    }

    fun feed(bytes: ByteArray) {
        synchronized(lock) {
            if (!active()) return
            try {
                session.feed(bytes) { event ->
                    require(event is SessionEvent.Frame)
                    receive(event.frame)
                }
                if (session.phase != SessionPhase.ACTIVE) close()
            } catch (_: IllegalArgumentException) {
                close()
            }
        }
    }

    internal fun active(): Boolean {
        if (session.active()) return true
        close()
        return false
    }

    internal fun write(frame: RffiFrame): Boolean {
        if (!active()) return false
        if (output.trySend(encoder.encode(frame)).isSuccess) return true
        close()
        return false
    }

    internal fun emit(kind: Int, id: Int, code: Int = 0, data: ByteArray = byteArrayOf()): Boolean =
        write(RffiFrame(RffiHeader(kind, 0, id, code, data.size), data))

    internal abstract fun receive(frame: RffiFrame)
    internal abstract fun disconnected()

    final override fun close() {
        synchronized(lock) { output.close() }
    }
}

internal const val WATCH = 1
internal const val TELL = 2
internal const val ASK = 3
internal const val RECEIPT = 4
internal const val RESTARTED = 5
internal const val ENQUEUE_TIMEOUT = 6

internal fun ActorStatus.encode(): Byte = when (this) {
    ActorStatus.Created -> 1
    ActorStatus.Starting -> 2
    ActorStatus.Running -> 3
    ActorStatus.Stopping -> 4
    ActorStatus.Stopped -> 5
    is ActorStatus.Failed -> 6
}

internal fun decodeStatus(code: Byte): ActorStatus = when (code.toInt()) {
    1 -> ActorStatus.Created
    2 -> ActorStatus.Starting
    3 -> ActorStatus.Running
    4 -> ActorStatus.Stopping
    5 -> ActorStatus.Stopped
    6 -> ActorStatus.Failed(IllegalStateException("Remote actor failed"))
    else -> throw IllegalArgumentException("Invalid actor status")
}

internal fun ActorTerminationReason.code(): Int = when (this) {
    ActorTerminationReason.Stopped -> 1
    ActorTerminationReason.Closed -> 2
    is ActorTerminationReason.Failed -> 3
    is ActorTerminationReason.Escalated -> 4
    else -> 1
}

internal fun decodeReason(code: Int): ActorTerminationReason = when (code) {
    1 -> ActorTerminationReason.Stopped
    2 -> ActorTerminationReason.Closed
    3 -> ActorTerminationReason.Failed(IllegalStateException("Remote actor failed"))
    4 -> ActorTerminationReason.Escalated(IllegalStateException("Remote actor escalated"))
    else -> throw IllegalArgumentException("Invalid termination reason")
}
