package dev.shibasis.reaktor.core.framework

import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapabilityImpl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

expect val Dispatchers.Async: CoroutineDispatcher

/** Dispatcher selection holds no Job. An owner controls cancellation across its own operations. */
class DispatchGroup(val coroutineDispatcher: CoroutineDispatcher) {
    fun launch(owner: CoroutineScope, fn: suspend CoroutineScope.() -> Unit): Job =
        owner.launch(coroutineDispatcher, block = fn)

    /** Legacy callback entry point. The returned job owns one operation, including all its children. */
    fun launch(fn: suspend CoroutineScope.() -> Unit): Job {
        val operation = ConcurrencyCapabilityImpl(coroutineDispatcher = coroutineDispatcher)
        return operation.launch(fn).also { job -> job.invokeOnCompletion { operation.close() } }
    }
}

object Dispatch {
    val Main = DispatchGroup(Dispatchers.Main)
    val IO = DispatchGroup(Dispatchers.Async)
    val Default = DispatchGroup(Dispatchers.Default)
}
