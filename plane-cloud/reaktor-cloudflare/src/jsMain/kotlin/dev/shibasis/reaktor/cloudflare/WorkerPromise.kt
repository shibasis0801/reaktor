package dev.shibasis.reaktor.cloudflare

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.promise
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.js.Promise

/**
 * Executes [block] inside a dedicated [SupervisorJob]-backed coroutine scope bound to the returned
 * JS [Promise], cancelling the scope after settlement so child coroutines cannot outlive a Worker
 * request or RPC callback.
 */
fun <T> workerPromise(
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> T,
): Promise<T> {
    val job = SupervisorJob()
    val scope = CoroutineScope(context.minusKey(Job) + job)
    val promise = scope.promise { block() }
    val _ = promise.then(
        onFulfilled = { job.cancel() },
        onRejected = { job.cancel() },
    )
    return promise
}
