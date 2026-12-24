@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.prototype

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

/**
 * Computes deterministic functional group keys for user-authored `@Composable` functions and
 * injects `LiveReloadKeyRegistry.enterGroup(key, symbol)` at function entry in dev builds.
 *
 * Because the key hashes the function signature and structural IR body (excluding source
 * whitespace/comments), modifying one composable shifts only its group key while sibling
 * composables keep identical keys and preserve `remember {}` state across JVMTI reloads.
 */
internal class HotReloadGroupKeyLoweringPass(private val pluginContext: IrPluginContext) {

    private data class RegistrySymbols(
        val registryObject: IrClassSymbol,
        val enterGroupFn: IrSimpleFunctionSymbol,
    )

    fun run(moduleFragment: IrModuleFragment) {
        val symbols = resolveSymbols() ?: return
        for (file in moduleFragment.files) {
            if (file.packageFqName == PrototypeIds.PROTOTYPE_COMPOSE_PKG) continue
            transformFile(file, symbols)
        }
    }

    private fun resolveSymbols(): RegistrySymbols? {
        val registry = pluginContext.referenceClass(PrototypeIds.LIVE_RELOAD_KEY_REGISTRY_CLASS_ID)
            ?: return null
        val enterGroup = pluginContext.referenceFunctions(PrototypeIds.LIVE_RELOAD_ENTER_GROUP_ID)
            .firstOrNull()
            ?: return null
        return RegistrySymbols(registry, enterGroup)
    }

    private fun transformFile(file: IrFile, symbols: RegistrySymbols) {
        val normalizedPath = normalizePath(file.fileEntry.name)
        file.transformChildren(
            object : IrElementTransformerVoid() {
                override fun visitFunction(declaration: IrFunction): IrStatement {
                    val transformed = super.visitFunction(declaration) as IrFunction
                    if (!isEligibleComposable(transformed)) return transformed
                    instrumentComposable(normalizedPath, transformed, symbols)
                    return transformed
                }
            },
            null,
        )
    }

    private fun isEligibleComposable(function: IrFunction): Boolean =
        function.startOffset >= 0 &&
            function.endOffset > function.startOffset &&
            function.hasAnnotation(PrototypeIds.COMPOSABLE_FQ_NAME) &&
            function.body != null

    private fun instrumentComposable(
        normalizedPath: String,
        function: IrFunction,
        symbols: RegistrySymbols,
    ) {
        val body = function.body ?: return
        val fqName = function.fqNameWhenAvailable?.asString() ?: function.name.asString()
        val key = computeFunctionalKey(normalizedPath, fqName, function)
        val builder = DeclarationIrBuilder(pluginContext, function.symbol, function.startOffset, function.endOffset)
        val enterCall = builder.irCall(symbols.enterGroupFn).apply {
            arguments[0] = builder.irGetObject(symbols.registryObject)
            arguments[1] = builder.irInt(key)
            arguments[2] = builder.irString(fqName)
        }
        when (body) {
            is IrBlockBody -> {
                val first = body.statements.firstOrNull()
                if (first is IrCall && first.symbol == symbols.enterGroupFn) return
                body.statements.add(0, enterCall)
            }
            is IrExpressionBody -> {
                val block = pluginContext.irFactory.createBlockBody(body.startOffset, body.endOffset)
                block.statements.add(enterCall)
                block.statements.add(
                    org.jetbrains.kotlin.ir.expressions.impl.IrReturnImpl(
                        startOffset = body.startOffset,
                        endOffset = body.endOffset,
                        type = pluginContext.irBuiltIns.nothingType,
                        returnTargetSymbol = function.symbol,
                        value = body.expression,
                    ),
                )
                function.body = block
            }
            else -> Unit
        }
    }

    internal fun computeFunctionalKey(
        normalizedPath: String,
        fqName: String,
        function: IrFunction,
    ): Int {
        val hasher = Fnv1a32()
        hasher.mix(normalizedPath)
        hasher.mix(fqName)
        for (param in function.parameters) {
            hasher.mix(param.name.asString())
            hasher.mix(param.type.classFqName?.asString() ?: param.type.toString())
        }
        hasher.mix(function.returnType.classFqName?.asString() ?: function.returnType.toString())
        function.body?.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    hasher.mix(element::class.simpleName ?: "Ir")
                    if (element is IrCall) {
                        hasher.mix(element.symbol.owner.fqNameWhenAvailable?.asString() ?: element.symbol.owner.name.asString())
                    } else if (element is IrConst) {
                        hasher.mix(element.kind.toString())
                        hasher.mix(element.value?.toString() ?: "null")
                    }
                    element.acceptChildrenVoid(this)
                }
            },
        )
        return hasher.finish()
    }

    private fun normalizePath(raw: String): String {
        val unified = raw.replace('\\', '/')
        val afterSrc = unified.substringAfterLast("src/")
        return if (afterSrc == unified) unified.substringAfterLast('/') else "src/$afterSrc"
    }

    private class Fnv1a32 {
        private var hash: Int = 0x811c9dc5.toInt()

        fun mix(text: String) {
            for (ch in text) {
                hash = hash xor ch.code
                hash *= 0x01000193
            }
            hash = hash xor 0x1f
            hash *= 0x01000193
        }

        fun finish(): Int = hash
    }
}
