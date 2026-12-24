package dev.shibasis.reaktor.remote.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.remote.protocol.SessionLifecycle
import dev.shibasis.reaktor.remote.protocol.SessionPhase
import kotlin.test.Test

class SessionDrainBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-rffi", "SessionDrain")
        val machine = SessionLifecycle
        var phase = machine.entry.single()
        trace.observe("Init", phase.ordinal)
        val moves = listOf(machine.hello, machine.receive, machine.authenticate, machine.drain, machine.close)
        for (move in moves) {
            phase = machine.step(phase, move)
            trace.observe(move.name.replaceFirstChar { it.uppercaseChar() }, phase.ordinal)
        }
        trace.compare(SessionPhase.entries.map { machine.next(it, machine.fence)?.ordinal ?: -1 })
    }
}
