@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dev.shibasis.reaktor.compiler.plugin

import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey

/**
 * Compiler configuration flags for dev-only rapid prototyping IR instrumentation.
 * All options default to `false` so release compilations emit byte-identical output.
 */
data class PrototypeDevOptions(
    val liveLiterals: Boolean = false,
    val sourceAnchors: Boolean = false,
    val hotReloadKeys: Boolean = false,
) {
    val enabled: Boolean get() = liveLiterals || sourceAnchors || hotReloadKeys
}

object ReaktorPluginKeys {
    val PrototypeDev: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("dev.shibasis.reaktor.prototypeDev")
    val LiveLiterals: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("dev.shibasis.reaktor.liveLiterals")
    val SourceAnchors: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("dev.shibasis.reaktor.sourceAnchors")
    val HotReloadKeys: CompilerConfigurationKey<Boolean> =
        CompilerConfigurationKey.create("dev.shibasis.reaktor.hotReloadKeys")

    fun prototypeOptions(configuration: CompilerConfiguration): PrototypeDevOptions {
        val dev = configuration.get(PrototypeDev, false)
        return PrototypeDevOptions(
            liveLiterals = configuration.get(LiveLiterals, dev),
            sourceAnchors = configuration.get(SourceAnchors, dev),
            hotReloadKeys = configuration.get(HotReloadKeys, dev),
        )
    }
}

class ReaktorCommandLineProcessor : CommandLineProcessor {
    override val pluginId: String = "dev.shibasis.reaktor.compiler.plugin"

    override val pluginOptions: Collection<AbstractCliOption> = listOf(
        CliOption(
            optionName = OPTION_PROTOTYPE_DEV,
            valueDescription = "<true|false>",
            description = "Enable dev-only source anchor and live literal IR instrumentation.",
            required = false,
        ),
        CliOption(
            optionName = OPTION_LIVE_LITERALS,
            valueDescription = "<true|false>",
            description = "Lower @Composable constants into LiveLiteralStore lookups.",
            required = false,
        ),
        CliOption(
            optionName = OPTION_SOURCE_ANCHORS,
            valueDescription = "<true|false>",
            description = "Attach compile-time SourceAnchor coordinates to Modifier calls.",
            required = false,
        ),
        CliOption(
            optionName = OPTION_HOT_RELOAD_KEYS,
            valueDescription = "<true|false>",
            description = "Emit functional group keys into LiveReloadKeyRegistry for stateful hot reload.",
            required = false,
        ),
    )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        val enabled = value.equals("true", ignoreCase = true)
        when (option.optionName) {
            OPTION_PROTOTYPE_DEV -> configuration.put(ReaktorPluginKeys.PrototypeDev, enabled)
            OPTION_LIVE_LITERALS -> configuration.put(ReaktorPluginKeys.LiveLiterals, enabled)
            OPTION_SOURCE_ANCHORS -> configuration.put(ReaktorPluginKeys.SourceAnchors, enabled)
            OPTION_HOT_RELOAD_KEYS -> configuration.put(ReaktorPluginKeys.HotReloadKeys, enabled)
            else -> error("Unknown Reaktor compiler plugin option: ${option.optionName}")
        }
    }

    companion object {
        const val OPTION_PROTOTYPE_DEV = "prototypeDev"
        const val OPTION_LIVE_LITERALS = "liveLiterals"
        const val OPTION_SOURCE_ANCHORS = "sourceAnchors"
        const val OPTION_HOT_RELOAD_KEYS = "hotReloadKeys"
    }
}
