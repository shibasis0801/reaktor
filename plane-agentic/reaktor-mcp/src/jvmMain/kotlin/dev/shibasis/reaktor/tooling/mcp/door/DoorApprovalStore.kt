package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.RunEvent
import dev.shibasis.reaktor.tooling.SafetyClass
import kotlinx.serialization.json.JsonObject

data class DoorApprovalBinding(
    val seat: String?,
    val provider: String,
    val call: String,
    val effect: SafetyClass,
    val arguments: JsonObject,
    val confirmationPhrase: String? = null,
    val caller: CallCaller? = null,
) {
    val fingerprint: String get() = DoorAuthority.fingerprint(seat, provider, call, arguments)

    fun identifies(approval: DoorApproval) = approval.fingerprint == fingerprint && approval.caller == caller
    fun matches(approval: DoorApproval) =
        identifies(approval) && approval.confirmationPhrase == confirmationPhrase && approval.effect == effect
}

interface DoorApprovalStore {
    suspend fun request(binding: DoorApprovalBinding): DoorApproval
    suspend fun spend(binding: DoorApprovalBinding, start: ((DoorApproval) -> RunEvent.Started)? = null): DoorApproval?
    suspend fun denied(binding: DoorApprovalBinding): DoorApproval?
    suspend fun waiting(): List<DoorApproval>
}
