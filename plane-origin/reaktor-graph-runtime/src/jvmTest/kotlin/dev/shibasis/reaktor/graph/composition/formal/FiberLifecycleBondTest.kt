package dev.shibasis.reaktor.graph.composition.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.graph.composition.FiberLifecycle
import kotlin.test.Test

class FiberLifecycleBondTest {
    @Test
    fun providerLifecycleProjectsTheCompiledMachine() {
        val trace = Projection("reaktor-graph-runtime", "FiberLifecycle")
        val machine = FiberLifecycle
        var phase = machine.entry.single()
        fun observe(action: String) {
            val phases = """"phase":{"A":"${phase.name}","B":"Inactive","C":"Inactive"}"""
            trace.record(action, phases, if (action == "Init") "{}" else """{"f":"A"}""")
        }
        observe("Init")
        phase = machine.step(phase, machine.begin)
        observe("LBegin")
        observe("LIter")
        phase = machine.step(phase, machine.finish)
        observe("LFinish")
        observe("ORetire")
        phase = machine.step(phase, machine.leave)
        observe("LLeave")
        phase = machine.step(phase, machine.unload)
        observe("LUnload")
        trace.compare()
    }
}
