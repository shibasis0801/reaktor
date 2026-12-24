package dev.shibasis.reaktor.work.definition

import dev.shibasis.reaktor.graph.step.StepScope
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Renews this attempt's fence lease without changing its persisted checkpoint. */
suspend fun StepScope.heartbeat() {
    val heartbeat = checkNotNull(coroutineContext[Heartbeat]) { "There is no active durable step lease" }
    check(heartbeat.scope === this) { "The active durable lease belongs to a different step" }
    heartbeat.renew()
}

internal class Heartbeat(val scope: StepScope, val renew: suspend () -> Unit) :
    AbstractCoroutineContextElement(Heartbeat) {
    companion object : CoroutineContext.Key<Heartbeat>
}
