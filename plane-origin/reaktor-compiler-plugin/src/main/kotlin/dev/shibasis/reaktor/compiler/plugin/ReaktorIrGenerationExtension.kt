package dev.shibasis.reaktor.compiler.plugin

import dev.shibasis.reaktor.compiler.plugin.prototype.HotReloadGroupKeyLoweringPass
import dev.shibasis.reaktor.compiler.plugin.prototype.LiveLiteralLoweringPass
import dev.shibasis.reaktor.compiler.plugin.prototype.SourceAnchorLoweringPass
import dev.shibasis.reaktor.compiler.plugin.struct.StructCodecLoweringPass
import dev.shibasis.reaktor.compiler.plugin.struct.StructJvmRecordPass
import dev.shibasis.reaktor.compiler.plugin.struct.StructStr16LoweringPass
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

class ReaktorIrGenerationExtension(
    private val prototypeOptions: PrototypeDevOptions = PrototypeDevOptions(),
) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        StructJvmRecordPass(pluginContext).run(moduleFragment)
        StructCodecLoweringPass(pluginContext).run(moduleFragment)
        StructStr16LoweringPass(pluginContext).run(moduleFragment)
        if (prototypeOptions.hotReloadKeys) {
            HotReloadGroupKeyLoweringPass(pluginContext).run(moduleFragment)
        }
        if (prototypeOptions.liveLiterals) {
            LiveLiteralLoweringPass(pluginContext).run(moduleFragment)
        }
        if (prototypeOptions.sourceAnchors) {
            SourceAnchorLoweringPass(pluginContext).run(moduleFragment)
        }
    }
}
