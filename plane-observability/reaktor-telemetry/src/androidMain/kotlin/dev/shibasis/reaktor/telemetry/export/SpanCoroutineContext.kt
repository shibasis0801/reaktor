package dev.shibasis.reaktor.telemetry.export

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Scope
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.CoroutineContext

private val activePortSpan = ThreadLocal<PortSpan?>()

internal actual fun currentPortSpan(): PortSpan? = activePortSpan.get()

@OptIn(ExperimentalApi::class)
internal actual fun PortSpan.attachSpanScope(): Scope {
    val previous = activePortSpan.get()
    activePortSpan.set(this)
    return object : Scope {
        override fun detach(): Boolean {
            if (previous == null) activePortSpan.remove() else activePortSpan.set(previous)
            return true
        }
    }
}

@OptIn(ExperimentalApi::class)
internal actual fun PortSpan.asCoroutineContext(): CoroutineContext {
    val span = this
    return object : ThreadContextElement<Scope> {
        override val key: CoroutineContext.Key<*> = SpanCoroutineContextKey
        override fun updateThreadContext(context: CoroutineContext): Scope = span.attachSpanScope()
        override fun restoreThreadContext(context: CoroutineContext, oldState: Scope) {
            oldState.detach()
        }
    }
}

@OptIn(ExperimentalApi::class)
private object SpanCoroutineContextKey : CoroutineContext.Key<ThreadContextElement<Scope>>
