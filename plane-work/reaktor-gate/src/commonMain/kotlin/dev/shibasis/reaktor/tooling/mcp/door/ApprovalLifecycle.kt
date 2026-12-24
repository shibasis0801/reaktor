package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.tooling.gate.GateKernel
import dev.shibasis.reaktor.tooling.gate.GateSpec

object ApprovalLifecycle : StateMachine<DoorApproval.State>(
    states = DoorApproval.State.entries,
    entry = setOf(GateSpec.initial),
    finals = GateSpec.finals,
    name = "ApprovalLifecycle",
) {
    val approve by move(GateSpec.sources(ApprovalEvent.Approve), into = GateSpec.target(ApprovalEvent.Approve))
    val use by move(GateSpec.sources(ApprovalEvent.Use), into = GateSpec.target(ApprovalEvent.Use))
    val deny by move(GateSpec.sources(ApprovalEvent.Deny), into = GateSpec.target(ApprovalEvent.Deny))
    val expire by move(GateSpec.sources(ApprovalEvent.Expire), into = GateSpec.target(ApprovalEvent.Expire))
}

internal fun ApprovalLifecycle.moveFor(event: ApprovalEvent): Move.To<DoorApproval.State> = when (event) {
    ApprovalEvent.Approve -> approve
    ApprovalEvent.Use -> use
    ApprovalEvent.Deny -> deny
    ApprovalEvent.Expire -> expire
}

fun DoorApproval.advance(move: Move.To<DoorApproval.State>, nowEpochMillis: Long): DoorApproval {
    if (move == ApprovalLifecycle.expire) {
        require(nowEpochMillis >= expiresAtEpochMillis) { "Approval has not expired" }
    } else {
        require(nowEpochMillis in requestedAtEpochMillis until expiresAtEpochMillis) {
            "Approval is outside its lifetime"
        }
    }
    val event = ApprovalEvent.entries.firstOrNull { ApprovalLifecycle.moveFor(it) === move }
    val next = requireNotNull(event?.let { GateKernel.select().approvalStep(state, it) }) {
        "Illegal approval transition: $state / ${move.name}"
    }
    return copy(state = next)
}
