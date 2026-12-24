package dev.shibasis.reaktor.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.promise
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise

internal actual val securityMultiProcessStorage: Boolean = true

private val inTabLocks = HashMap<String, Mutex>()

private fun inTabMutex(name: String): Mutex = inTabLocks.getOrPut(name) { Mutex() }

internal actual suspend fun <T> withSecurityProcessLock(name: String, block: suspend () -> T): T {
    val locks = js("typeof navigator !== 'undefined' && navigator && navigator.locks && typeof navigator.locks.request === 'function' ? navigator.locks : null")
    if (locks == null) {
        return inTabMutex(name).withLock { block() }
    }
    val callerContext = currentCoroutineContext()
    val childJob = SupervisorJob(callerContext[Job])
    val isolatedScope = CoroutineScope(callerContext + childJob + Dispatchers.Unconfined)
    val lockName = "reaktor-security:$name"
    val abortController: dynamic = js("typeof AbortController === 'function' ? new AbortController() : null")
    val options: dynamic = if (abortController != null) {
        val opts = js("({})")
        opts.signal = abortController.signal
        opts
    } else {
        null
    }
    return try {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cause ->
                childJob.cancel(cause as? CancellationException)
                if (abortController != null) {
                    runCatching { abortController.abort() }
                }
            }
            val callback: (dynamic) -> Promise<T> = { _: dynamic ->
                isolatedScope.promise { block() }
            }
            val requestPromise: Promise<T> = if (options != null) {
                locks.request(lockName, options, callback).unsafeCast<Promise<T>>()
            } else {
                locks.request(lockName, callback).unsafeCast<Promise<T>>()
            }
            requestPromise.then(
                onFulfilled = { value ->
                    if (continuation.isActive) continuation.resume(value)
                },
                onRejected = { error ->
                    if (continuation.isActive) {
                        val throwable = error as? Throwable ?: RuntimeException(error?.toString() ?: "Web lock rejected")
                        continuation.resumeWithException(throwable)
                    }
                },
            )
        }
    } finally {
        childJob.cancel()
    }
}
