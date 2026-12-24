package dev.shibasis.reaktor.tooling.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalLifecycle
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval
import kotlin.test.Test

class ApprovalUseBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-gate", "ApprovalUse")
        val machine = ApprovalLifecycle
        val pending = machine.entry.single()
        val approved = machine.step(pending, machine.approve)
        val used = machine.step(approved, machine.use)
        trace.observe("Init", pending.ordinal)
        trace.observe("Approve", approved.ordinal)
        trace.observe("Use", used.ordinal)
        trace.compare(DoorApproval.State.entries.map { machine.next(it, machine.use)?.ordinal ?: -1 })
    }
}
