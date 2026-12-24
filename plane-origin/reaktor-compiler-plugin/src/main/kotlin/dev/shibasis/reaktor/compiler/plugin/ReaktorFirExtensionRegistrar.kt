package dev.shibasis.reaktor.compiler.plugin

import dev.shibasis.reaktor.compiler.plugin.checkers.AdditionalCheckersExtension
import dev.shibasis.reaktor.compiler.plugin.struct.StructFirSupertypeExtension
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

class ReaktorFirExtensionRegistrar : FirExtensionRegistrar() {
    override fun ExtensionRegistrarContext.configurePlugin() {
        +::StructFirSupertypeExtension
        +::AdditionalCheckersExtension
    }
}
