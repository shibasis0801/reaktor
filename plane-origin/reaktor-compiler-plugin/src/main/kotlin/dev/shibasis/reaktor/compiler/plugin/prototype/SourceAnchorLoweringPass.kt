@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.prototype

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.util.companionObject
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * Attaches compile-time `SourceAnchor(file, line, column, symbol)` metadata to user-authored
 * composable calls with a `Modifier` parameter, replacing runtime `Throwable()` stack walks.
 */
internal class SourceAnchorLoweringPass(private val pluginContext: IrPluginContext) {

    private data class AnchorSymbols(
        val anchorCtor: IrConstructorSymbol,
        val sourceAnchorExt: IrSimpleFunctionSymbol,
        val modifierCompanion: IrClassSymbol,
    )

    fun run(moduleFragment: IrModuleFragment) {
        val symbols = resolveSymbols() ?: return
        for (file in moduleFragment.files) {
            if (file.packageFqName == PrototypeIds.SURFACE_COMPOSE_PKG) continue
            transformFile(file, symbols)
        }
    }

    private fun resolveSymbols(): AnchorSymbols? {
        val anchorClass = pluginContext.referenceClass(PrototypeIds.SOURCE_ANCHOR_CLASS_ID) ?: return null
        val anchorCtor = anchorClass.owner.primaryConstructor?.symbol ?: return null
        val sourceAnchorExt = pluginContext.referenceFunctions(PrototypeIds.SOURCE_ANCHOR_EXT_ID).firstOrNull()
            ?: return null
        val modifierClass = pluginContext.referenceClass(PrototypeIds.MODIFIER_CLASS_ID) ?: return null
        val modifierCompanion = modifierClass.owner.companionObject()?.symbol ?: return null
        return AnchorSymbols(anchorCtor, sourceAnchorExt, modifierCompanion)
    }

    private fun transformFile(file: IrFile, symbols: AnchorSymbols) {
        val normalizedPath = normalizePath(file.fileEntry.name)
        file.transformChildren(
            object : IrElementTransformerVoid() {
                private var activeComposable: IrFunction? = null

                override fun visitFunction(declaration: IrFunction): IrStatement {
                    val isComposable = declaration.startOffset >= 0 &&
                        declaration.hasAnnotation(PrototypeIds.COMPOSABLE_FQ_NAME)
                    val previous = activeComposable
                    activeComposable = if (isComposable) declaration else null
                    return try {
                        super.visitFunction(declaration)
                    } finally {
                        activeComposable = previous
                    }
                }

                override fun visitCall(expression: IrCall): IrExpression {
                    val transformed = super.visitCall(expression) as IrCall
                    val owner = activeComposable ?: return transformed
                    attachAnchor(file, normalizedPath, owner, transformed, symbols)
                    return transformed
                }
            },
            null,
        )
    }

    private fun attachAnchor(
        file: IrFile,
        normalizedPath: String,
        owner: IrFunction,
        call: IrCall,
        symbols: AnchorSymbols,
    ) {
        if (call.startOffset < 0 || call.endOffset <= call.startOffset) return
        val callee = call.symbol.owner
        if (callee.name.asString() == "sourceAnchor") return
        val modifierIndex = findModifierParameterIndex(callee) ?: return
        val existing = call.arguments[modifierIndex]
        if (existing is IrCall && existing.symbol == symbols.sourceAnchorExt) return
        val builder = DeclarationIrBuilder(pluginContext, owner.symbol, call.startOffset, call.endOffset)
        val receiver = existing ?: builder.irGetObject(symbols.modifierCompanion)
        val anchorExpr = buildAnchor(file, normalizedPath, callee, call, builder, symbols)
        val wrapped = builder.irCall(symbols.sourceAnchorExt)
        wrapped.arguments[0] = receiver
        wrapped.arguments[1] = anchorExpr
        call.arguments[modifierIndex] = wrapped
    }

    private fun findModifierParameterIndex(callee: IrFunction): Int? {
        for (index in callee.parameters.indices) {
            val param = callee.parameters[index]
            if (param.kind == IrParameterKind.Regular &&
                param.name.asString() == "modifier" &&
                param.type.classFqName == PrototypeIds.MODIFIER_FQ_NAME
            ) {
                return index
            }
        }
        return null
    }

    private fun buildAnchor(
        file: IrFile,
        normalizedPath: String,
        callee: IrFunction,
        call: IrCall,
        builder: DeclarationIrBuilder,
        symbols: AnchorSymbols,
    ): IrExpression {
        val line = file.fileEntry.getLineNumber(call.startOffset) + 1
        val column = file.fileEntry.getColumnNumber(call.startOffset) + 1
        val symbolName = callee.fqNameWhenAvailable?.asString() ?: callee.name.asString()
        val ctor = builder.irCallConstructor(symbols.anchorCtor, emptyList())
        val paramCount = symbols.anchorCtor.owner.parameters.size
        ctor.arguments[0] = builder.irString(normalizedPath)
        if (paramCount > 1) ctor.arguments[1] = builder.irInt(line)
        if (paramCount > 2) ctor.arguments[2] = builder.irInt(column)
        if (paramCount > 3) ctor.arguments[3] = builder.irString(symbolName)
        for (idx in 4 until paramCount) {
            ctor.arguments[idx] = null
        }
        return ctor
    }

    private fun normalizePath(raw: String): String {
        val unified = raw.replace('\\', '/')
        val afterSrc = unified.substringAfterLast("src/")
        return if (afterSrc == unified) unified.substringAfterLast('/') else "src/$afterSrc"
    }
}
