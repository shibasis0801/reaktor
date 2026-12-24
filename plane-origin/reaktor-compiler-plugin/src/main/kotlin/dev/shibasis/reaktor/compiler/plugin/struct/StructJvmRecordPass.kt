@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.struct

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.irAnnotation
import org.jetbrains.kotlin.ir.builders.irDelegatingConstructorCall
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isInterface
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid

/**
 * Synthesizes `@kotlin.jvm.JvmRecord` + `java.lang.Record` supertype and constructor delegation
 * on immutable `data class` declarations implementing [dev.shibasis.reaktor.struct.Struct] on JVM,
 * skipping mutable (`var`) structs.
 */
internal class StructJvmRecordPass(private val pluginContext: IrPluginContext) {

    @Suppress("DEPRECATION")
    fun run(moduleFragment: IrModuleFragment) {
        // Android compileSdk >= 34 puts java.lang.Record on the compile classpath even when minSdk < 34,
        // where ART lacks java.lang.Record at runtime. Skip automatic @JvmRecord on Android compilations.
        if (pluginContext.referenceClass(StructIds.ANDROID_OS_BUILD_CLASS_ID) != null) return
        val jvmRecordSymbol = pluginContext.referenceClass(StructIds.JVM_RECORD_CLASS_ID) ?: return
        val javaLangRecordSymbol = pluginContext.referenceClass(StructIds.JAVA_LANG_RECORD_CLASS_ID) ?: return

        moduleFragment.transform(
            object : IrElementTransformerVoid() {
                override fun visitClass(declaration: IrClass): IrStatement {
                    if (declaration.isData && !declaration.isInterface && implementsStruct(declaration)) {
                        trySynthesizeJvmRecord(declaration, jvmRecordSymbol, javaLangRecordSymbol)
                    }
                    return super.visitClass(declaration)
                }
            },
            null,
        )
    }

    private fun trySynthesizeJvmRecord(
        irClass: IrClass,
        jvmRecordSymbol: IrClassSymbol,
        javaLangRecordSymbol: IrClassSymbol,
    ) {
        if (irClass.hasAnnotation(StructIds.JVM_RECORD_FQ_NAME)) return

        val ctor = irClass.primaryConstructor ?: return
        val ctorParamNames = ctor.parameters.filter { it.name.asString() != "<this>" }.map { it.name }.toSet()
        if (ctorParamNames.isEmpty()) return

        val ctorProps: List<IrProperty> = irClass.properties.filter { it.name in ctorParamNames }.toList()
        if (ctorProps.any { it.isVar }) return
        if (irClass.superTypes.any { it.classOrNull != pluginContext.irBuiltIns.anyClass && !it.classOrNull!!.owner.isInterface }) {
            return
        }

        val jvmRecordCtor = jvmRecordSymbol.constructors.firstOrNull() ?: return
        val recordCtor = javaLangRecordSymbol.constructors.firstOrNull() ?: return

        val classBuilder = DeclarationIrBuilder(pluginContext, irClass.symbol, irClass.startOffset, irClass.endOffset)
        irClass.annotations = irClass.annotations + classBuilder.irAnnotation(jvmRecordCtor)

        val recordType = javaLangRecordSymbol.defaultType
        irClass.superTypes = irClass.superTypes.map { st ->
            if (st.classOrNull == pluginContext.irBuiltIns.anyClass) recordType else st
        }.let { list ->
            if (list.any { it.classOrNull == javaLangRecordSymbol }) list else listOf(recordType) + list
        }

        ctor.body?.transform(
            object : IrElementTransformerVoid() {
                override fun visitDelegatingConstructorCall(expression: IrDelegatingConstructorCall): IrExpression {
                    val ownerCls = expression.symbol.owner.parent as? IrClass
                    if (ownerCls?.symbol == pluginContext.irBuiltIns.anyClass) {
                        val ctorBuilder = DeclarationIrBuilder(pluginContext, ctor.symbol, expression.startOffset, expression.endOffset)
                        return ctorBuilder.irDelegatingConstructorCall(recordCtor.owner)
                    }
                    return super.visitDelegatingConstructorCall(expression)
                }
            },
            null,
        )
    }

    companion object {
        fun implementsInterface(irClass: IrClass, targetFqName: org.jetbrains.kotlin.name.FqName): Boolean {
            val visited = HashSet<IrClass>()
            fun dfs(cls: IrClass): Boolean {
                if (!visited.add(cls)) return false
                for (st in cls.superTypes) {
                    val owner = st.classOrNull?.owner ?: continue
                    if (owner.fqNameWhenAvailable == targetFqName) return true
                    if (dfs(owner)) return true
                }
                return false
            }
            return dfs(irClass)
        }

        fun implementsStruct(irClass: IrClass): Boolean =
            irClass.fqNameWhenAvailable != StructIds.STRUCT_FQ_NAME &&
                irClass.fqNameWhenAvailable != StructIds.INTERNED_STRUCT_FQ_NAME &&
                irClass.fqNameWhenAvailable != StructIds.TILED_STRUCT_FQ_NAME &&
                implementsInterface(irClass, StructIds.STRUCT_FQ_NAME)
    }
}
