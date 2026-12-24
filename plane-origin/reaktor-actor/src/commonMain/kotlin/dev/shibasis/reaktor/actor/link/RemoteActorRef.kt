package dev.shibasis.reaktor.actor.link

import dev.shibasis.reaktor.actor.ActorKey
import dev.shibasis.reaktor.actor.ActorMailboxOverflowException
import dev.shibasis.reaktor.actor.ActorRef
import dev.shibasis.reaktor.actor.ActorRestartedException
import dev.shibasis.reaktor.actor.ActorStatus
import dev.shibasis.reaktor.actor.ActorStoppedException
import dev.shibasis.reaktor.actor.ActorTerminationReason
import dev.shibasis.reaktor.actor.AskTimeoutException
import dev.shibasis.reaktor.actor.AskTimeoutStage
import dev.shibasis.reaktor.actor.Reply
import dev.shibasis.reaktor.actor.TerminationWatch
import dev.shibasis.reaktor.actor.cause
import dev.shibasis.reaktor.remote.contract.RemoteFailure
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration

/** One watch stream plus bounded unary calls. An answer returns its own byte and item reservation. */
class RemoteActorRef<M : Any>(
    session: RffiSession,
    identity: ScopedAddress,
    override val key: ActorKey<M>,
    private val contract: MessageContract<M, *, *>,
    nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : LinkEndpoint(session, identity, nowMillis), ActorRef<M> {
    override val address = identity.address
    private val current = MutableStateFlow<ActorStatus>(ActorStatus.Created)
    override val status = current.asStateFlow()
    internal val watches = TerminationWatch(address)
    private val changed = MutableStateFlow(0L)
    private val pending = mutableMapOf<Int, Request>()
    private var remaining = limits.streamWindowBytes
    private var lastId = WATCH

    init {
        require(key.name == address.key && key.namespace == address.namespace && identity.contract == contract.name)
        val route = identity.encode()
        require(route.size <= limits.maxFrameBytes - RffiProtocol.HEADER_BYTES)
        checkNotNull(session.open(WATCH))
        check(emit(RffiProtocol.KIND_OPEN, WATCH, WATCH, route))
    }

    override suspend fun send(message: M) {
        exchange(Request(TELL, contract.encode(message, null)), Duration.INFINITE)
    }

    /** Success means the transport accepted the send. Only [send] waits for mailbox admission. */
    override fun trySend(message: M): Boolean {
        val bytes = contract.encode(message, null)
        if (bytes.size > maxContent) return false
        return synchronized(lock) { active() && submit(Request(TELL, bytes)) }
    }

    override suspend fun <R> ask(timeout: Duration, build: (Reply<R>) -> M): R {
        if (watches.reason != null) throw ActorStoppedException(address)
        val deferred = CompletableDeferred<R>()
        val token = Reply(deferred)
        val message = build(token)
        try {
            val response = exchange(Request(ASK, contract.encode(message, token)), timeout)
            contract.complete(message, response.content)
            return deferred.await()
        } finally {
            deferred.cancel()
        }
    }

    private suspend fun exchange(request: Request, timeout: Duration): RffiFrame {
        if (timeout <= Duration.ZERO) throw AskTimeoutException(address, timeout, AskTimeoutStage.Enqueue)
        if (timeout.isFinite()) {
            val delta = timeout.inWholeMilliseconds.coerceAtLeast(1)
            request.deadline = nowMillis().coerceAtMost(Long.MAX_VALUE - delta) + delta
        }
        if (request.charge > maxContent) throw ActorMailboxOverflowException(address)
        try {
            val frame = withTimeoutOrNull(timeout) {
                while (true) {
                    val revision = changed.value
                    val accepted = synchronized(lock) {
                        if (!active()) throw ActorStoppedException(address)
                        submit(request)
                    }
                    if (accepted) break
                    changed.first { it != revision }
                }
                request.answer.await()
            }
            if (frame == null) {
                val stage = if (request.id == 0) AskTimeoutStage.Enqueue else AskTimeoutStage.Reply
                throw AskTimeoutException(address, timeout, stage)
            }
            return checked(frame, timeout)
        } finally {
            synchronized(lock) {
                if (pending[request.id] === request) emit(RffiProtocol.KIND_CANCEL, request.id)
            }
        }
    }

    private fun checked(frame: RffiFrame, timeout: Duration): RffiFrame = when (val code = frame.header.opIdOrStatus) {
        RffiProtocol.OK -> frame
        RffiProtocol.ERR_CLOSED -> throw ActorStoppedException(address)
        RESTARTED -> throw ActorRestartedException(address)
        RffiProtocol.ERR_BACKPRESSURED -> throw ActorMailboxOverflowException(address)
        ENQUEUE_TIMEOUT -> throw AskTimeoutException(address, timeout, AskTimeoutStage.Enqueue)
        RffiProtocol.ERR_TIMEOUT -> throw AskTimeoutException(address, timeout, AskTimeoutStage.Reply)
        else -> throw RemoteFailure(code.toUInt())
    }

    private fun submit(request: Request): Boolean {
        if (pending.size >= capacity || request.charge > remaining) return false
        val id = lastId + 1
        if (!session.beginCall(id)) {
            close()
            return false
        }
        lastId = id
        request.id = id
        pending[id] = request
        remaining -= request.charge
        return write(RffiFrame.ask(id, request.operation, request.body, request.deadline))
    }

    internal override fun receive(frame: RffiFrame) {
        val header = frame.header
        require(header.flags == 0)
        when (header.kind) {
            RffiProtocol.KIND_ANSWER -> {
                val request = requireNotNull(pending.remove(header.callId))
                remaining += request.charge
                emit(RffiProtocol.KIND_EVENT, header.callId, RECEIPT)
                request.answer.complete(frame)
                changed.value++
            }
            RffiProtocol.KIND_ITEM -> {
                require(header.callId == WATCH && header.payloadBytes == 1)
                current.value = decodeStatus(frame.payload.single())
                val credit = requireNotNull(session.acknowledgeReceived(WATCH, 1))
                emit(RffiProtocol.KIND_CREDIT, WATCH, data = credit.encode())
            }
            RffiProtocol.KIND_END -> {
                require(header.callId == WATCH && header.payloadBytes == 0)
                terminate(decodeReason(header.opIdOrStatus))
                close()
            }
            else -> throw IllegalArgumentException("Unexpected actor response")
        }
    }

    private fun terminate(reason: ActorTerminationReason) {
        current.value = reason.cause?.let { ActorStatus.Failed(it) } ?: ActorStatus.Stopped
        watches.terminate(reason)
    }

    internal override fun disconnected() {
        if (watches.reason == null) terminate(ActorTerminationReason.Closed)
        val calls = pending.values.toList()
        pending.clear()
        changed.value++
        calls.forEach { it.answer.completeExceptionally(ActorStoppedException(address)) }
    }

    private class Request(val operation: Int, val body: ByteArray) {
        val answer = CompletableDeferred<RffiFrame>()
        var id = 0
        var deadline: Long? = null
        val charge get() = body.size.coerceAtLeast(1) + if (deadline == null) 0 else 8
    }
}
