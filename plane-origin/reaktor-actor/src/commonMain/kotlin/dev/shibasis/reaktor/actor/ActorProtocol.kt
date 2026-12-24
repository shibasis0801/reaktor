package dev.shibasis.reaktor.actor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class Reply<R> internal constructor(
    private val deferred: CompletableDeferred<R>,
) {
    val isCompleted: Boolean
        get() = deferred.isCompleted

    fun complete(value: R): Boolean =
        deferred.complete(value)

    fun fail(error: Throwable): Boolean =
        deferred.completeExceptionally(error)
}

enum class AskTimeoutStage {
    Enqueue,
    Reply,
}

class AskTimeoutException(
    val actor: ActorAddress,
    val timeout: Duration,
    val stage: AskTimeoutStage,
) : RuntimeException("Ask to actor '$actor' timed out after $timeout during ${stage.name.lowercase()}.")

/**
 * The actor a message or a pending reply was meant for has stopped. Deliberately not a
 * `CancellationException`: a caller awaiting an ask must see a failure it can handle, not have its
 * own coroutine silently cancelled because someone else's actor went away.
 */
open class ActorStoppedException(
    val actor: ActorAddress,
    cause: Throwable? = null,
    message: String = "Actor '$actor' is stopped and cannot accept messages.",
) : IllegalStateException(message, cause)

/** The incarnation that held a pending reply was restarted, so that reply will never come. */
class ActorRestartedException(
    actor: ActorAddress,
    cause: Throwable? = null,
) : ActorStoppedException(actor, cause, "Actor '$actor' restarted before it replied.")

/** How [ActorNode.stop] ends an actor. */
sealed interface StopMode {
    /** Stop at the next turn boundary; queued messages are dropped and pending asks fail. */
    data object Immediate : StopMode

    /**
     * Refuse new messages, keep handling the ones already queued, and stop once the mailbox is
     * empty — or once [within] has passed, whichever comes first. Whatever is still queued then is
     * dropped and its asks fail.
     */
    data class Drain(val within: Duration) : StopMode {
        init {
            require(!within.isNegative()) { "A drain window cannot be negative, got $within." }
        }
    }
}

class ActorMailboxOverflowException(
    val actor: ActorAddress,
) : IllegalStateException("Mailbox for actor '$actor' overflowed and dropped the message.")

data class MailboxPolicy(
    val capacity: Int = DEFAULT_CAPACITY,
    val overflow: BufferOverflow = BufferOverflow.SUSPEND,
) {
    init {
        require(
            capacity > 0 ||
                capacity == Channel.RENDEZVOUS ||
                capacity == Channel.CONFLATED ||
                capacity == Channel.UNLIMITED
        ) {
            "MailboxPolicy capacity must be positive or a Channel constant, got $capacity."
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 64
    }
}

sealed class ActorStatus {
    data object Created : ActorStatus()
    data object Starting : ActorStatus()
    data object Running : ActorStatus()
    data object Stopping : ActorStatus()
    data object Stopped : ActorStatus()
    data class Failed(val error: Throwable) : ActorStatus()
}

sealed class ActorTerminationReason {
    data object Stopped : ActorTerminationReason()
    data object Closed : ActorTerminationReason()
    data class Failed(val error: Throwable) : ActorTerminationReason()
    data class Escalated(val error: Throwable) : ActorTerminationReason()
}

data class ActorMetricsSnapshot(
    val mailboxDepth: Int = 0,
    val messagesEnqueued: Long = 0L,
    val messagesDropped: Long = 0L,
    val turnsCompleted: Long = 0L,
    val turnsFailed: Long = 0L,
    val asksTimedOut: Long = 0L,
    val asksExpiredDropped: Long = 0L,
    val restarts: Long = 0L,
    val activeTimers: Int = 0,
    val totalTurnNanos: Long = 0L,
    val maxTurnNanos: Long = 0L,
    val lastTurnNanos: Long = 0L,
    val failuresByDirective: Map<ActorDirective, Long> = emptyMap(),
    val signalsDropped: Long = 0L,
) {
    val averageTurnNanos: Long
        get() = if (turnsCompleted == 0L) 0L else totalTurnNanos / turnsCompleted

    companion object {
        val Empty = ActorMetricsSnapshot()
    }
}

interface ActorRef<M : Any> {
    val key: ActorKey<M>
    val address: ActorAddress
    val status: StateFlow<ActorStatus>
    val metrics: ActorMetricsSnapshot
        get() = ActorMetricsSnapshot.Empty

    suspend fun send(message: M)
    fun trySend(message: M): Boolean

    suspend fun <R> ask(
        timeout: Duration = 30.seconds,
        build: (Reply<R>) -> M,
    ): R
}

suspend inline fun <M : Any> ActorRef<M>.send(
    crossinline build: () -> M,
) {
    send(build())
}

suspend inline fun <M : Any, R> ActorRef<M>.askResult(
    timeout: Duration = 30.seconds,
    crossinline build: (Reply<Result<R>>) -> M,
): Result<R> =
    ask(timeout) { reply -> build(reply) }
