package dev.shibasis.reaktor.service.contract.stream

import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.ExchangeScope
import dev.shibasis.reaktor.service.contract.Metadata
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Side
import dev.shibasis.reaktor.service.contract.Unanswered
import dev.shibasis.reaktor.service.contract.Unavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private class ResultBox<T>(val value: T)

private sealed interface StreamSignal<out T> {
    class Item<T>(val value: T, val delivered: CompletableDeferred<Unit> = CompletableDeferred()) : StreamSignal<T>
    class Failed(val cause: Throwable) : StreamSignal<Nothing>
}

internal suspend fun <R> Exchange<*, *>.withinDeadline(block: suspend () -> R): R {
    val budget = remaining ?: return block()
    if (!budget.isPositive()) throw Unavailable("Deadline elapsed for $subject", 504, notExecuted = true)
    if (side == Side.Client) metadata[Metadata.Deadline] = budget.inWholeMilliseconds.coerceAtLeast(1).toString()
    val result = withTimeoutOrNull(budget) { ResultBox(block()) }
        ?: throw OutcomeUnknown("Deadline exceeded for $subject", cause = Unanswered(budget))
    return result.value
}

internal suspend fun <R> Exchange<*, *>.scoped(block: suspend () -> R): R =
    withContext(call + ExchangeScope(this)) { withinDeadline(block) }

private fun <T> relay(produce: suspend (suspend (T) -> Unit) -> Unit): Flow<T> = flow {
    coroutineScope {
        val channel = Channel<StreamSignal<T>>(Channel.RENDEZVOUS)
        val producer = launch {
            try {
                produce { value ->
                    val item = StreamSignal.Item(value)
                    channel.send(item)
                    item.delivered.await()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                channel.send(StreamSignal.Failed(failure))
            } finally {
                channel.close()
            }
        }
        try {
            for (signal in channel) {
                when (signal) {
                    is StreamSignal.Item -> {
                        emit(signal.value)
                        signal.delivered.complete(Unit)
                    }
                    is StreamSignal.Failed -> throw signal.cause
                }
            }
        } finally {
            producer.cancel()
        }
    }
}

/** Capture context installed by security interceptors before their opening scopes unwind. */
internal suspend fun <T> Exchange<*, *>.bound(output: Flow<T>): Flow<T> {
    val context = currentCoroutineContext().minusKey(Job)
    return relay { emitItem ->
        withContext(context) { withinDeadline { output.collect { emitItem(it) } } }
    }
}

internal fun <T> Exchange<*, *>.collecting(open: suspend () -> Flow<T>): Flow<T> = relay { emitItem ->
    scoped { open().collect { emitItem(it) } }
}
