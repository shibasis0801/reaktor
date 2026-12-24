// Generated from spec/gate.spec.json by spec/gen_spec.py.
package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DoorApproval(
    val id: String,
    val fingerprint: String,
    val seat: String? = null,
    val provider: String,
    val call: String,
    val effect: SafetyClass,
    val arguments: JsonObject,
    val requestedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val state: State = State.Pending,
    val decidedBy: String? = null,
    val confirmationPhrase: String? = null,
    val caller: CallCaller? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val callerProof: CallerProof = CallerProof.UnsignedAgent,
) {
    @Serializable
    enum class State { Pending, Approved, Denied, Used, Expired }
}
