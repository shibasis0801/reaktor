package dev.shibasis.reaktor.actor.link

import dev.shibasis.reaktor.actor.ActorMailboxOverflowException
import dev.shibasis.reaktor.actor.ActorNode
import dev.shibasis.reaktor.actor.ActorRestartedException
import dev.shibasis.reaktor.actor.ActorStatus
import dev.shibasis.reaktor.actor.ActorStoppedException
import dev.shibasis.reaktor.actor.AskTimeoutException
import dev.shibasis.reaktor.actor.AskTimeoutStage
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.remote.protocol.RffiFrame
import dev.shibasis.reaktor.remote.protocol.RffiProtocol
import dev.shibasis.reaktor.remote.protocol.RffiSession
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The host supplies the authorized scope and actor. Peer input never selects a graph or resolves an actor. */
class ExportedActor<M : Any>(
    session: RffiSession,
    scope: String,
    private val target: ActorNode<M>,
    private val contract: MessageContract<M, *, *>,
    private val owner: CoroutineScope,
    nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : LinkEndpoint(
    session,
    ScopedAddress(
        scope, target.address.graphId, target.address.namespace, target.address.key,
        checkNotNull(session.negotiated).epoch, contract.name,
    ),
    nowMillis,
) {
    private val calls = mutableMapOf<Int, Call>()
    private var remaining = limits.streamWindowBytes
    private var observer: Job? = null
    private var latest: ActorStatus? = null

    internal override fun receive(frame: RffiFrame) {
        val header = frame.header
        val timed = header.kind == RffiProtocol.KIND_ASK && header.flags == RffiProtocol.FLAG_HAS_DEADLINE
        require(header.flags == 0 || (timed && header.opIdOrStatus == ASK))
        if (header.kind == RffiProtocol.KIND_OPEN) return subscribe(frame)
        require(observer != null)
        when (header.kind) {
            RffiProtocol.KIND_ASK -> start(frame)
            RffiProtocol.KIND_CANCEL -> {
                if (header.callId == WATCH) close() else requireNotNull(calls[header.callId]).job?.cancel()
            }
            RffiProtocol.KIND_CREDIT -> {
                require(header.callId == WATCH)
                publish()
            }
            RffiProtocol.KIND_EVENT -> {
                require(header.opIdOrStatus == RECEIPT && header.payloadBytes == 0)
                release(header.callId)
            }
            else -> throw IllegalArgumentException("Unexpected actor request")
        }
    }

    private fun subscribe(frame: RffiFrame) {
        require(observer == null && frame.header.callId == WATCH && frame.header.opIdOrStatus == WATCH)
        require(frame.payload.contentEquals(identity.encode()))
        val job = owner.launch(start = CoroutineStart.LAZY) {
            target.status.collect {
                synchronized(lock) {
                    latest = it
                    publish()
                }
            }
        }
        observer = job
        job.invokeOnCompletion { close() }
        if (!active()) return
        target.watches.register(this) {
            synchronized(lock) {
                emit(RffiProtocol.KIND_END, WATCH, it.reason.code())
                close()
            }
        }
        job.start()
    }

    private fun publish() {
        val status = latest ?: return
        if (!active() || session.sendWindow(WATCH)?.tryConsume(1) != true) return
        latest = null
        emit(RffiProtocol.KIND_ITEM, WATCH, data = byteArrayOf(status.encode()))
    }

    private fun start(frame: RffiFrame) {
        val header = frame.header
        val id = header.callId
        val charge = header.payloadBytes.coerceAtLeast(1)
        require(calls.size < capacity && charge <= remaining)
        require(header.opIdOrStatus == TELL || header.opIdOrStatus == ASK)
        remaining -= charge
        val call = Call(charge)
        calls[id] = call
        val job = owner.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = runCatchingCancellable { deliver(frame) }
            result.fold(
                onSuccess = { finish(id, RffiProtocol.OK, it) },
                onFailure = { finish(id, status(it)) },
            )
        }
        call.job = job
        job.invokeOnCompletion { if (it != null) finish(id, RffiProtocol.ERR_REJECTED) }
    }

    private suspend fun deliver(frame: RffiFrame): ByteArray {
        val timeout = frame.deadlineMillis?.let {
            val now = nowMillis()
            if (it <= now) throw AskTimeoutException(target.address, Duration.ZERO, AskTimeoutStage.Enqueue)
            (it - now).milliseconds
        } ?: Duration.INFINITE
        val invocation = Invocation(frame.content, frame.header.opIdOrStatus == ASK)
        return contract.deliver(target, invocation, timeout)
    }

    private fun status(error: Throwable): Int = when (error) {
        is AskTimeoutException ->
            if (error.stage == AskTimeoutStage.Enqueue) ENQUEUE_TIMEOUT else RffiProtocol.ERR_TIMEOUT
        is ActorRestartedException -> RESTARTED
        is ActorStoppedException -> RffiProtocol.ERR_CLOSED
        is ActorMailboxOverflowException -> RffiProtocol.ERR_BACKPRESSURED
        is IllegalArgumentException -> RffiProtocol.ERR_INVALID_ARG
        else -> RffiProtocol.ERR_REJECTED
    }

    private fun finish(id: Int, status: Int, bytes: ByteArray = byteArrayOf()) {
        synchronized(lock) {
            val call = calls[id] ?: return
            if (call.answered) return
            call.answered = true
            if (bytes.size > maxContent) {
                emit(RffiProtocol.KIND_ANSWER, id, RffiProtocol.ERR_BUFFER_TOO_SMALL)
            } else {
                emit(RffiProtocol.KIND_ANSWER, id, status, bytes)
            }
        }
    }

    /** Keep the call registered until the ordered receipt. A crossing CANCEL is then still a valid live call. */
    private fun release(id: Int) {
        val call = requireNotNull(calls.remove(id))
        require(call.answered)
        remaining += call.charge
        session.end(id)
    }

    internal override fun disconnected() {
        target.watches.remove(this)
        observer?.cancel()
        val outstanding = calls.values.toList()
        calls.clear()
        outstanding.forEach { it.job?.cancel() }
    }

    private class Call(val charge: Int) {
        var job: Job? = null
        var answered = false
    }
}
