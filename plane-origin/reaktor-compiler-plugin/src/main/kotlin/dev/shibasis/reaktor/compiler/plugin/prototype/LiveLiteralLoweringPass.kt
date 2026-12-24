@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.prototype

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstKind
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * Lowers user-authored constant expressions inside `@Composable` bodies into Snapshot-backed
 * `LiveLiteralStore` lookups keyed by `file:line:column`, enabling zero-compile live literal
 * updates without perturbing synthetic Compose compiler metadata.
 */
internal class LiveLiteralLoweringPass(private val pluginContext: IrPluginContext) {

    private data class StoreSymbols(
        val storeObject: IrClassSymbol,
        val stringFn: IrSimpleFunctionSymbol,
        val intFn: IrSimpleFunctionSymbol,
        val longFn: IrSimpleFunctionSymbol,
        val floatFn: IrSimpleFunctionSymbol,
        val doubleFn: IrSimpleFunctionSymbol,
        val booleanFn: IrSimpleFunctionSymbol,
    )

    fun run(moduleFragment: IrModuleFragment) {
        val symbols = resolveSymbols() ?: return
        for (file in moduleFragment.files) {
            if (file.packageFqName == PrototypeIds.PROTOTYPE_COMPOSE_PKG) continue
            transformFile(file, symbols)
        }
    }

    private fun resolveSymbols(): StoreSymbols? {
        val store = pluginContext.referenceClass(PrototypeIds.LIVE_LITERAL_STORE_CLASS_ID) ?: return null
        val stringFn = referenceLookup("string") ?: return null
        val intFn = referenceLookup("int") ?: return null
        val longFn = referenceLookup("long") ?: return null
        val floatFn = referenceLookup("float") ?: return null
        val doubleFn = referenceLookup("double") ?: return null
        val booleanFn = referenceLookup("boolean") ?: return null
        return StoreSymbols(store, stringFn, intFn, longFn, floatFn, doubleFn, booleanFn)
    }

    private fun referenceLookup(name: String): IrSimpleFunctionSymbol? =
        pluginContext.referenceFunctions(PrototypeIds.liveLiteralCallable(name)).firstOrNull()

    private fun transformFile(file: IrFile, symbols: StoreSymbols) {
        val normalizedPath = normalizePath(file.fileEntry.name)
        file.transformChildren(
            object : IrElementTransformerVoid() {
                private var activeComposable: IrFunction? = null

                override fun visitFunction(declaration: IrFunction): IrStatement {
                    val isUserComposable = declaration.startOffset >= 0 &&
                        declaration.hasAnnotation(PrototypeIds.COMPOSABLE_FQ_NAME)
                    val previous = activeComposable
                    activeComposable = if (isUserComposable) declaration else null
                    return try {
                        super.visitFunction(declaration)
                    } finally {
                        activeComposable = previous
                    }
                }

                override fun visitProperty(declaration: IrProperty): IrStatement =
                    if (declaration.isConst) declaration else super.visitProperty(declaration)

                override fun visitConst(expression: IrConst): IrExpression {
                    val owner = activeComposable ?: return expression
                    if (!isUserLiteral(expression)) return expression
                    return lowerLiteral(file, normalizedPath, owner, expression, symbols) ?: expression
                }
            },
            null,
        )
    }

    private fun isUserLiteral(expression: IrConst): Boolean =
        expression.startOffset >= 0 && expression.endOffset > expression.startOffset

    private fun lowerLiteral(
        file: IrFile,
        normalizedPath: String,
        owner: IrFunction,
        expression: IrConst,
        symbols: StoreSymbols,
    ): IrExpression? {
        val targetFn = targetFunction(expression.kind, symbols) ?: return null
        val line = file.fileEntry.getLineNumber(expression.startOffset) + 1
        val column = file.fileEntry.getColumnNumber(expression.startOffset) + 1
        val key = "$normalizedPath:$line:$column"
        val builder = DeclarationIrBuilder(pluginContext, owner.symbol, expression.startOffset, expression.endOffset)
        val call = builder.irCall(targetFn)
        call.arguments[0] = builder.irGetObject(symbols.storeObject)
        call.arguments[1] = builder.irString(key)
        call.arguments[2] = expression
        return call
    }

    private fun targetFunction(kind: IrConstKind, symbols: StoreSymbols): IrSimpleFunctionSymbol? = when (kind) {
        IrConstKind.String -> symbols.stringFn
        IrConstKind.Int -> symbols.intFn
        IrConstKind.Long -> symbols.longFn
        IrConstKind.Float -> symbols.floatFn
        IrConstKind.Double -> symbols.doubleFn
        IrConstKind.Boolean -> symbols.booleanFn
        else -> null
    }

    private fun normalizePath(raw: String): String {
        val unified = raw.replace('\\', '/')
        val afterSrc = unified.substringAfterLast("src/")
        return if (afterSrc == unified) unified.substringAfterLast('/') else "src/$afterSrc"
    }
}
