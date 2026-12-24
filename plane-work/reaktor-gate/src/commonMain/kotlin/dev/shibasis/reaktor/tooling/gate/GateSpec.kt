// Generated from spec/gate.spec.json by spec/gen_spec.py.
package dev.shibasis.reaktor.tooling.gate

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State

internal enum class SeatRule { All, Ceilings, ReadOnly }

internal enum class Evidence { None, Human, Hardware }

internal object GateSpec {
    const val ABI_VERSION = 1
    const val OK = 0
    const val NO_TRANSITION = 2
    val fingerprint = 0x38aacbf2beb71595uL.toLong()
    val coverage = intArrayOf(
        0x001,
        0x003,
        0x007,
        0x00f,
        0x01f,
        0x021,
        0x07f,
        0x0ff,
        0x1ff,
        0x3ff,
        0x7ff,
        0xfff,
    )

    val seatRules = arrayOf(
        SeatRule.All,
        SeatRule.Ceilings,
        SeatRule.Ceilings,
        SeatRule.ReadOnly,
    )

    val allow = arrayOf(
        SafetyClass.UnknownRemoteEffect,
        SafetyClass.LiveRead,
        SafetyClass.LocalArtifactWrite,
        SafetyClass.ReadOnly,
    )

    val ask = arrayOf(
        SafetyClass.UnknownRemoteEffect,
        SafetyClass.UnknownRemoteEffect,
        SafetyClass.UnknownRemoteEffect,
        SafetyClass.ReadOnly,
    )

    val requiredEvidence = arrayOf(
        Evidence.None,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
        Evidence.Hardware,
    )

    val proofEvidence = arrayOf(
        Evidence.None,
        Evidence.Human,
        Evidence.Hardware,
        Evidence.Hardware,
    )

    val initial = State.Pending
    val finals = setOf(State.Denied, State.Used, State.Expired)

    fun sources(event: ApprovalEvent): Set<State> = when (event) {
        ApprovalEvent.Approve -> setOf(State.Pending)
        ApprovalEvent.Use -> setOf(State.Approved)
        ApprovalEvent.Deny -> setOf(State.Pending, State.Approved)
        ApprovalEvent.Expire -> setOf(State.Pending, State.Approved)
    }

    fun target(event: ApprovalEvent): State = when (event) {
        ApprovalEvent.Approve -> State.Approved
        ApprovalEvent.Use -> State.Used
        ApprovalEvent.Deny -> State.Denied
        ApprovalEvent.Expire -> State.Expired
    }
}
