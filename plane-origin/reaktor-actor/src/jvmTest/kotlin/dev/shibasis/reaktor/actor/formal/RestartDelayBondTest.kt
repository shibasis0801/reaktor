package dev.shibasis.reaktor.actor.formal

import dev.shibasis.reaktor.actor.ActorRestartPolicy
import dev.shibasis.reaktor.formal.Projection
import kotlin.test.Test

class RestartDelayBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-actor", "RestartDelay")
        val policy = ActorRestartPolicy()
        val delays = (0..12).map { policy.backoffForAttempt(it).inWholeMilliseconds.toInt() }
        trace.observe("Init", delays.first())
        delays.drop(1).forEach { trace.observe("Restart", it) }
        trace.compare(delays)
    }
}
