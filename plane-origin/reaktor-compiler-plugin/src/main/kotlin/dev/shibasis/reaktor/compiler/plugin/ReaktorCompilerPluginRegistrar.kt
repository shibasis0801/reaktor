@file:OptIn(
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    org.jetbrains.kotlin.config.MessageCollectorAccess::class,
)

package dev.shibasis.reaktor.compiler.plugin

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

class ReaktorCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId: String = "dev.shibasis.reaktor.compiler.plugin"
    override val supportsK2: Boolean = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val versionCheck = VersionGuard.check()
        if (versionCheck is VersionCheckResult.Unsupported) {
            val collector = configuration.get(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
            collector.report(CompilerMessageSeverity.ERROR, versionCheck.reason)
            return
        }
        FirExtensionRegistrarAdapter.registerExtension(ReaktorFirExtensionRegistrar())
        val prototypeOptions = ReaktorPluginKeys.prototypeOptions(configuration)
        IrGenerationExtension.registerExtension(ReaktorIrGenerationExtension(prototypeOptions))
    }
}
