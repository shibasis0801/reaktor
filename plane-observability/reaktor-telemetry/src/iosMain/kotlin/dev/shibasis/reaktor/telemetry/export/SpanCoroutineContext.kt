package dev.shibasis.reaktor.telemetry.export

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Scope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@kotlin.native.concurrent.ThreadLocal
private object ActivePortSpan { var current: PortSpan? = null }

internal actual fun currentPortSpan(): PortSpan? = ActivePortSpan.current

@OptIn(ExperimentalApi::class)
internal actual fun PortSpan.attachSpanScope(): Scope {
    val previous = ActivePortSpan.current
    ActivePortSpan.current = this
    return object : Scope {
        override fun detach(): Boolean {
            ActivePortSpan.current = previous
            return true
        }
    }
}

internal actual fun PortSpan.asCoroutineContext(): CoroutineContext = EmptyCoroutineContext
