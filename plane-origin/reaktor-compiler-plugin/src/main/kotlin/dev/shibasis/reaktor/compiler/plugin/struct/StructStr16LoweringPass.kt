@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.struct

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irLong
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.util.packageFqName
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * Rewrites `Str16.eqConst(buf, off, "<literal <= 12 UTF-8 bytes>")` at compile time into:
 * - `Str16.eqWords32(buf, off, w0, w1, w2, w3)` on JS/Wasm targets (zero 64-bit `BigInt` allocations)
 * - `Str16.eqWords(buf, off, k0, k1)` on 64-bit JVM/Android/Native targets.
 */
internal class StructStr16LoweringPass(private val pluginContext: IrPluginContext) {

    @Suppress("DEPRECATION")
    fun run(moduleFragment: IrModuleFragment) {
        val eqWordsSymbol = pluginContext.referenceFunctions(StructIds.STR16_EQ_WORDS).firstOrNull() ?: return
        val eqWords32Symbol = pluginContext.referenceFunctions(StructIds.STR16_EQ_WORDS_32).firstOrNull()
        val prefer32BitWords = isJsOrWasmPlatform() && eqWords32Symbol != null

        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitCall(expression: IrCall): IrExpression {
                    val transformed = super.visitCall(expression) as IrCall
                    val callee = transformed.symbol.owner
                    val parent = callee.parent as? IrClass
                    if (callee.name.asString() == "eqConst" &&
                        parent?.name?.asString() == "Str16" &&
                        parent.packageFqName == StructIds.STR16_PACKAGE &&
                        transformed.arguments.size == 4
                    ) {
                        val lit = (transformed.arguments[3] as? IrConst)?.value as? String
                        if (lit != null) {
                            val bytes = lit.encodeToByteArray()
                            if (bytes.size <= 12) {
                                val builder = DeclarationIrBuilder(
                                    pluginContext,
                                    callee.symbol,
                                    transformed.startOffset,
                                    transformed.endOffset,
                                )
                                if (prefer32BitWords && eqWords32Symbol != null) {
                                    val words = packInlineWords32(bytes)
                                    val call = builder.irCall(eqWords32Symbol)
                                    call.arguments[0] = transformed.arguments[0]
                                    call.arguments[1] = transformed.arguments[1]
                                    call.arguments[2] = transformed.arguments[2]
                                    call.arguments[3] = builder.irInt(words[0])
                                    call.arguments[4] = builder.irInt(words[1])
                                    call.arguments[5] = builder.irInt(words[2])
                                    call.arguments[6] = builder.irInt(words[3])
                                    return call
                                }
                                val (k0, k1) = packInlineWords(bytes)
                                val call = builder.irCall(eqWordsSymbol)
                                call.arguments[0] = transformed.arguments[0]
                                call.arguments[1] = transformed.arguments[1]
                                call.arguments[2] = transformed.arguments[2]
                                call.arguments[3] = builder.irLong(k0)
                                call.arguments[4] = builder.irLong(k1)
                                return call
                            }
                        }
                    }
                    return transformed
                }
            },
            null,
        )
    }

    private fun isJsOrWasmPlatform(): Boolean =
        pluginContext.platform?.componentPlatforms?.any { platform ->
            platform.platformName.contains("JS", ignoreCase = true) ||
                platform.platformName.contains("Wasm", ignoreCase = true)
        } == true

    private fun packInlineWords32(utf8: ByteArray): IntArray {
        val tmp = ByteArray(16)
        val n = utf8.size
        tmp[0] = (n and 0xFF).toByte()
        tmp[1] = ((n ushr 8) and 0xFF).toByte()
        tmp[2] = ((n ushr 16) and 0xFF).toByte()
        tmp[3] = ((n ushr 24) and 0xFF).toByte()
        utf8.copyInto(tmp, 4)
        fun leInt(off: Int): Int =
            (tmp[off].toInt() and 0xFF) or
                ((tmp[off + 1].toInt() and 0xFF) shl 8) or
                ((tmp[off + 2].toInt() and 0xFF) shl 16) or
                ((tmp[off + 3].toInt() and 0xFF) shl 24)
        return intArrayOf(leInt(0), leInt(4), leInt(8), leInt(12))
    }

    private fun packInlineWords(utf8: ByteArray): Pair<Long, Long> {
        val tmp = ByteArray(16)
        val n = utf8.size
        tmp[0] = (n and 0xFF).toByte()
        tmp[1] = ((n ushr 8) and 0xFF).toByte()
        tmp[2] = ((n ushr 16) and 0xFF).toByte()
        tmp[3] = ((n ushr 24) and 0xFF).toByte()
        utf8.copyInto(tmp, 4)
        fun leLong(off: Int): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((tmp[off + i].toLong() and 0xFFL) shl (i * 8))
            }
            return v
        }
        return leLong(0) to leLong(8)
    }
}
