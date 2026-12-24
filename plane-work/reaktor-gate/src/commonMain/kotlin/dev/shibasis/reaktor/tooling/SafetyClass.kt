// Generated from spec/gate.spec.json by spec/gen_spec.py.
package dev.shibasis.reaktor.tooling

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class SafetyClass(val rank: Int, val requiresApproval: Boolean) {
    @JsonNames("SourceRead")
    ReadOnly(0, false),

    LocalEphemeral(1, false),
    LocalArtifactWrite(2, false),
    SourceWrite(3, true),
    DeviceWrite(4, true),

    @JsonNames("Read")
    LiveRead(5, false),

    NonProductionWrite(6, true),

    @JsonNames("Write")
    ProductionReversibleWrite(7, true),

    CredentialWrite(8, true),
    DataMigration(9, true),
    Destructive(10, true),
    UnknownRemoteEffect(11, true),
    ;

    /** Exposure and mutation ceilings are independent. Rank is the display order and ABI code. */
    fun covers(lower: SafetyClass): Boolean = SafetyCoverage.covers(this, lower)

    fun raisedBy(requested: SafetyClass): SafetyClass = SafetyCoverage.join(this, requested)
}
