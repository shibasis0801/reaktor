package dev.shibasis.reaktor.state.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.assertValid
import kotlin.test.Test

class ChoiceMaskBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-state", "ChoiceMask")
        Choice.assertValid()
        val start = Choice.entry.single()
        val end = Choice.step(start, Choice.finish, Phase.Done)
        trace.observe("Init", start.ordinal)
        trace.observe("Finish", end.ordinal)
        trace.compare(Phase.entries.flatMap { from ->
            Phase.entries.map { to -> if (Choice.allows(from, Choice.finish, to)) 1 else 0 }
        })
    }

    private enum class Phase { Open, Done, Failed }

    private object Choice : StateMachine<Phase>(
        Phase.entries, setOf(Phase.Open), setOf(Phase.Done, Phase.Failed),
    ) {
        val finish by choice(Phase.Open to setOf(Phase.Done, Phase.Failed))
    }
}
