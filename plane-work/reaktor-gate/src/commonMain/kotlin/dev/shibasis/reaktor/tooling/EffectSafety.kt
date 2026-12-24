// Generated from spec/gate.spec.json by spec/gen_spec.py.
package dev.shibasis.reaktor.tooling

import dev.shibasis.reaktor.service.contract.Effect

val Effect.safety: SafetyClass
    get() = when (this) {
        Effect.ReadOnly -> SafetyClass.ReadOnly
        Effect.LocalEphemeral -> SafetyClass.LocalEphemeral
        Effect.LocalArtifactWrite -> SafetyClass.LocalArtifactWrite
        Effect.SourceWrite -> SafetyClass.SourceWrite
        Effect.DeviceWrite -> SafetyClass.DeviceWrite
        Effect.LiveRead -> SafetyClass.LiveRead
        Effect.NonProductionWrite -> SafetyClass.NonProductionWrite
        Effect.ProductionReversibleWrite -> SafetyClass.ProductionReversibleWrite
        Effect.CredentialWrite -> SafetyClass.CredentialWrite
        Effect.DataMigration -> SafetyClass.DataMigration
        Effect.Destructive -> SafetyClass.Destructive
        Effect.UnknownRemoteEffect -> SafetyClass.UnknownRemoteEffect
    }
