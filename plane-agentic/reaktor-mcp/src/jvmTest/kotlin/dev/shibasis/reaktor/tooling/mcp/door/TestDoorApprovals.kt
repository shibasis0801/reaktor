package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.RunEvent
import dev.shibasis.reaktor.tooling.RunEventSink

internal class TestDoorApprovals(private val sink: RunEventSink? = null) : DoorApprovalStore {
    private val approvals = mutableListOf<DoorApproval>()

    override suspend fun request(binding: DoorApprovalBinding): DoorApproval =
        approvals.firstOrNull { binding.matches(it) && it.state == DoorApproval.State.Pending }
            ?: DoorApproval("approval-${approvals.size + 1}", binding.fingerprint, binding.seat, binding.provider,
                binding.call, binding.effect, binding.arguments, 0, Long.MAX_VALUE,
                confirmationPhrase = binding.confirmationPhrase, caller = binding.caller).also(approvals::add)

    override suspend fun spend(binding: DoorApprovalBinding, start: ((DoorApproval) -> RunEvent.Started)?): DoorApproval? {
        val index = approvals.indexOfFirst { binding.matches(it) && it.state == DoorApproval.State.Approved }
        if (index < 0) return null
        val used = approvals[index].copy(state = DoorApproval.State.Used)
        if (start != null) {
            val event = start(used)
            sink?.append(event)
        }
        approvals[index] = used
        return used
    }

    override suspend fun denied(binding: DoorApprovalBinding) =
        approvals.firstOrNull { binding.identifies(it) && it.state == DoorApproval.State.Denied }

    override suspend fun waiting() = pending()

    fun pending() = approvals.filter { it.state == DoorApproval.State.Pending }

    fun decide(id: String, approve: Boolean, by: String, confirmationPhrase: String? = null): DoorApproval {
        val index = approvals.indexOfFirst { it.id == id && it.state == DoorApproval.State.Pending }
        check(index >= 0) { "No pending approval" }
        val approval = approvals[index]
        require(!approve || approval.confirmationPhrase == null || approval.confirmationPhrase == confirmationPhrase)
        return approval.copy(state = if (approve) DoorApproval.State.Approved else DoorApproval.State.Denied, decidedBy = by)
            .also { approvals[index] = it }
    }
}
