package dev.shibasis.reaktor.actor

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Compatibility mailbox. A retired loop rejects sends and releases queued and held requests. */
@Deprecated("Use ActorNode or MachineActor for graph supervision and graceful drain")
class Mailbox<M : Any>(
    scope: CoroutineScope,
    capacity: Int = MailboxPolicy.DEFAULT_CAPACITY,
    private val onError: (M, Throwable) -> Unit = { _, failure -> throw failure },
    private val handler: suspend (M) -> Unit,
) : AutoCloseable {
    private class Delivery<M>(val message: M, val reply: CompletableDeferred<*>? = null)

    private val dropped = atomic(0L)
    val messagesDropped: Long get() = dropped.value
    private val channel = Channel<Delivery<M>>(capacity, onUndeliveredElement = {
        dropped.incrementAndGet()
        it.reply?.completeExceptionally(retired())
    })
    private val loopJob = scope.launch {
        for (item in channel) dispatch(item)
    }.also { loop ->
        loop.invokeOnCompletion { channel.cancel() }
    }

    private suspend fun dispatch(item: Delivery<M>) {
        if (item.reply?.isCompleted == true) {
            dropped.incrementAndGet()
            return
        }
        try {
            handler(item.message)
        } catch (error: Throwable) {
            if (error is CancellationException && !currentCoroutineContext().isActive) throw error
            item.reply?.completeExceptionally(error)
            onError(item.message, error)
        }
    }

    suspend fun send(message: M) {
        try {
            channel.send(Delivery(message))
        } catch (error: CancellationException) {
            if (currentCoroutineContext().isActive) throw retired(error)
            throw error
        }
    }

    fun trySend(message: M): Boolean {
        val accepted = channel.trySend(Delivery(message)).isSuccess
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    suspend fun <R> ask(build: (CompletableDeferred<R>) -> M): R {
        val reply = CompletableDeferred<R>()
        val retirement = loopJob.invokeOnCompletion { reply.completeExceptionally(retired(it)) }
        try {
            channel.send(Delivery(build(reply), reply))
            return reply.await()
        } catch (error: CancellationException) {
            if (currentCoroutineContext().isActive) throw retired(error)
            throw error
        } finally {
            retirement.dispose()
            reply.cancel()
        }
    }

    private fun retired(cause: Throwable? = null) = IllegalStateException("Mailbox is retired", cause)

    override fun close() {
        channel.cancel()
        loopJob.cancel()
    }
}
