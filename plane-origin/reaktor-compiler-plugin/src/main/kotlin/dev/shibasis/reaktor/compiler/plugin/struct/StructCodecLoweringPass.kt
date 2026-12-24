@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.shibasis.reaktor.compiler.plugin.struct

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.IrBlockBodyBuilder
import org.jetbrains.kotlin.ir.builders.declarations.addGetter
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildField
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildProperty
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irEqualsNull
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irIs
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrEnumEntry
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetEnumValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.SYNTHETIC_OFFSET
import org.jetbrains.kotlin.ir.util.companionObject
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.isEnumClass
import org.jetbrains.kotlin.ir.util.isInterface
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Synthesizes zero-reflection `reaktor-struct` Rev 4.1 [StructCodec] implementations in K2 IR
 * for classes, sealed hierarchies, generic specializations, and recursive graphs implementing
 * `dev.shibasis.reaktor.struct.Struct` (plus their transitive field closure).
 *
 * Features:
 * - Closed sealed hierarchies (`sealed interface` / `sealed class` + `data object`) -> `SlotKind.UNION`
 * - Self/mutually recursive graphs (`TreeNode?`, `List<TreeNode>`) -> `SlotKind.REF`
 * - Embedded arbitrary `Struct` fields (`val payload: Struct`) -> `SlotKind.ANY`
 * - Generic struct monomorphization (`Page<ScoreResp>` -> `Page_ScoreResp`)
 * - Built-ins (`kotlin.time.Duration` -> `I64` ns, `kotlin.uuid.Uuid` -> `BYTES`, `Map<K, V>` -> `ARRAY<MapEntry>`)
 * - Schema evolution fallback with scalar widening & Kotlin default parameter values
 * - Auto-lowering of plain `Service.call` / `stream` / `get` / `post` / `put` / `patch` / `delete`
 */
internal class StructCodecLoweringPass(private val pluginContext: IrPluginContext) {

    private companion object {
        const val KIND_NONE = 0
        const val KIND_BOOL = 1
        const val KIND_I8 = 2
        const val KIND_I16 = 3
        const val KIND_I32 = 4
        const val KIND_I64 = 5
        const val KIND_U8 = 6
        const val KIND_U16 = 7
        const val KIND_U32 = 8
        const val KIND_U64 = 9
        const val KIND_F32 = 10
        const val KIND_F64 = 11
        const val KIND_STR = 12
        const val KIND_BYTES = 13
        const val KIND_STRUCT = 14
        const val KIND_REF = 15
        const val KIND_ARRAY = 16
        const val KIND_MAP = 18
        const val KIND_ANY = 19
        const val KIND_UNION = 20

        const val FEAT_CANONICAL_DIGEST = 1
        const val FEAT_TILED_64 = 2
        const val FEAT_STRING_INTERN_POOL = 4

        const val SFLAG_UNION = 4
    }

    private sealed class FieldKind {
        data class Scalar(val kindCode: Int, val size: Int, val align: Int) : FieldKind()
        data object DurationKind : FieldKind()
        data class UuidKind(val uuidClass: IrClass) : FieldKind()
        data object Str : FieldKind()
        data object Bytes : FieldKind()
        data object AnyStruct : FieldKind()
        data class EnumKind(
            val enumClass: IrClass,
            val taggedEntries: List<Pair<IrEnumEntry, Int>>? = null,
        ) : FieldKind()
        data class ValueClassKind(val valueClass: IrClass, val innerProp: IrProperty, val inner: FieldKind) : FieldKind()
        data class NestedStruct(val key: String, val isRef: Boolean) : FieldKind()
        data class UnionKind(val key: String) : FieldKind()
        data class CollectionKind(val isSet: Boolean, val elemType: IrType, val elem: FieldKind) : FieldKind()
        data class StringMapKind(val valType: IrType, val value: FieldKind) : FieldKind()
        data class GenericMapKind(
            val keyType: IrType,
            val keyKind: FieldKind,
            val valType: IrType,
            val valKind: FieldKind,
            val entryKey: String,
        ) : FieldKind()

        fun wireKindCode(): Int = when (this) {
            is Scalar -> kindCode
            DurationKind -> KIND_I64
            is UuidKind -> KIND_BYTES
            Str -> KIND_STR
            Bytes -> KIND_BYTES
            AnyStruct -> KIND_ANY
            is EnumKind -> KIND_I32
            is ValueClassKind -> inner.wireKindCode()
            is NestedStruct -> if (isRef) KIND_REF else KIND_STRUCT
            is UnionKind -> KIND_UNION
            is CollectionKind -> KIND_ARRAY
            is StringMapKind -> KIND_MAP
            is GenericMapKind -> KIND_ARRAY
        }

        fun wireElemKindCode(): Int = when (this) {
            is CollectionKind -> elem.wireKindCode()
            is StringMapKind -> value.wireKindCode()
            is GenericMapKind -> KIND_STRUCT
            is ValueClassKind -> inner.wireElemKindCode()
            else -> KIND_NONE
        }

        fun auxTargetKey(): String? = when (this) {
            is NestedStruct -> key
            is UnionKind -> key
            is CollectionKind -> elem.auxTargetKey()
            is StringMapKind -> value.auxTargetKey()
            is GenericMapKind -> entryKey
            is ValueClassKind -> inner.auxTargetKey()
            else -> null
        }
    }

    private data class AnalyzedField(
        val name: String,
        val paramIndex: Int,
        val param: IrValueParameter,
        val property: IrProperty,
        val irType: IrType,
        val nullable: Boolean,
        val fieldKind: FieldKind,
        val presenceBit1Based: Int,
        var offset: Int = 0,
    )

    private sealed class AnalyzedNode {
        abstract val key: String
        abstract val name: String
        abstract val irType: IrType
        abstract var shapeId: Int
        abstract var compileIdx: Int
        abstract var rowSize: Int
        abstract var alignment: Int
        abstract val flags: Int
    }

    private data class AnalyzedStruct(
        override val key: String,
        val irClass: IrClass,
        override val irType: IrType,
        val typeArgs: List<IrType>,
        override val name: String,
        val isObject: Boolean,
        val fieldsInCtorOrder: List<AnalyzedField>,
        override var shapeId: Int = 0,
        override var compileIdx: Int = 0,
        override var rowSize: Int = 1,
        override var alignment: Int = 1,
        var optionalCount: Int = 0,
        var presenceOffset: Int = 0,
    ) : AnalyzedNode() {
        override val flags: Int = 0
    }

    private data class AnalyzedUnion(
        override val key: String,
        val sealedClass: IrClass,
        override val irType: IrType,
        override val name: String,
        val variantsSorted: List<AnalyzedStruct>,
        override var shapeId: Int = 0,
        override var compileIdx: Int = 0,
        override var rowSize: Int = 8,
        override var alignment: Int = 4,
    ) : AnalyzedNode() {
        override val flags: Int = SFLAG_UNION
    }

    private data class AnalyzedMapEntry(
        override val key: String,
        override val name: String,
        override val irType: IrType,
        val keyKind: FieldKind,
        val valKind: FieldKind,
        var keyOffset: Int = 0,
        var valOffset: Int = 0,
        override var shapeId: Int = 0,
        override var compileIdx: Int = 0,
        override var rowSize: Int = 1,
        override var alignment: Int = 1,
    ) : AnalyzedNode() {
        override val flags: Int = 0
    }

    private data class ClosureResult(
        val reserveOrder: List<AnalyzedNode>,
        val finalizeOrder: List<AnalyzedNode>,
        val root: AnalyzedNode,
        val byKey: Map<String, AnalyzedNode>,
    )

    private lateinit var structCodecCls: IrClassSymbol
    private lateinit var runtimeObj: IrClassSymbol
    private lateinit var blockBuilderCls: IrClassSymbol
    private lateinit var fieldDefCls: IrClassSymbol
    private lateinit var shapeDefCls: IrClassSymbol
    private lateinit var byteArrayCls: IrClassSymbol
    private lateinit var longArrayCls: IrClassSymbol
    private lateinit var intPlusInt: IrSimpleFunctionSymbol

    private val codecPropCache = HashMap<Pair<IrFile, String>, IrProperty>()
    private var currentFile: IrFile? = null
    private val parentStack = ArrayDeque<IrDeclarationParent>()
    private var lambdaSeq: Int = 0

    @Suppress("DEPRECATION")
    fun run(moduleFragment: IrModuleFragment) {
        structCodecCls = pluginContext.referenceClass(StructIds.STRUCT_CODEC_CLASS_ID) ?: return
        runtimeObj = pluginContext.referenceClass(StructIds.STRUCT_CODEC_RUNTIME_CLASS_ID) ?: return
        blockBuilderCls = pluginContext.referenceClass(StructIds.BLOCK_BUILDER_CLASS_ID) ?: return
        fieldDefCls = pluginContext.referenceClass(StructIds.FIELD_DEF_CLASS_ID) ?: return
        shapeDefCls = pluginContext.referenceClass(StructIds.SHAPE_DEF_CLASS_ID) ?: return
        byteArrayCls = pluginContext.referenceClass(ClassId(FqName("kotlin"), Name.identifier("ByteArray"))) ?: return
        longArrayCls = pluginContext.referenceClass(ClassId(FqName("kotlin"), Name.identifier("LongArray"))) ?: return
        intPlusInt = pluginContext.irBuiltIns.intClass.owner.functions.first { fn ->
            fn.name.asString() == "plus" &&
                fn.parameters.count { it.kind == IrParameterKind.Regular } == 1 &&
                fn.parameters.first { it.kind == IrParameterKind.Regular }.type == pluginContext.irBuiltIns.intType
        }.symbol

        for (file in moduleFragment.files) {
            currentFile = file
            lambdaSeq = 0
            parentStack.clear()
            parentStack.addLast(file)
            synthesizeStructBytesOverrides(file)
            file.transform(
                object : IrElementTransformerVoid() {
                    override fun visitDeclaration(declaration: org.jetbrains.kotlin.ir.declarations.IrDeclarationBase): IrStatement {
                        val isParent = declaration is IrDeclarationParent
                        if (isParent) parentStack.addLast(declaration as IrDeclarationParent)
                        return try {
                            super.visitDeclaration(declaration)
                        } finally {
                            if (isParent) parentStack.removeLast()
                        }
                    }

                    override fun visitCall(expression: IrCall): IrExpression {
                        val transformed = super.visitCall(expression) as IrCall
                        return tryLowerCall(transformed) ?: transformed
                    }
                },
                null,
            )
        }
        currentFile = null
    }

    private fun synthesizeStructBytesOverrides(file: IrFile) {
        val encodeFn = structCodecCls.owner.functions.first { it.name.asString() == "encode" }.symbol
        fun visitClass(cls: IrClass) {
            for (nested in cls.declarations.filterIsInstance<IrClass>().toList()) visitClass(nested)
            if (cls.isInterface || cls.modality == Modality.ABSTRACT || cls.modality == Modality.SEALED ||
                cls.isEnumClass || cls.isCompanion || cls.typeParameters.isNotEmpty()
            ) return
            val fq = cls.fqNameWhenAvailable ?: return
            if (fq == StructIds.STRUCT_FQ_NAME || fq == StructIds.STRUCT_BLOCK_CLASS_ID.asSingleFqName()) return
            if (!StructJvmRecordPass.implementsStruct(cls)) return
            val existing = cls.functions.firstOrNull {
                it.name.asString() == "structBytes" &&
                    it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 0
            } ?: return
            if (!existing.isFakeOverride) return
            val codecProp = runCatching { getOrCreateCodecProperty(file, cls.defaultType) }.getOrNull() ?: return
            existing.isFakeOverride = false
            existing.origin = IrDeclarationOrigin.DEFINED
            existing.modality = if (cls.modality == Modality.FINAL) Modality.FINAL else Modality.OPEN
            val thisParam = existing.parameters.first { it.kind == IrParameterKind.DispatchReceiver }
            val b = DeclarationIrBuilder(pluginContext, existing.symbol, cls.startOffset, cls.endOffset)
            existing.body = b.irBlockBody {
                val enc = irCall(encodeFn).apply {
                    arguments[0] = irCall(codecProp.getter!!.symbol)
                    arguments[1] = irGet(thisParam)
                }
                +irReturn(enc)
            }
        }
        for (decl in file.declarations.filterIsInstance<IrClass>().toList()) visitClass(decl)
    }

    private fun currentOwnerParent(): IrDeclarationParent = parentStack.last()

    private fun isServiceClass(cls: IrClass, visited: MutableSet<IrClass> = HashSet()): Boolean {
        if (!visited.add(cls)) return false
        if (cls.fqNameWhenAvailable == StructIds.SERVICE_CLASS_ID.asSingleFqName()) return true
        for (st in cls.superTypes) {
            val superCls = st.classOrNull?.owner ?: continue
            if (isServiceClass(superCls, visited)) return true
        }
        return false
    }

    private fun isStructOrDynamic(type: IrType): Boolean {
        val cls = type.classOrNull?.owner ?: return false
        return cls.fqNameWhenAvailable == StructIds.STRUCT_FQ_NAME ||
            StructJvmRecordPass.implementsStruct(cls)
    }

    private fun isUnitType(type: IrType): Boolean =
        type.classOrNull?.owner?.fqNameWhenAvailable?.asString() == "kotlin.Unit"

    private fun isBinaryServicePair(inType: IrType, outType: IrType): Boolean {
        val inIsStruct = isStructOrDynamic(inType)
        val outIsStruct = isStructOrDynamic(outType)
        if (!inIsStruct && !outIsStruct) return false
        return (inIsStruct || isUnitType(inType)) && (outIsStruct || isUnitType(outType))
    }

    private fun tryLowerCall(call: IrCall): IrExpression? {
        val callee = call.symbol.owner
        val parentCls = callee.parent as? IrClass ?: return null
        val parentFq = parentCls.fqNameWhenAvailable ?: return null
        val calleeName = callee.name.asString()

        if (parentFq == StructIds.STRUCT_COMPANION_CLASS_ID.asSingleFqName()) {
            return lowerStructCompanionCall(call, calleeName)
        }
        if (isServiceClass(parentCls)) {
            val inType = call.typeArguments.getOrNull(0) ?: return null
            val outType = call.typeArguments.getOrNull(1) ?: return null
            if (!isBinaryServicePair(inType, outType)) return null
            return when (calleeName) {
                "call" -> lowerServiceStructCall(call, httpMethodName = null)
                "get" -> lowerServiceStructCall(call, httpMethodName = "GET")
                "post" -> lowerServiceStructCall(call, httpMethodName = "POST")
                "put" -> lowerServiceStructCall(call, httpMethodName = "PUT")
                "patch" -> lowerServiceStructCall(call, httpMethodName = "PATCH")
                "delete" -> lowerServiceStructCall(call, httpMethodName = "DELETE")
                "stream" -> lowerServiceStructStream(call, "binaryStreamCompiled")
                "clientStream" -> lowerServiceStructStream(call, "binaryClientStreamCompiled")
                "bidiStream" -> lowerServiceStructStream(call, "binaryBidiStreamCompiled")
                "liveState" -> lowerServiceStructStream(call, "binaryLiveStateCompiled")
                else -> null
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun lowerStructCompanionCall(call: IrCall, name: String): IrExpression? {
        if (name != "codec" && name != "encode" && name != "decode" && name != "encodeList" && name != "decodeList") {
            return null
        }
        val typeArg = call.typeArguments.firstOrNull() ?: return null
        val targetCls = typeArg.classOrNull?.owner ?: error("Struct.$name requires a concrete Struct class, got $typeArg")
        val file = currentFile ?: return null
        val b = DeclarationIrBuilder(pluginContext, file.symbol, call.startOffset, call.endOffset)

        if (targetCls.fqNameWhenAvailable == StructIds.STRUCT_FQ_NAME) {
            val structCompanion = pluginContext.referenceClass(StructIds.STRUCT_COMPANION_CLASS_ID)!!
            return when (name) {
                "encode" -> null
                "decode" -> {
                    if (call.arguments.size == 2) {
                        call.arguments[1]
                    } else {
                        val openFn = structCompanion.owner.functions.first { it.name.asString() == "open" }
                        b.irCall(openFn.symbol).apply {
                            arguments[0] = b.irGetObject(structCompanion)
                            arguments[1] = call.arguments[1]
                            arguments[2] = call.arguments.getOrNull(2)
                            arguments[3] = call.arguments.getOrNull(3)
                            arguments[4] = b.irBoolean(true)
                        }
                    }
                }
                else -> error("Struct.$name<Struct>() requires a concrete Struct subtype; use Struct.open() or Struct.build() for schema-less blocks")
            }
        }

        require(StructJvmRecordPass.implementsStruct(targetCls)) {
            "Struct.$name requires '${targetCls.fqNameWhenAvailable}' to implement dev.shibasis.reaktor.struct.Struct"
        }
        val codecProp = getOrCreateCodecProperty(file, typeArg.makeNotNull())
        val codecExpr = b.irCall(codecProp.getter!!.symbol)

        if (name == "codec") return codecExpr

        val regularCount = call.arguments.size - 1
        val method = structCodecCls.owner.functions.firstOrNull { fn ->
            if (fn.name.asString() != name) return@firstOrNull false
            val regParams = fn.parameters.filter { it.kind == IrParameterKind.Regular }
            if (regParams.size != regularCount) return@firstOrNull false
            if (name == "decode" && regularCount == 1) {
                regParams[0].type.classOrNull?.owner?.fqNameWhenAvailable == StructIds.STRUCT_FQ_NAME
            } else {
                true
            }
        } ?: return null

        val lowered = b.irCall(method.symbol)
        lowered.arguments[0] = codecExpr
        for (i in 1 until call.arguments.size) {
            lowered.arguments[i] = call.arguments[i]
        }
        return lowered
    }

    @Suppress("DEPRECATION")
    private fun lowerServiceStructCall(call: IrCall, httpMethodName: String?): IrExpression? {
        val inType = call.typeArguments.getOrNull(0) ?: return null
        val outType = call.typeArguments.getOrNull(1) ?: return null
        val file = currentFile ?: return null
        val ownerParent = currentOwnerParent()
        val b = DeclarationIrBuilder(pluginContext, file.symbol, call.startOffset, call.endOffset)

        val serviceCls = pluginContext.referenceClass(StructIds.SERVICE_CLASS_ID)?.owner ?: return null
        val compiledFn = serviceCls.functions.firstOrNull {
            it.name.asString() == "binaryCallCompiled"
        } ?: return null

        val (inCodec, inName) = buildBinaryCodecForServiceType(b, file, ownerParent, inType)
        val (outCodec, outName) = buildBinaryCodecForServiceType(b, file, ownerParent, outType)

        val lowered = b.irCall(compiledFn.symbol)
        lowered.typeArguments[0] = inType
        lowered.typeArguments[1] = outType
        lowered.arguments[0] = call.arguments[0]
        lowered.arguments[1] = inCodec
        lowered.arguments[2] = outCodec
        lowered.arguments[3] = b.irString(inName)
        lowered.arguments[4] = b.irString(outName)
        if (httpMethodName != null) {
            val routeCls = pluginContext.referenceClass(StructIds.ROUTE_CLASS_ID)?.owner ?: return null
            val httpMethodCls = pluginContext.referenceClass(StructIds.HTTP_METHOD_CLASS_ID)?.owner ?: return null
            val enumEntry = httpMethodCls.declarations
                .filterIsInstance<org.jetbrains.kotlin.ir.declarations.IrEnumEntry>()
                .first { it.name.asString() == httpMethodName }
            val routeCtor = routeCls.primaryConstructor ?: return null
            val routeExpr = b.irCallConstructor(routeCtor.symbol, emptyList()).apply {
                arguments[0] = IrGetEnumValueImpl(
                    call.startOffset,
                    call.endOffset,
                    httpMethodCls.defaultType,
                    enumEntry.symbol,
                )
                arguments[1] = call.arguments[1]
            }
            lowered.arguments[5] = routeExpr
            for (i in 2 until call.arguments.size) {
                lowered.arguments[4 + i] = call.arguments[i]
            }
        } else {
            for (i in 1 until call.arguments.size) {
                lowered.arguments[4 + i] = call.arguments[i]
            }
        }
        return lowered
    }

    @Suppress("DEPRECATION")
    private fun lowerServiceStructStream(call: IrCall, compiledName: String): IrExpression? {
        val inType = call.typeArguments.getOrNull(0) ?: return null
        val outType = call.typeArguments.getOrNull(1) ?: return null
        val file = currentFile ?: return null
        val ownerParent = currentOwnerParent()
        val b = DeclarationIrBuilder(pluginContext, file.symbol, call.startOffset, call.endOffset)

        val serviceCls = pluginContext.referenceClass(StructIds.SERVICE_CLASS_ID)?.owner ?: return null
        val compiledFn = serviceCls.functions.firstOrNull {
            it.name.asString() == compiledName
        } ?: return null

        val (inCodec, inName) = buildBinaryCodecForServiceType(b, file, ownerParent, inType)
        val (outCodec, outName) = buildBinaryCodecForServiceType(b, file, ownerParent, outType)

        val lowered = b.irCall(compiledFn.symbol)
        lowered.typeArguments[0] = inType
        lowered.typeArguments[1] = outType
        lowered.arguments[0] = call.arguments[0]
        lowered.arguments[1] = inCodec
        lowered.arguments[2] = outCodec
        lowered.arguments[3] = b.irString(inName)
        lowered.arguments[4] = b.irString(outName)
        for (i in 1 until call.arguments.size) {
            lowered.arguments[4 + i] = call.arguments[i]
        }
        return lowered
    }

    @Suppress("DEPRECATION")
    private fun buildBinaryCodecForServiceType(
        b: DeclarationIrBuilder,
        file: IrFile,
        ownerParent: IrDeclarationParent,
        type: IrType,
    ): Pair<IrExpression, String> {
        val cls = type.classOrNull?.owner
            ?: error("Service binary call requires concrete Struct/Unit type, got $type")
        val fq = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()

        if (fq == "kotlin.Unit") {
            val unitObj = pluginContext.referenceClass(StructIds.UNIT_BINARY_CODEC_CLASS_ID)
                ?: error("Missing UnitBinaryCodec")
            return b.irGetObject(unitObj) to "kotlin.Unit"
        }

        val binaryCodecCompanion = pluginContext.referenceClass(StructIds.BINARY_CODEC_COMPANION_CLASS_ID)
            ?: error("Missing BinaryCodec.Companion")
        val ofFn = binaryCodecCompanion.owner.functions.first { it.name.asString() == "of" }

        if (fq == StructIds.STRUCT_FQ_NAME.asString()) {
            val structCls = pluginContext.referenceClass(StructIds.STRUCT_CLASS_ID)!!
            val structCompanion = pluginContext.referenceClass(StructIds.STRUCT_COMPANION_CLASS_ID)!!
            val openFn = structCompanion.owner.functions.first { it.name.asString() == "open" }
            val structBytesFn = structCls.owner.functions.first {
                it.name.asString() == "structBytes" && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 0
            }

            val encodeLambda = buildLambda1(ownerParent, type, byteArrayCls.defaultType) { lb, _, pVal ->
                val getBytes = lb.irCall(structBytesFn.symbol).apply { arguments[0] = lb.irGet(pVal) }
                +lb.irReturn(getBytes)
            }
            val decodeLambda = buildLambda3(
                ownerParent,
                byteArrayCls.defaultType,
                pluginContext.irBuiltIns.intType,
                pluginContext.irBuiltIns.intType,
                type,
            ) { lb, _, pBytes, pOff, pLen ->
                val openCall = lb.irCall(openFn.symbol).apply {
                    arguments[0] = lb.irGetObject(structCompanion)
                    arguments[1] = lb.irGet(pBytes)
                    arguments[2] = lb.irGet(pOff)
                    arguments[3] = lb.irGet(pLen)
                    arguments[4] = lb.irBoolean(true)
                }
                +lb.irReturn(openCall)
            }
            val intToLong = pluginContext.irBuiltIns.intClass.owner.functions.first { it.name.asString() == "toLong" }
            val callOf = b.irCall(ofFn.symbol).apply {
                typeArguments[0] = type
                arguments[0] = b.irGetObject(binaryCodecCompanion)
                arguments[1] = b.irCall(intToLong.symbol).apply { arguments[0] = b.irInt(0) }
                arguments[2] = encodeLambda
                arguments[3] = decodeLambda
                arguments[4] = b.irNull()
                arguments[5] = b.irInt(0x52535452)
            }
            return callOf to "reaktor.Struct"
        }

        require(StructJvmRecordPass.implementsStruct(cls)) {
            "Service binary call type '$fq' must implement dev.shibasis.reaktor.struct.Struct (or Unit)"
        }

        val codecProp = getOrCreateCodecProperty(file, type.makeNotNull())
        val fpGetter = structCodecCls.owner.properties.first { it.name.asString() == "fingerprint" }.getter!!.symbol
        val encodeFn = structCodecCls.owner.functions.first { it.name.asString() == "encode" }.symbol
        val decodeFn = structCodecCls.owner.functions.first { it.name.asString() == "decode" }.symbol
        val encodeIntoFn = structCodecCls.owner.functions.first { it.name.asString() == "encodeInto" }.symbol

        val fpExpr = b.irCall(fpGetter).apply { arguments[0] = b.irCall(codecProp.getter!!.symbol) }
        val encodeLambda = buildLambda1(ownerParent, type, byteArrayCls.defaultType) { lb, _, pVal ->
            val enc = lb.irCall(encodeFn).apply {
                arguments[0] = lb.irCall(codecProp.getter!!.symbol)
                arguments[1] = lb.irGet(pVal)
            }
            +lb.irReturn(enc)
        }
        val decodeLambda = buildLambda3(
            ownerParent,
            byteArrayCls.defaultType,
            pluginContext.irBuiltIns.intType,
            pluginContext.irBuiltIns.intType,
            type,
        ) { lb, _, pBytes, pOff, pLen ->
            val dec = lb.irCall(decodeFn, type).apply {
                arguments[0] = lb.irCall(codecProp.getter!!.symbol)
                arguments[1] = lb.irGet(pBytes)
                arguments[2] = lb.irGet(pOff)
                arguments[3] = lb.irGet(pLen)
            }
            +lb.irReturn(dec)
        }
        val encodeIntoLambda = buildLambda3(
            ownerParent,
            type,
            byteArrayCls.defaultType,
            pluginContext.irBuiltIns.intType,
            pluginContext.irBuiltIns.intType,
        ) { lb, _, pVal, pDst, pOff ->
            val encInto = lb.irCall(encodeIntoFn).apply {
                arguments[0] = lb.irCall(codecProp.getter!!.symbol)
                arguments[1] = lb.irGet(pVal)
                arguments[2] = lb.irGet(pDst)
                arguments[3] = lb.irGet(pOff)
            }
            +lb.irReturn(encInto)
        }
        val callOf = b.irCall(ofFn.symbol).apply {
            typeArguments[0] = type
            arguments[0] = b.irGetObject(binaryCodecCompanion)
            arguments[1] = fpExpr
            arguments[2] = encodeLambda
            arguments[3] = decodeLambda
            arguments[4] = encodeIntoLambda
            arguments[5] = b.irInt(0x52535452)
        }
        return callOf to canonicalTypeKey(type.makeNotNull())
    }

    private fun getOrCreateCodecProperty(file: IrFile, rootType: IrType): IrProperty {
        val cacheKey = canonicalTypeKey(rootType)
        codecPropCache[file to cacheKey]?.let { return it }

        val closure = analyzeClosure(rootType)
        val rootCls = rootType.classOrNull!!.owner
        val features = computeFeatures(rootCls)
        val codecType = structCodecCls.typeWith(rootType)
        val mangled = cacheKey.replace(Regex("[^A-Za-z0-9_]"), "_")
        val propName = Name.identifier("__rstruct_codec_$mangled")

        val prop = pluginContext.irFactory.buildProperty {
            origin = IrDeclarationOrigin.DEFINED
            name = propName
            visibility = DescriptorVisibilities.PRIVATE
            modality = Modality.FINAL
            isVar = false
        }.apply {
            parent = file
        }

        val field = pluginContext.irFactory.buildField {
            origin = IrDeclarationOrigin.PROPERTY_BACKING_FIELD
            name = propName
            visibility = DescriptorVisibilities.PRIVATE
            type = codecType
            isFinal = true
            isStatic = true
        }.apply {
            parent = file
            correspondingPropertySymbol = prop.symbol
            val initBuilder = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET)
            initializer = pluginContext.irFactory.createExpressionBody(
                SYNTHETIC_OFFSET,
                SYNTHETIC_OFFSET,
                buildCreateCodecCall(initBuilder, file, mangled, closure, features),
            )
        }
        prop.backingField = field

        prop.addGetter {
            origin = IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR
            visibility = DescriptorVisibilities.PRIVATE
            returnType = codecType
        }.apply {
            body = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                +irReturn(irGetField(null, field))
            }
        }

        file.declarations.add(prop)
        codecPropCache[file to cacheKey] = prop
        return prop
    }

    private fun computeFeatures(rootClass: IrClass): Int {
        var f = FEAT_CANONICAL_DIGEST
        if (StructJvmRecordPass.implementsInterface(rootClass, StructIds.INTERNED_STRUCT_FQ_NAME)) {
            f = f or FEAT_STRING_INTERN_POOL
        }
        if (StructJvmRecordPass.implementsInterface(rootClass, StructIds.TILED_STRUCT_FQ_NAME)) {
            f = f or FEAT_TILED_64
        }
        return f
    }

    private fun buildCreateCodecCall(
        b: DeclarationIrBuilder,
        file: IrFile,
        mangled: String,
        closure: ClosureResult,
        features: Int,
    ): IrExpression {
        val createFn = runtimeObj.owner.functions.first { it.name.asString() == "createCodecWithFps" }
        val regLambda = buildRegisterShapesLambda(file, closure)
        val writeLambda = buildWriteRowLambda(file, mangled, closure)
        val readLambda = buildReadRowLambda(file, mangled, closure)

        return b.irCall(createFn.symbol).apply {
            typeArguments[0] = closure.root.irType
            arguments[0] = b.irGetObject(runtimeObj)
            arguments[1] = b.irInt(features)
            arguments[2] = regLambda
            arguments[3] = writeLambda
            arguments[4] = readLambda
        }
    }

    private fun buildRegisterShapesLambda(ownerParent: IrDeclarationParent, closure: ClosureResult): IrExpression {
        val makeFieldFn = runtimeObj.owner.functions.first { it.name.asString() == "makeField" }
        val reserveFn = runtimeObj.owner.functions.first { it.name.asString() == "reserveShape" }
        val finalizeFn = runtimeObj.owner.functions.first { it.name.asString() == "finalizeReservedShape" }

        return buildLambda1(ownerParent, blockBuilderCls.defaultType, pluginContext.irBuiltIns.intType) { lb, _, pBuilder ->
            val sidVars = HashMap<String, IrVariable>()
            // Pass 1: Reserve all shape IDs upfront (supports recursive REF & mutual cycles!)
            for (node in closure.reserveOrder) {
                val callReserve = lb.irCall(reserveFn.symbol).apply {
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(pBuilder)
                    arguments[2] = lb.irString(node.name)
                    arguments[3] = lb.irInt(node.flags)
                }
                sidVars[node.key] = lb.irTemporary(callReserve, nameHint = "sid_${node.compileIdx}")
            }

            // Pass 2: Finalize shapes in post-order (inline children before parents)
            for (node in closure.finalizeOrder) {
                val fieldExprs: List<IrExpression> = when (node) {
                    is AnalyzedStruct -> node.fieldsInCtorOrder.map { f ->
                        val auxKey = f.fieldKind.auxTargetKey()
                        val auxExpr = if (auxKey != null) lb.irGet(sidVars.getValue(auxKey)) else lb.irInt(0)
                        lb.irCall(makeFieldFn.symbol).apply {
                            arguments[0] = lb.irGetObject(runtimeObj)
                            arguments[1] = lb.irString(f.name)
                            arguments[2] = lb.irInt(f.fieldKind.wireKindCode())
                            arguments[3] = lb.irInt(f.fieldKind.wireElemKindCode())
                            arguments[4] = auxExpr
                            arguments[5] = lb.irInt(f.presenceBit1Based)
                        }
                    }
                    is AnalyzedUnion -> node.variantsSorted.map { arm ->
                        lb.irCall(makeFieldFn.symbol).apply {
                            arguments[0] = lb.irGetObject(runtimeObj)
                            arguments[1] = lb.irString(arm.name)
                            arguments[2] = lb.irInt(KIND_REF)
                            arguments[3] = lb.irInt(KIND_NONE)
                            arguments[4] = lb.irGet(sidVars.getValue(arm.key))
                            arguments[5] = lb.irInt(0)
                        }
                    }
                    is AnalyzedMapEntry -> listOf(
                        lb.irCall(makeFieldFn.symbol).apply {
                            arguments[0] = lb.irGetObject(runtimeObj)
                            arguments[1] = lb.irString("key")
                            arguments[2] = lb.irInt(node.keyKind.wireKindCode())
                            arguments[3] = lb.irInt(node.keyKind.wireElemKindCode())
                            val kAux = node.keyKind.auxTargetKey()
                            arguments[4] = if (kAux != null) lb.irGet(sidVars.getValue(kAux)) else lb.irInt(0)
                            arguments[5] = lb.irInt(0)
                        },
                        lb.irCall(makeFieldFn.symbol).apply {
                            arguments[0] = lb.irGetObject(runtimeObj)
                            arguments[1] = lb.irString("value")
                            arguments[2] = lb.irInt(node.valKind.wireKindCode())
                            arguments[3] = lb.irInt(node.valKind.wireElemKindCode())
                            val vAux = node.valKind.auxTargetKey()
                            arguments[4] = if (vAux != null) lb.irGet(sidVars.getValue(vAux)) else lb.irInt(0)
                            arguments[5] = lb.irInt(0)
                        },
                    )
                }
                +lb.irCall(finalizeFn.symbol).apply {
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(pBuilder)
                    arguments[2] = lb.irGet(sidVars.getValue(node.key))
                    arguments[3] = lb.irVararg(fieldDefCls.defaultType, fieldExprs)
                }
            }
            +lb.irReturn(lb.irGet(sidVars.getValue(closure.root.key)))
        }
    }

    // ---- Per-Shape Write Functions (Supports Recursion, Unions, Generics, ANY) ----

    private fun buildWriteRowLambda(file: IrFile, mangled: String, closure: ClosureResult): IrExpression {
        val writeFns = HashMap<String, IrSimpleFunction>()
        for (node in closure.reserveOrder) {
            if (node is AnalyzedMapEntry) continue
            val fn = pluginContext.irFactory.buildFun {
                origin = IrDeclarationOrigin.DEFINED
                name = Name.identifier("__rstruct_w_${mangled}_${node.compileIdx}")
                visibility = DescriptorVisibilities.PRIVATE
                returnType = pluginContext.irBuiltIns.unitType
            }.apply {
                parent = file
                addValueParameter("b", blockBuilderCls.defaultType)
                addValueParameter("off", pluginContext.irBuiltIns.intType)
                addValueParameter("v", node.irType)
            }
            writeFns[node.key] = fn
            file.declarations.add(fn)
        }

        for (node in closure.reserveOrder) {
            val fn = writeFns[node.key] ?: continue
            val pB = fn.parameters[0]
            val pOff = fn.parameters[1]
            val pV = fn.parameters[2]
            fn.body = DeclarationIrBuilder(pluginContext, fn.symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                when (node) {
                    is AnalyzedStruct -> emitWriteStructBody(this, fn, node, closure.byKey, writeFns, pB, pOff, pV)
                    is AnalyzedUnion -> emitWriteUnionBody(this, node, writeFns, pB, pOff, pV)
                    is AnalyzedMapEntry -> {}
                }
                +irReturn(irGetObject(pluginContext.irBuiltIns.unitClass))
            }
        }

        val rootFn = writeFns.getValue(closure.root.key)
        return buildLambda3(
            file,
            blockBuilderCls.defaultType,
            pluginContext.irBuiltIns.intType,
            closure.root.irType,
            pluginContext.irBuiltIns.unitType,
        ) { lb, _, pBuilder, pRowOff, pVal ->
            +lb.irCall(rootFn.symbol).apply {
                arguments[0] = lb.irGet(pBuilder)
                arguments[1] = lb.irGet(pRowOff)
                arguments[2] = lb.irGet(pVal)
            }
            +lb.irReturn(lb.irGetObject(pluginContext.irBuiltIns.unitClass))
        }
    }

    private fun emitWriteStructBody(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        struct: AnalyzedStruct,
        byKey: Map<String, AnalyzedNode>,
        writeFns: Map<String, IrSimpleFunction>,
        builderVar: IrValueParameter,
        rowOffVar: IrValueParameter,
        valVar: IrValueParameter,
    ) {
        if (struct.isObject) return
        val setPresenceFn = blockBuilderCls.owner.functions.first { it.name.asString() == "setPresenceBit" }
        for (f in struct.fieldsInCtorOrder) {
            val propGet = lb.irCall(f.property.getter!!.symbol, f.irType).apply {
                arguments[0] = lb.irGet(valVar)
            }
            if (f.nullable) {
                val fv = lb.irTemporary(propGet, nameHint = "f_${f.name}")
                val presentBody = lb.irBlockBody {
                    +irCall(setPresenceFn.symbol).apply {
                        arguments[0] = irGet(builderVar)
                        arguments[1] = irGet(rowOffVar)
                        arguments[2] = irInt(struct.presenceOffset)
                        arguments[3] = irInt(f.presenceBit1Based - 1)
                    }
                    emitWriteValue(
                        this, ownerParent, f.fieldKind, byKey, writeFns, builderVar,
                        addInt(this, irGet(rowOffVar), f.offset),
                        irAs(irGet(fv), f.irType.makeNotNull()),
                    )
                }
                val isNull = lb.irEqualsNull(lb.irGet(fv))
                val notNull = lb.irCall(pluginContext.irBuiltIns.booleanNotSymbol).apply { arguments[0] = isNull }
                val blockExpr = IrBlockImpl(
                    SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.unitType, null, presentBody.statements,
                )
                with(lb) { +irIfThen(pluginContext.irBuiltIns.unitType, notNull, blockExpr) }
            } else {
                emitWriteValue(
                    lb, ownerParent, f.fieldKind, byKey, writeFns, builderVar,
                    addInt(lb, lb.irGet(rowOffVar), f.offset),
                    propGet,
                )
            }
        }
    }

    private fun emitWriteUnionBody(
        lb: IrBlockBodyBuilder,
        union: AnalyzedUnion,
        writeFns: Map<String, IrSimpleFunction>,
        builderVar: IrValueParameter,
        slotOffVar: IrValueParameter,
        valVar: IrValueParameter,
    ) {
        val allocFn = runtimeObj.owner.functions.first { it.name.asString() == "allocRowRef" }
        val writeUnionFn = runtimeObj.owner.functions.first { it.name.asString() == "writeUnionSlot" }
        val throwFn = runtimeObj.owner.functions.first { it.name.asString() == "throwUnknownUnionTag" }

        var elseExpr: IrExpression = lb.irCall(throwFn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = lb.irString(union.name)
            arguments[2] = lb.irInt(0)
        }
        for (idx in union.variantsSorted.indices.reversed()) {
            val arm = union.variantsSorted[idx]
            val tag = idx + 1
            val armFn = writeFns.getValue(arm.key)
            val armBody = lb.irBlockBody {
                val rOff = irTemporary(
                    irCall(allocFn.symbol).apply {
                        arguments[0] = irGetObject(runtimeObj)
                        arguments[1] = irGet(builderVar)
                        arguments[2] = irInt(arm.rowSize)
                        arguments[3] = irInt(arm.alignment)
                    },
                    nameHint = "uRow_$tag",
                )
                +irCall(armFn.symbol).apply {
                    arguments[0] = irGet(builderVar)
                    arguments[1] = irGet(rOff)
                    arguments[2] = irAs(irGet(valVar), arm.irType)
                }
                +irCall(writeUnionFn.symbol).apply {
                    arguments[0] = irGetObject(runtimeObj)
                    arguments[1] = irGet(builderVar)
                    arguments[2] = irGet(slotOffVar)
                    arguments[3] = irInt(tag)
                    arguments[4] = irGet(rOff)
                }
            }
            val blockExpr = IrBlockImpl(
                SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, pluginContext.irBuiltIns.unitType, null, armBody.statements,
            )
            elseExpr = lb.irIfThenElse(
                pluginContext.irBuiltIns.unitType,
                lb.irIs(lb.irGet(valVar), arm.irType),
                blockExpr,
                elseExpr,
            )
        }
        with(lb) { +elseExpr }
    }

    private fun emitWriteValue(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        fk: FieldKind,
        byKey: Map<String, AnalyzedNode>,
        writeFns: Map<String, IrSimpleFunction>,
        builderVar: IrValueDeclaration,
        slotOffExpr: IrExpression,
        valueExpr: IrExpression,
    ): Unit = with(lb) {
        when (fk) {
            is FieldKind.Scalar -> {
                when (fk.kindCode) {
                    KIND_BOOL -> +callBb(lb, "putBool", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_I8 -> +callBb(lb, "putByte", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_I16 -> +callBb(lb, "putI16", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_I32 -> +callBb(lb, "putI32", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_I64 -> +callBb(lb, "putI64", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_F32 -> +callBb(lb, "putF32", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_F64 -> +callBb(lb, "putF64", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_U8 -> +callRt3(lb, "putU8", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_U16 -> +callRt3(lb, "putU16Val", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_U32 -> +callRt3(lb, "putU32Val", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    KIND_U64 -> +callRt3(lb, "putU64Val", lb.irGet(builderVar), slotOffExpr, valueExpr)
                    else -> error("Unsupported scalar kind ${fk.kindCode}")
                }
            }
            FieldKind.DurationKind -> {
                val nanos = callRt1(lb, "durationToNanos", valueExpr)
                +callBb(lb, "putI64", lb.irGet(builderVar), slotOffExpr, nanos)
            }
            is FieldKind.UuidKind -> {
                val toBytesFn = fk.uuidClass.functions.first {
                    it.name.asString() == "toByteArray" && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 0
                }
                val bytesExpr = lb.irCall(toBytesFn.symbol).apply { arguments[0] = valueExpr }
                +callBb(lb, "writeBytes16", lb.irGet(builderVar), slotOffExpr, bytesExpr)
            }
            FieldKind.Str -> +callBb(lb, "writeStr16", lb.irGet(builderVar), slotOffExpr, valueExpr)
            FieldKind.Bytes -> +callBb(lb, "writeBytes16", lb.irGet(builderVar), slotOffExpr, valueExpr)
            FieldKind.AnyStruct -> {
                +callRt3(lb, "writeEmbeddedStruct", lb.irGet(builderVar), slotOffExpr, valueExpr)
            }
            is FieldKind.EnumKind -> {
                val wireValue = emitEncodeEnumWireValue(lb, fk, valueExpr)
                +callBb(lb, "putI32", lb.irGet(builderVar), slotOffExpr, wireValue)
            }
            is FieldKind.ValueClassKind -> {
                val innerExpr = lb.irCall(fk.innerProp.getter!!.symbol).apply { arguments[0] = valueExpr }
                emitWriteValue(lb, ownerParent, fk.inner, byKey, writeFns, builderVar, slotOffExpr, innerExpr)
            }
            is FieldKind.NestedStruct -> {
                val sub = byKey.getValue(fk.key) as AnalyzedStruct
                val fn = writeFns.getValue(fk.key)
                if (fk.isRef) {
                    val allocFn = runtimeObj.owner.functions.first { it.name.asString() == "allocRowRef" }
                    val writeRefFn = runtimeObj.owner.functions.first { it.name.asString() == "writeRefSlot" }
                    val rOff = lb.irTemporary(
                        lb.irCall(allocFn.symbol).apply {
                            arguments[0] = lb.irGetObject(runtimeObj)
                            arguments[1] = lb.irGet(builderVar)
                            arguments[2] = lb.irInt(sub.rowSize)
                            arguments[3] = lb.irInt(sub.alignment)
                        },
                        nameHint = "refRow",
                    )
                    +lb.irCall(writeRefFn.symbol).apply {
                        arguments[0] = lb.irGetObject(runtimeObj)
                        arguments[1] = lb.irGet(builderVar)
                        arguments[2] = slotOffExpr
                        arguments[3] = lb.irGet(rOff)
                    }
                    +lb.irCall(fn.symbol).apply {
                        arguments[0] = lb.irGet(builderVar)
                        arguments[1] = lb.irGet(rOff)
                        arguments[2] = valueExpr
                    }
                } else {
                    +lb.irCall(fn.symbol).apply {
                        arguments[0] = lb.irGet(builderVar)
                        arguments[1] = slotOffExpr
                        arguments[2] = valueExpr
                    }
                }
            }
            is FieldKind.UnionKind -> {
                val fn = writeFns.getValue(fk.key)
                +lb.irCall(fn.symbol).apply {
                    arguments[0] = lb.irGet(builderVar)
                    arguments[1] = slotOffExpr
                    arguments[2] = valueExpr
                }
            }
            is FieldKind.CollectionKind -> {
                val (es, ea) = sizeAlignOf(fk.elem, byKey)
                val writeArrFn = runtimeObj.owner.functions.first { it.name.asString() == "writeArray" }
                val elemLambda = buildLambda3(
                    ownerParent,
                    blockBuilderCls.defaultType,
                    pluginContext.irBuiltIns.intType,
                    fk.elemType,
                    pluginContext.irBuiltIns.unitType,
                ) { elb, lfn, pb, poff, pelem ->
                    emitWriteValue(elb, lfn, fk.elem, byKey, writeFns, pb, elb.irGet(poff), elb.irGet(pelem))
                    +elb.irReturn(elb.irGetObject(pluginContext.irBuiltIns.unitClass))
                }
                +lb.irCall(writeArrFn.symbol).apply {
                    typeArguments[0] = fk.elemType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(builderVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = valueExpr
                    arguments[4] = lb.irInt(es)
                    arguments[5] = lb.irInt(ea)
                    arguments[6] = elemLambda
                }
            }
            is FieldKind.StringMapKind -> {
                val (vs, va) = sizeAlignOf(fk.value, byKey)
                val valOff = alignUp(16, va)
                val entryAlign = maxOf(8, va)
                val entrySize = alignUp(valOff + vs, entryAlign)
                val writeMapFn = runtimeObj.owner.functions.first { it.name.asString() == "writeStringMap" }
                val valLambda = buildLambda3(
                    ownerParent,
                    blockBuilderCls.defaultType,
                    pluginContext.irBuiltIns.intType,
                    fk.valType,
                    pluginContext.irBuiltIns.unitType,
                ) { vlb, lfn, pb, poff, pval ->
                    emitWriteValue(vlb, lfn, fk.value, byKey, writeFns, pb, vlb.irGet(poff), vlb.irGet(pval))
                    +vlb.irReturn(vlb.irGetObject(pluginContext.irBuiltIns.unitClass))
                }
                +lb.irCall(writeMapFn.symbol).apply {
                    typeArguments[0] = fk.valType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(builderVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = valueExpr
                    arguments[4] = lb.irInt(valOff)
                    arguments[5] = lb.irInt(entrySize)
                    arguments[6] = lb.irInt(entryAlign)
                    arguments[7] = valLambda
                }
            }
            is FieldKind.GenericMapKind -> {
                val entry = byKey.getValue(fk.entryKey) as AnalyzedMapEntry
                val writeMapFn = runtimeObj.owner.functions.first { it.name.asString() == "writeGenericMap" }
                val keyLambda = buildLambda3(
                    ownerParent,
                    blockBuilderCls.defaultType,
                    pluginContext.irBuiltIns.intType,
                    fk.keyType,
                    pluginContext.irBuiltIns.unitType,
                ) { klb, lfn, pb, poff, pk ->
                    emitWriteValue(klb, lfn, fk.keyKind, byKey, writeFns, pb, klb.irGet(poff), klb.irGet(pk))
                    +klb.irReturn(klb.irGetObject(pluginContext.irBuiltIns.unitClass))
                }
                val valLambda = buildLambda3(
                    ownerParent,
                    blockBuilderCls.defaultType,
                    pluginContext.irBuiltIns.intType,
                    fk.valType,
                    pluginContext.irBuiltIns.unitType,
                ) { vlb, lfn, pb, poff, pv ->
                    emitWriteValue(vlb, lfn, fk.valKind, byKey, writeFns, pb, vlb.irGet(poff), vlb.irGet(pv))
                    +vlb.irReturn(vlb.irGetObject(pluginContext.irBuiltIns.unitClass))
                }
                +lb.irCall(writeMapFn.symbol).apply {
                    typeArguments[0] = fk.keyType
                    typeArguments[1] = fk.valType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(builderVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = valueExpr
                    arguments[4] = lb.irInt(entry.rowSize)
                    arguments[5] = lb.irInt(entry.alignment)
                    arguments[6] = lb.irInt(entry.keyOffset)
                    arguments[7] = lb.irInt(entry.valOffset)
                    arguments[8] = keyLambda
                    arguments[9] = valLambda
                }
            }
        }
    }

    // ---- Per-Shape Read Functions (Fast Path + Schema Evolution Fallback + Kotlin Default Values!) ----

    private fun buildReadRowLambda(file: IrFile, mangled: String, closure: ClosureResult): IrExpression {
        val listOfShapesType = pluginContext.irBuiltIns.listClass.typeWith(shapeDefCls.defaultType)
        val readFns = HashMap<String, IrSimpleFunction>()
        for (node in closure.reserveOrder) {
            if (node is AnalyzedMapEntry) continue
            val fn = pluginContext.irFactory.buildFun {
                origin = IrDeclarationOrigin.DEFINED
                name = Name.identifier("__rstruct_r_${mangled}_${node.compileIdx}")
                visibility = DescriptorVisibilities.PRIVATE
                returnType = node.irType
            }.apply {
                parent = file
                addValueParameter("img", byteArrayCls.defaultType)
                addValueParameter("off", pluginContext.irBuiltIns.intType)
                addValueParameter("shapes", listOfShapesType)
                addValueParameter("fps", longArrayCls.defaultType)
                addValueParameter("wireSid", pluginContext.irBuiltIns.intType)
            }
            readFns[node.key] = fn
            file.declarations.add(fn)
        }

        for (node in closure.reserveOrder) {
            val fn = readFns[node.key] ?: continue
            val pI = fn.parameters[0]
            val pO = fn.parameters[1]
            val pS = fn.parameters[2]
            val pF = fn.parameters[3]
            val pSid = fn.parameters[4]
            fn.body = DeclarationIrBuilder(pluginContext, fn.symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                when (node) {
                    is AnalyzedStruct -> emitReadStructBody(this, fn, node, closure.byKey, readFns, pI, pO, pS, pF, pSid)
                    is AnalyzedUnion -> emitReadUnionBody(this, node, readFns, pI, pO, pS, pF, pSid)
                    is AnalyzedMapEntry -> {}
                }
            }
        }

        val rootFn = readFns.getValue(closure.root.key)
        return buildLambda4(
            file,
            byteArrayCls.defaultType,
            pluginContext.irBuiltIns.intType,
            listOfShapesType,
            longArrayCls.defaultType,
            closure.root.irType,
        ) { lb, _, pImg, pRowOff, pShapes, pFps ->
            val rootSidExpr = callRt1(lb, "rootShapeId", lb.irGet(pImg))
            val res = lb.irCall(rootFn.symbol).apply {
                arguments[0] = lb.irGet(pImg)
                arguments[1] = lb.irGet(pRowOff)
                arguments[2] = lb.irGet(pShapes)
                arguments[3] = lb.irGet(pFps)
                arguments[4] = rootSidExpr
            }
            +lb.irReturn(res)
        }
    }

    private fun emitReadStructBody(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        struct: AnalyzedStruct,
        byKey: Map<String, AnalyzedNode>,
        readFns: Map<String, IrSimpleFunction>,
        imgVar: IrValueParameter,
        rowOffVar: IrValueParameter,
        shapesVar: IrValueParameter,
        fpsVar: IrValueParameter,
        wireSidVar: IrValueParameter,
    ) {
        if (struct.isObject) {
            with(lb) { +irReturn(irGetObject(struct.irClass.symbol)) }
            return
        }

        val matchFn = runtimeObj.owner.functions.first { it.name.asString() == "shapeMatchesFingerprint" }
        val isExact = lb.irCall(matchFn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = lb.irGet(shapesVar)
            arguments[2] = lb.irGet(wireSidVar)
            arguments[3] = lb.irGet(fpsVar)
            arguments[4] = lb.irInt(struct.compileIdx)
        }

        val fastBody = lb.irBlockBody {
            val isPresentFn = runtimeObj.owner.functions.first { it.name.asString() == "isPresent" }
            val ctor = struct.irClass.primaryConstructor!!
            val ctorCall = irCallConstructor(ctor.symbol, struct.typeArgs)
            for (f in struct.fieldsInCtorOrder) {
                val valExpr = if (f.nullable) {
                    val present = irCall(isPresentFn.symbol).apply {
                        arguments[0] = irGetObject(runtimeObj)
                        arguments[1] = irGet(imgVar)
                        arguments[2] = irGet(rowOffVar)
                        arguments[3] = irInt(struct.presenceOffset)
                        arguments[4] = irInt(f.presenceBit1Based - 1)
                    }
                    val readPresent = emitReadValueFast(
                        this, ownerParent, f.fieldKind, byKey, readFns, imgVar, shapesVar, fpsVar,
                        addInt(this, irGet(rowOffVar), f.offset),
                    )
                    irIfThenElse(f.irType, present, readPresent, irNull(f.irType))
                } else {
                    emitReadValueFast(
                        this, ownerParent, f.fieldKind, byKey, readFns, imgVar, shapesVar, fpsVar,
                        addInt(this, irGet(rowOffVar), f.offset),
                    )
                }
                ctorCall.arguments[f.paramIndex] = valExpr
            }
            +ctorCall
        }

        val evoBody = lb.irBlockBody {
            val wireShapeVar = irTemporary(
                callRt2(this, "shapeAt", irGet(shapesVar), irGet(wireSidVar)),
                nameHint = "wShape",
            )
            val findFieldFn = runtimeObj.owner.functions.first { it.name.asString() == "findField" }
            val isPresentShapeFn = runtimeObj.owner.functions.first { it.name.asString() == "isFieldPresentInShape" }
            val throwMissingFn = runtimeObj.owner.functions.first { it.name.asString() == "throwMissingField" }

            val paramRemap = HashMap<IrValueSymbol, IrVariable>()
            val argVars = ArrayList<IrVariable>(struct.fieldsInCtorOrder.size)
            for (f in struct.fieldsInCtorOrder) {
                val fdVar = irTemporary(
                    irCall(findFieldFn.symbol).apply {
                        arguments[0] = irGetObject(runtimeObj)
                        arguments[1] = irGet(wireShapeVar)
                        arguments[2] = irString(f.name)
                    },
                    nameHint = "fd_${f.name}",
                )
                val presentExpr = irCall(isPresentShapeFn.symbol).apply {
                    arguments[0] = irGetObject(runtimeObj)
                    arguments[1] = irGet(imgVar)
                    arguments[2] = irGet(rowOffVar)
                    arguments[3] = irGet(wireShapeVar)
                    arguments[4] = irGet(fdVar)
                }
                val readPresentBlockBody = irBlockBody {
                    val nonNullFd = irAs(irGet(fdVar), fieldDefCls.defaultType)
                    +emitReadValueEvolved(
                        this, ownerParent, f.fieldKind, byKey, readFns, imgVar, rowOffVar, shapesVar, fpsVar, nonNullFd,
                    )
                }
                val readPresentExpr = IrBlockImpl(
                    SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, f.irType, null, readPresentBlockBody.statements,
                )
                val absentExpr: IrExpression = when {
                    f.param.defaultValue != null -> {
                        val copied = f.param.defaultValue!!.expression.deepCopyWithSymbols(ownerParent)
                        remapCtorParamRefs(copied, paramRemap)
                    }
                    f.nullable -> irNull(f.irType)
                    else -> irCall(throwMissingFn.symbol).apply {
                        arguments[0] = irGetObject(runtimeObj)
                        arguments[1] = irString(struct.name)
                        arguments[2] = irString(f.name)
                    }
                }
                val v = irTemporary(
                    irIfThenElse(f.irType, presentExpr, readPresentExpr, absentExpr),
                    nameHint = "arg_${f.name}",
                )
                paramRemap[f.param.symbol] = v
                argVars.add(v)
            }
            val ctor = struct.irClass.primaryConstructor!!
            val ctorCall = irCallConstructor(ctor.symbol, struct.typeArgs)
            for ((i, f) in struct.fieldsInCtorOrder.withIndex()) {
                ctorCall.arguments[f.paramIndex] = irGet(argVars[i])
            }
            +ctorCall
        }

        val fastBlock = IrBlockImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, struct.irType, null, fastBody.statements)
        val evoBlock = IrBlockImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, struct.irType, null, evoBody.statements)
        with(lb) { +irReturn(irIfThenElse(struct.irType, isExact, fastBlock, evoBlock)) }
    }

    private fun remapCtorParamRefs(expr: IrExpression, remap: Map<IrValueSymbol, IrVariable>): IrExpression {
        if (remap.isEmpty()) return expr
        return expr.transform(
            object : IrElementTransformerVoid() {
                override fun visitGetValue(expression: IrGetValue): IrExpression {
                    val target = remap[expression.symbol]
                    if (target != null) {
                        return IrGetValueImpl(expression.startOffset, expression.endOffset, target.type, target.symbol)
                    }
                    return super.visitGetValue(expression)
                }
            },
            null,
        )
    }

    private fun emitReadUnionBody(
        lb: IrBlockBodyBuilder,
        union: AnalyzedUnion,
        readFns: Map<String, IrSimpleFunction>,
        imgVar: IrValueParameter,
        slotOffVar: IrValueParameter,
        shapesVar: IrValueParameter,
        fpsVar: IrValueParameter,
        wireSidVar: IrValueParameter,
    ) {
        val tagVar = lb.irTemporary(callRt2(lb, "readUnionTag", lb.irGet(imgVar), lb.irGet(slotOffVar)), nameHint = "uTag")
        val rowOffVar = lb.irTemporary(callRt2(lb, "readUnionRowOff", lb.irGet(imgVar), lb.irGet(slotOffVar)), nameHint = "uRowOff")
        val varNameVar = lb.irTemporary(
            callRt3(lb, "unionVariantNameById", lb.irGet(shapesVar), lb.irGet(wireSidVar), lb.irGet(tagVar)),
            nameHint = "uVarName",
        )
        val armSidVar = lb.irTemporary(
            callRt3(lb, "unionVariantAuxById", lb.irGet(shapesVar), lb.irGet(wireSidVar), lb.irGet(tagVar)),
            nameHint = "uArmSid",
        )
        val throwFn = runtimeObj.owner.functions.first { it.name.asString() == "throwUnknownUnionVariant" }
        var elseExpr: IrExpression = lb.irCall(throwFn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = lb.irString(union.name)
            arguments[2] = lb.irGet(varNameVar)
        }
        for (arm in union.variantsSorted.asReversed()) {
            val armFn = readFns.getValue(arm.key)
            val callArm = lb.irCall(armFn.symbol).apply {
                arguments[0] = lb.irGet(imgVar)
                arguments[1] = lb.irGet(rowOffVar)
                arguments[2] = lb.irGet(shapesVar)
                arguments[3] = lb.irGet(fpsVar)
                arguments[4] = lb.irGet(armSidVar)
            }
            elseExpr = lb.irIfThenElse(
                union.irType,
                lb.irEquals(lb.irGet(varNameVar), lb.irString(arm.name)),
                callArm,
                elseExpr,
            )
        }
        with(lb) { +irReturn(elseExpr) }
    }

    private fun emitReadValueFast(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        fk: FieldKind,
        byKey: Map<String, AnalyzedNode>,
        readFns: Map<String, IrSimpleFunction>,
        imgVar: IrValueDeclaration,
        shapesVar: IrValueDeclaration,
        fpsVar: IrValueDeclaration,
        slotOffExpr: IrExpression,
    ): IrExpression = when (fk) {
        is FieldKind.Scalar -> {
            val fnName = when (fk.kindCode) {
                KIND_BOOL -> "getBool"
                KIND_I8 -> "getI8"
                KIND_I16 -> "getI16"
                KIND_I32 -> "getI32"
                KIND_I64 -> "getI64"
                KIND_U8 -> "getU8"
                KIND_U16 -> "getU16"
                KIND_U32 -> "getU32"
                KIND_U64 -> "getU64"
                KIND_F32 -> "getF32"
                KIND_F64 -> "getF64"
                else -> error("Unsupported scalar kind ${fk.kindCode}")
            }
            callRt2(lb, fnName, lb.irGet(imgVar), slotOffExpr)
        }
        FieldKind.DurationKind -> callRt1(lb, "nanosToDuration", callRt2(lb, "getI64", lb.irGet(imgVar), slotOffExpr))
        is FieldKind.UuidKind -> {
            val comp = fk.uuidClass.companionObject() ?: error("Uuid has no companion")
            val fromFn = comp.functions.first {
                it.name.asString() == "fromByteArray" && it.parameters.count { p -> p.kind == IrParameterKind.Regular } == 1
            }
            lb.irCall(fromFn.symbol).apply {
                arguments[0] = lb.irGetObject(comp.symbol)
                arguments[1] = callRt2(lb, "getBytes", lb.irGet(imgVar), slotOffExpr)
            }
        }
        FieldKind.Str -> callRt2(lb, "getStr", lb.irGet(imgVar), slotOffExpr)
        FieldKind.Bytes -> callRt2(lb, "getBytes", lb.irGet(imgVar), slotOffExpr)
        FieldKind.AnyStruct -> callRt3(lb, "readEmbeddedStruct", lb.irGet(imgVar), slotOffExpr, lb.irGet(shapesVar))
        is FieldKind.EnumKind -> emitDecodeEnumWireValue(lb, fk, callRt2(lb, "getI32", lb.irGet(imgVar), slotOffExpr))
        is FieldKind.ValueClassKind -> {
            val raw = emitReadValueFast(lb, ownerParent, fk.inner, byKey, readFns, imgVar, shapesVar, fpsVar, slotOffExpr)
            val ctor = fk.valueClass.primaryConstructor!!
            lb.irCallConstructor(ctor.symbol, emptyList()).apply { arguments[0] = raw }
        }
        is FieldKind.NestedStruct -> {
            val sub = byKey.getValue(fk.key) as AnalyzedStruct
            val fn = readFns.getValue(fk.key)
            val targetOff = if (fk.isRef) callRt2(lb, "readRefRowOff", lb.irGet(imgVar), slotOffExpr) else slotOffExpr
            lb.irCall(fn.symbol).apply {
                arguments[0] = lb.irGet(imgVar)
                arguments[1] = targetOff
                arguments[2] = lb.irGet(shapesVar)
                arguments[3] = lb.irGet(fpsVar)
                arguments[4] = lb.irInt(sub.shapeId)
            }
        }
        is FieldKind.UnionKind -> {
            val u = byKey.getValue(fk.key) as AnalyzedUnion
            val fn = readFns.getValue(fk.key)
            lb.irCall(fn.symbol).apply {
                arguments[0] = lb.irGet(imgVar)
                arguments[1] = slotOffExpr
                arguments[2] = lb.irGet(shapesVar)
                arguments[3] = lb.irGet(fpsVar)
                arguments[4] = lb.irInt(u.shapeId)
            }
        }
        is FieldKind.CollectionKind -> {
            val (es, _) = sizeAlignOf(fk.elem, byKey)
            val readFnName = if (fk.isSet) "readSet" else "readList"
            val readFn = runtimeObj.owner.functions.first { it.name.asString() == readFnName }
            val elemLambda = buildLambda2(
                ownerParent,
                byteArrayCls.defaultType,
                pluginContext.irBuiltIns.intType,
                fk.elemType,
            ) { elb, lfn, pImg, pOff ->
                +elb.irReturn(emitReadValueFast(elb, lfn, fk.elem, byKey, readFns, pImg, shapesVar, fpsVar, elb.irGet(pOff)))
            }
            lb.irCall(readFn.symbol).apply {
                typeArguments[0] = fk.elemType
                arguments[0] = lb.irGetObject(runtimeObj)
                arguments[1] = lb.irGet(imgVar)
                arguments[2] = slotOffExpr
                arguments[3] = lb.irInt(es)
                arguments[4] = elemLambda
            }
        }
        is FieldKind.StringMapKind -> {
            val (vs, va) = sizeAlignOf(fk.value, byKey)
            val valOff = alignUp(16, va)
            val entryAlign = maxOf(8, va)
            val entrySize = alignUp(valOff + vs, entryAlign)
            val readMapFn = runtimeObj.owner.functions.first { it.name.asString() == "readStringMap" }
            val valLambda = buildLambda2(
                ownerParent,
                byteArrayCls.defaultType,
                pluginContext.irBuiltIns.intType,
                fk.valType,
            ) { vlb, lfn, pImg, pOff ->
                +vlb.irReturn(emitReadValueFast(vlb, lfn, fk.value, byKey, readFns, pImg, shapesVar, fpsVar, vlb.irGet(pOff)))
            }
            lb.irCall(readMapFn.symbol).apply {
                typeArguments[0] = fk.valType
                arguments[0] = lb.irGetObject(runtimeObj)
                arguments[1] = lb.irGet(imgVar)
                arguments[2] = slotOffExpr
                arguments[3] = lb.irInt(valOff)
                arguments[4] = lb.irInt(entrySize)
                arguments[5] = valLambda
            }
        }
        is FieldKind.GenericMapKind -> {
            val entry = byKey.getValue(fk.entryKey) as AnalyzedMapEntry
            val readMapFn = runtimeObj.owner.functions.first { it.name.asString() == "readGenericMap" }
            val keyLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.keyType) { klb, lfn, pImg, pOff ->
                +klb.irReturn(emitReadValueFast(klb, lfn, fk.keyKind, byKey, readFns, pImg, shapesVar, fpsVar, klb.irGet(pOff)))
            }
            val valLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.valType) { vlb, lfn, pImg, pOff ->
                +vlb.irReturn(emitReadValueFast(vlb, lfn, fk.valKind, byKey, readFns, pImg, shapesVar, fpsVar, vlb.irGet(pOff)))
            }
            lb.irCall(readMapFn.symbol).apply {
                typeArguments[0] = fk.keyType
                typeArguments[1] = fk.valType
                arguments[0] = lb.irGetObject(runtimeObj)
                arguments[1] = lb.irGet(imgVar)
                arguments[2] = slotOffExpr
                arguments[3] = lb.irInt(entry.rowSize)
                arguments[4] = lb.irInt(entry.keyOffset)
                arguments[5] = lb.irInt(entry.valOffset)
                arguments[6] = keyLambda
                arguments[7] = valLambda
            }
        }
    }

    private fun emitReadValueEvolved(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        fk: FieldKind,
        byKey: Map<String, AnalyzedNode>,
        readFns: Map<String, IrSimpleFunction>,
        imgVar: IrValueDeclaration,
        rowOffVar: IrValueDeclaration,
        shapesVar: IrValueDeclaration,
        fpsVar: IrValueDeclaration,
        fdExpr: IrExpression,
    ): IrExpression {
        val fdVar = lb.irTemporary(fdExpr, nameHint = "evFd")
        val slotOffExpr = addIntExpr(lb, lb.irGet(rowOffVar), callRt1(lb, "fieldOffset", lb.irGet(fdVar)))
        val auxExpr = callRt1(lb, "fieldAux", lb.irGet(fdVar))

        return when (fk) {
            is FieldKind.Scalar -> when (fk.kindCode) {
                KIND_I16 -> callRt3(lb, "readWidenedI16", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_I32 -> callRt3(lb, "readWidenedI32", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_I64 -> callRt3(lb, "readWidenedI64", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_U16 -> callRt3(lb, "readWidenedU16", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_U32 -> callRt3(lb, "readWidenedU32", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_U64 -> callRt3(lb, "readWidenedU64", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                KIND_F64 -> callRt3(lb, "readWidenedF64", lb.irGet(imgVar), lb.irGet(rowOffVar), lb.irGet(fdVar))
                else -> emitReadValueFast(lb, ownerParent, fk, byKey, readFns, imgVar, shapesVar, fpsVar, slotOffExpr)
            }
            is FieldKind.NestedStruct -> {
                val fn = readFns.getValue(fk.key)
                val targetOff = if (fk.isRef) callRt2(lb, "readRefRowOff", lb.irGet(imgVar), slotOffExpr) else slotOffExpr
                lb.irCall(fn.symbol).apply {
                    arguments[0] = lb.irGet(imgVar)
                    arguments[1] = targetOff
                    arguments[2] = lb.irGet(shapesVar)
                    arguments[3] = lb.irGet(fpsVar)
                    arguments[4] = auxExpr
                }
            }
            is FieldKind.UnionKind -> {
                val fn = readFns.getValue(fk.key)
                lb.irCall(fn.symbol).apply {
                    arguments[0] = lb.irGet(imgVar)
                    arguments[1] = slotOffExpr
                    arguments[2] = lb.irGet(shapesVar)
                    arguments[3] = lb.irGet(fpsVar)
                    arguments[4] = auxExpr
                }
            }
            is FieldKind.CollectionKind -> {
                val ekCode = callRt1(lb, "fieldElemKindCode", lb.irGet(fdVar))
                val strideExpr = callRt3(lb, "arrayElemStride", lb.irGet(shapesVar), ekCode, auxExpr)
                val readFnName = if (fk.isSet) "readSet" else "readList"
                val readFn = runtimeObj.owner.functions.first { it.name.asString() == readFnName }
                val auxVar = lb.irTemporary(auxExpr, nameHint = "evArrAux")
                val elemLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.elemType) { elb, lfn, pImg, pOff ->
                    val res = emitReadElemEvolved(elb, lfn, fk.elem, byKey, readFns, pImg, shapesVar, fpsVar, elb.irGet(pOff), elb.irGet(auxVar))
                    +elb.irReturn(res)
                }
                lb.irCall(readFn.symbol).apply {
                    typeArguments[0] = fk.elemType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(imgVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = strideExpr
                    arguments[4] = elemLambda
                }
            }
            is FieldKind.StringMapKind -> {
                val ekCode = callRt1(lb, "fieldElemKindCode", lb.irGet(fdVar))
                val auxVar = lb.irTemporary(auxExpr, nameHint = "evMapAux")
                val voExpr = callRt3(lb, "mapValOffset", lb.irGet(shapesVar), ekCode, lb.irGet(auxVar))
                val esExpr = callRt3(lb, "mapEntryStride", lb.irGet(shapesVar), ekCode, lb.irGet(auxVar))
                val readMapFn = runtimeObj.owner.functions.first { it.name.asString() == "readStringMap" }
                val valLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.valType) { vlb, lfn, pImg, pOff ->
                    val res = emitReadElemEvolved(vlb, lfn, fk.value, byKey, readFns, pImg, shapesVar, fpsVar, vlb.irGet(pOff), vlb.irGet(auxVar))
                    +vlb.irReturn(res)
                }
                lb.irCall(readMapFn.symbol).apply {
                    typeArguments[0] = fk.valType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(imgVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = voExpr
                    arguments[4] = esExpr
                    arguments[5] = valLambda
                }
            }
            is FieldKind.ValueClassKind -> {
                val raw = emitReadValueEvolved(lb, ownerParent, fk.inner, byKey, readFns, imgVar, rowOffVar, shapesVar, fpsVar, lb.irGet(fdVar))
                val ctor = fk.valueClass.primaryConstructor!!
                lb.irCallConstructor(ctor.symbol, emptyList()).apply { arguments[0] = raw }
            }
            is FieldKind.GenericMapKind -> {
                val entrySidVar = lb.irTemporary(auxExpr, nameHint = "evGMapSid")
                val rowSizeExpr = callRt2(lb, "shapeRowSize", lb.irGet(shapesVar), lb.irGet(entrySidVar))
                val keyFdVar = lb.irTemporary(
                    callRt3(lb, "shapeField", lb.irGet(shapesVar), lb.irGet(entrySidVar), lb.irString("key")),
                    nameHint = "evGMapKeyFd",
                )
                val valFdVar = lb.irTemporary(
                    callRt3(lb, "shapeField", lb.irGet(shapesVar), lb.irGet(entrySidVar), lb.irString("value")),
                    nameHint = "evGMapValFd",
                )
                val keyAuxVar = lb.irTemporary(callRt1(lb, "fieldAux", lb.irGet(keyFdVar)), nameHint = "evGMapKeyAux")
                val valAuxVar = lb.irTemporary(callRt1(lb, "fieldAux", lb.irGet(valFdVar)), nameHint = "evGMapValAux")
                val readMapFn = runtimeObj.owner.functions.first { it.name.asString() == "readGenericMap" }
                val keyLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.keyType) { klb, lfn, pImg, pOff ->
                    +klb.irReturn(emitReadElemEvolved(klb, lfn, fk.keyKind, byKey, readFns, pImg, shapesVar, fpsVar, klb.irGet(pOff), klb.irGet(keyAuxVar)))
                }
                val valLambda = buildLambda2(ownerParent, byteArrayCls.defaultType, pluginContext.irBuiltIns.intType, fk.valType) { vlb, lfn, pImg, pOff ->
                    +vlb.irReturn(emitReadElemEvolved(vlb, lfn, fk.valKind, byKey, readFns, pImg, shapesVar, fpsVar, vlb.irGet(pOff), vlb.irGet(valAuxVar)))
                }
                lb.irCall(readMapFn.symbol).apply {
                    typeArguments[0] = fk.keyType
                    typeArguments[1] = fk.valType
                    arguments[0] = lb.irGetObject(runtimeObj)
                    arguments[1] = lb.irGet(imgVar)
                    arguments[2] = slotOffExpr
                    arguments[3] = rowSizeExpr
                    arguments[4] = callRt1(lb, "fieldOffset", lb.irGet(keyFdVar))
                    arguments[5] = callRt1(lb, "fieldOffset", lb.irGet(valFdVar))
                    arguments[6] = keyLambda
                    arguments[7] = valLambda
                }
            }
            else -> emitReadValueFast(lb, ownerParent, fk, byKey, readFns, imgVar, shapesVar, fpsVar, slotOffExpr)
        }
    }

    private fun emitReadElemEvolved(
        lb: IrBlockBodyBuilder,
        ownerParent: IrDeclarationParent,
        fk: FieldKind,
        byKey: Map<String, AnalyzedNode>,
        readFns: Map<String, IrSimpleFunction>,
        imgVar: IrValueDeclaration,
        shapesVar: IrValueDeclaration,
        fpsVar: IrValueDeclaration,
        slotOffExpr: IrExpression,
        auxExpr: IrExpression,
    ): IrExpression = when (fk) {
        is FieldKind.NestedStruct -> {
            val fn = readFns.getValue(fk.key)
            val targetOff = if (fk.isRef) callRt2(lb, "readRefRowOff", lb.irGet(imgVar), slotOffExpr) else slotOffExpr
            lb.irCall(fn.symbol).apply {
                arguments[0] = lb.irGet(imgVar)
                arguments[1] = targetOff
                arguments[2] = lb.irGet(shapesVar)
                arguments[3] = lb.irGet(fpsVar)
                arguments[4] = auxExpr
            }
        }
        is FieldKind.UnionKind -> {
            val fn = readFns.getValue(fk.key)
            lb.irCall(fn.symbol).apply {
                arguments[0] = lb.irGet(imgVar)
                arguments[1] = slotOffExpr
                arguments[2] = lb.irGet(shapesVar)
                arguments[3] = lb.irGet(fpsVar)
                arguments[4] = auxExpr
            }
        }
        else -> emitReadValueFast(lb, ownerParent, fk, byKey, readFns, imgVar, shapesVar, fpsVar, slotOffExpr)
    }

    private fun callBb(lb: IrBlockBodyBuilder, name: String, bb: IrExpression, off: IrExpression, v: IrExpression): IrCall {
        val fn = blockBuilderCls.owner.functions.first { it.name.asString() == name }
        return lb.irCall(fn.symbol).apply {
            arguments[0] = bb
            arguments[1] = off
            arguments[2] = v
        }
    }

    private fun callRt1(lb: IrBlockBodyBuilder, name: String, a: IrExpression): IrCall {
        val fn = runtimeObj.owner.functions.first { it.name.asString() == name }
        return lb.irCall(fn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = a
        }
    }

    private fun callRt2(lb: IrBlockBodyBuilder, name: String, a: IrExpression, bArg: IrExpression): IrCall {
        val fn = runtimeObj.owner.functions.first { it.name.asString() == name }
        return lb.irCall(fn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = a
            arguments[2] = bArg
        }
    }

    private fun callRt3(lb: IrBlockBodyBuilder, name: String, a: IrExpression, bArg: IrExpression, c: IrExpression): IrCall {
        val fn = runtimeObj.owner.functions.first { it.name.asString() == name }
        return lb.irCall(fn.symbol).apply {
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = a
            arguments[2] = bArg
            arguments[3] = c
        }
    }

    private fun addInt(lb: IrBlockBodyBuilder, base: IrExpression, delta: Int): IrExpression {
        if (delta == 0) return base
        return addIntExpr(lb, base, lb.irInt(delta))
    }

    private fun addIntExpr(lb: IrBlockBodyBuilder, base: IrExpression, delta: IrExpression): IrExpression {
        return lb.irCall(intPlusInt).apply {
            arguments[0] = base
            arguments[1] = delta
        }
    }

    // ---- Transitive Closure Analysis + Rev 4.1 Layout (Bit-Identical with C++26 & TypeScript) ----

    private fun collectSealedLeaves(cls: IrClass): List<IrClass> {
        val out = ArrayList<IrClass>()
        fun dfs(c: IrClass) {
            for (subSym in c.sealedSubclasses) {
                val sub = subSym.owner
                if (sub.modality == Modality.SEALED) dfs(sub)
                else if (sub.modality != Modality.ABSTRACT && !sub.isInterface) out.add(sub)
            }
        }
        dfs(cls)
        out.sortWith { a, b ->
            val simple = compareUnsignedUtf8(a.name.asString(), b.name.asString())
            if (simple != 0) simple else compareUnsignedUtf8(
                a.fqNameWhenAvailable.toString(),
                b.fqNameWhenAvailable.toString(),
            )
        }
        return out
    }

    private fun canonicalTypeName(type: IrType): String {
        val simple = type as? IrSimpleType ?: return "Struct"
        val cls = simple.classOrNull?.owner ?: return "Struct"
        val fq = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()
        return when (fq) {
            "kotlin.Boolean" -> "Bool"
            "kotlin.Byte" -> "I8"
            "kotlin.Short" -> "I16"
            "kotlin.Int" -> "I32"
            "kotlin.Long", "kotlin.time.Duration" -> "I64"
            "kotlin.UByte" -> "U8"
            "kotlin.UShort" -> "U16"
            "kotlin.UInt" -> "U32"
            "kotlin.ULong" -> "U64"
            "kotlin.Float" -> "F32"
            "kotlin.Double" -> "F64"
            "kotlin.String" -> "Str"
            "kotlin.ByteArray", "kotlin.uuid.Uuid" -> "Bytes"
            StructIds.STRUCT_FQ_NAME.asString() -> "Struct"
            else -> {
                if (cls.modality == Modality.SEALED) {
                    val leaves = collectSealedLeaves(cls)
                    "Union<${leaves.joinToString("|") { it.name.asString() }}>"
                } else {
                    val args = simple.arguments.mapNotNull { it.typeOrNull }
                    if (args.isEmpty()) cls.name.asString()
                    else "${cls.name.asString()}_${args.joinToString("_") { canonicalTypeName(it.makeNotNull()) }}"
                }
            }
        }
    }

    private fun canonicalTypeKey(type: IrType): String {
        val simple = type as? IrSimpleType ?: return canonicalTypeName(type)
        val cls = simple.classOrNull?.owner ?: return canonicalTypeName(type)
        if (cls.modality == Modality.SEALED) {
            return "${cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()}:${canonicalTypeName(type)}"
        }
        val fq = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()
        val args = simple.arguments.mapNotNull { it.typeOrNull }
        return if (args.isEmpty()) fq else "$fq<${args.joinToString(",") { canonicalTypeKey(it.makeNotNull()) }}>"
    }

    private fun substituteType(type: IrType, subst: Map<IrTypeParameterSymbol, IrType>): IrType {
        if (subst.isEmpty() || type !is IrSimpleType) return type
        val tp = type.classifier as? IrTypeParameterSymbol
        if (tp != null) {
            val rep = subst[tp] ?: return type
            return if (type.isMarkedNullable()) rep.makeNullable() else rep
        }
        val sym = type.classifier as? IrClassSymbol ?: return type
        if (type.arguments.isEmpty()) return type
        val mappedArgs = type.arguments.map { proj ->
            val pt = proj.typeOrNull ?: return@map pluginContext.irBuiltIns.anyNType
            substituteType(pt, subst)
        }
        val rebuilt = sym.typeWith(mappedArgs)
        return if (type.isMarkedNullable()) rebuilt.makeNullable() else rebuilt
    }

    private fun analyzeClosure(rootType: IrType): ClosureResult {
        val reserveOrder = ArrayList<AnalyzedNode>()
        val finalizeOrder = ArrayList<AnalyzedNode>()
        val byKey = HashMap<String, AnalyzedNode>()
        val visiting = HashSet<String>()

        fun visitType(rawType: IrType): AnalyzedNode {
            val simple = rawType.makeNotNull() as? IrSimpleType
                ?: error("Expected concrete class type, got $rawType")
            val cls = simple.classOrNull?.owner ?: error("Unresolved type $rawType")
            val key = canonicalTypeKey(simple)
            byKey[key]?.let { return it }

            if (cls.modality == Modality.SEALED) {
                val leaves = collectSealedLeaves(cls)
                require(leaves.isNotEmpty()) { "Sealed Struct '${cls.fqNameWhenAvailable}' has no concrete subclasses" }
                val unionName = "Union<${leaves.joinToString("|") { it.name.asString() }}>"
                val placeholder = AnalyzedUnion(
                    key = key,
                    sealedClass = cls,
                    irType = simple,
                    name = unionName,
                    variantsSorted = emptyList(),
                )
                reserveOrder.add(placeholder)
                placeholder.shapeId = reserveOrder.size
                placeholder.compileIdx = reserveOrder.size - 1
                byKey[key] = placeholder
                visiting.add(key)

                val arms = leaves.map { leaf -> visitType(leaf.defaultType) as AnalyzedStruct }
                val finalUnion = placeholder.copy(variantsSorted = arms)
                finalUnion.shapeId = placeholder.shapeId
                finalUnion.compileIdx = placeholder.compileIdx
                reserveOrder[placeholder.compileIdx] = finalUnion
                byKey[key] = finalUnion
                visiting.remove(key)
                finalizeOrder.add(finalUnion)
                return finalUnion
            }

            val typeArgs = simple.arguments.mapNotNull { it.typeOrNull }
            val subst = HashMap<IrTypeParameterSymbol, IrType>()
            for ((i, tp) in cls.typeParameters.withIndex()) {
                typeArgs.getOrNull(i)?.let { subst[tp.symbol] = it }
            }
            val shapeName = canonicalTypeName(simple)
            val isObj = cls.kind == ClassKind.OBJECT
            val fields = ArrayList<AnalyzedField>()
            val analyzed = AnalyzedStruct(
                key = key,
                irClass = cls,
                irType = simple,
                typeArgs = typeArgs,
                name = shapeName,
                isObject = isObj,
                fieldsInCtorOrder = fields,
            )
            reserveOrder.add(analyzed)
            analyzed.shapeId = reserveOrder.size
            analyzed.compileIdx = reserveOrder.size - 1
            byKey[key] = analyzed
            visiting.add(key)

            if (!isObj) {
                val ctor = cls.primaryConstructor
                    ?: error("Struct class '${cls.fqNameWhenAvailable}' must have a primary constructor")
                val propMap = cls.properties.associateBy { it.name.asString() }
                val regularParams = ctor.parameters.filter { it.kind == IrParameterKind.Regular }
                var optIdx = 0

                for ((idx, param) in regularParams.withIndex()) {
                    val pname = param.name.asString()
                    val prop = propMap[pname]
                        ?: error("Struct '${cls.name}' constructor parameter '$pname' must be a property (val/var)")
                    val resolvedType = substituteType(param.type, subst)
                    val nullable = resolvedType.isMarkedNullable()
                    val fk = resolveFieldKind(
                        nonNullType = resolvedType.makeNotNull(),
                        ownerName = shapeName,
                        fieldName = pname,
                        allowRef = nullable,
                        visiting = visiting,
                        byKey = byKey,
                        reserveOrder = reserveOrder,
                        finalizeOrder = finalizeOrder,
                        visitNested = ::visitType,
                    )
                    val presence = if (nullable) ++optIdx else 0
                    fields.add(
                        AnalyzedField(
                            name = pname,
                            paramIndex = idx,
                            param = param,
                            property = prop,
                            irType = resolvedType,
                            nullable = nullable,
                            fieldKind = fk,
                            presenceBit1Based = presence,
                        ),
                    )
                }
            }

            visiting.remove(key)
            finalizeLayout(analyzed, byKey)
            finalizeOrder.add(analyzed)
            return analyzed
        }

        val root = visitType(rootType)
        return ClosureResult(reserveOrder, finalizeOrder, root, byKey)
    }

    private fun resolveFieldKind(
        nonNullType: IrType,
        ownerName: String,
        fieldName: String,
        allowRef: Boolean,
        visiting: Set<String>,
        byKey: MutableMap<String, AnalyzedNode>,
        reserveOrder: MutableList<AnalyzedNode>,
        finalizeOrder: MutableList<AnalyzedNode>,
        visitNested: (IrType) -> AnalyzedNode,
    ): FieldKind {
        val simple = nonNullType as? IrSimpleType
            ?: error("Unsupported non-simple type '$nonNullType' on $ownerName.$fieldName")
        val cls = simple.classOrNull?.owner
            ?: error("Unresolved type '$nonNullType' on $ownerName.$fieldName")
        val fq = cls.fqNameWhenAvailable?.asString() ?: cls.name.asString()

        return when (fq) {
            "kotlin.Boolean" -> FieldKind.Scalar(KIND_BOOL, 1, 1)
            "kotlin.Byte" -> FieldKind.Scalar(KIND_I8, 1, 1)
            "kotlin.Short" -> FieldKind.Scalar(KIND_I16, 2, 2)
            "kotlin.Int" -> FieldKind.Scalar(KIND_I32, 4, 4)
            "kotlin.Long" -> FieldKind.Scalar(KIND_I64, 8, 8)
            "kotlin.UByte" -> FieldKind.Scalar(KIND_U8, 1, 1)
            "kotlin.UShort" -> FieldKind.Scalar(KIND_U16, 2, 2)
            "kotlin.UInt" -> FieldKind.Scalar(KIND_U32, 4, 4)
            "kotlin.ULong" -> FieldKind.Scalar(KIND_U64, 8, 8)
            "kotlin.Float" -> FieldKind.Scalar(KIND_F32, 4, 4)
            "kotlin.Double" -> FieldKind.Scalar(KIND_F64, 8, 8)
            "kotlin.time.Duration" -> FieldKind.DurationKind
            "kotlin.uuid.Uuid" -> FieldKind.UuidKind(cls)
            "kotlin.String" -> FieldKind.Str
            "kotlin.ByteArray" -> FieldKind.Bytes
            StructIds.STRUCT_FQ_NAME.asString() -> FieldKind.AnyStruct
            "kotlin.collections.List", "kotlin.collections.MutableList",
            "kotlin.collections.Set", "kotlin.collections.MutableSet" -> {
                val elemType = simple.arguments.firstOrNull()?.typeOrNull
                    ?: error("Missing element type argument on $ownerName.$fieldName")
                require(!elemType.isMarkedNullable()) {
                    "Nullable elements inside List/Set are not supported on $ownerName.$fieldName"
                }
                val elemKind = resolveFieldKind(
                    elemType, ownerName, "$fieldName[]", allowRef = true,
                    visiting, byKey, reserveOrder, finalizeOrder, visitNested,
                )
                FieldKind.CollectionKind(fq.endsWith("Set"), elemType, elemKind)
            }
            "kotlin.collections.Map", "kotlin.collections.MutableMap" -> {
                val keyType = simple.arguments.getOrNull(0)?.typeOrNull
                    ?: error("Missing Map key type on $ownerName.$fieldName")
                val valType = simple.arguments.getOrNull(1)?.typeOrNull
                    ?: error("Missing Map value type on $ownerName.$fieldName")
                require(!valType.isMarkedNullable()) {
                    "Nullable Map values are not supported on $ownerName.$fieldName"
                }
                val keyFq = keyType.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                val valKind = resolveFieldKind(
                    valType, ownerName, "$fieldName{}", allowRef = true,
                    visiting, byKey, reserveOrder, finalizeOrder, visitNested,
                )
                if (keyFq == "kotlin.String") {
                    FieldKind.StringMapKind(valType, valKind)
                } else {
                    val keyKind = resolveFieldKind(
                        keyType, ownerName, "$fieldName.key", allowRef = false,
                        visiting, byKey, reserveOrder, finalizeOrder, visitNested,
                    )
                    val entryName = "MapEntry_${canonicalTypeName(keyType.makeNotNull())}_${canonicalTypeName(valType.makeNotNull())}"
                    val entryKey = "__mapentry:$entryName"
                    if (entryKey !in byKey) {
                        val (ks, ka) = sizeAlignOf(keyKind, byKey)
                        val (vs, va) = sizeAlignOf(valKind, byKey)
                        val maxAl = maxOf(ka, va)
                        val entry = AnalyzedMapEntry(
                            key = entryKey,
                            name = entryName,
                            irType = pluginContext.irBuiltIns.anyType,
                            keyKind = keyKind,
                            valKind = valKind,
                        )
                        // Exact same descending-align layout as finalizeLayout (key=idx 0, value=idx 1)
                        val items = listOf(Triple(0, ks, ka), Triple(1, vs, va))
                            .sortedWith(compareByDescending<Triple<Int, Int, Int>> { it.third }.thenBy { it.first })
                        var cur = 0
                        for ((idx, sz, al) in items) {
                            cur = alignUp(cur, al)
                            if (idx == 0) entry.keyOffset = cur else entry.valOffset = cur
                            cur += sz
                        }
                        entry.alignment = maxAl
                        entry.rowSize = alignUp(maxOf(1, cur), maxAl)
                        reserveOrder.add(entry)
                        entry.shapeId = reserveOrder.size
                        entry.compileIdx = reserveOrder.size - 1
                        byKey[entryKey] = entry
                        finalizeOrder.add(entry)
                    }
                    FieldKind.GenericMapKind(keyType, keyKind, valType, valKind, entryKey)
                }
            }
            else -> when {
                cls.isEnumClass -> FieldKind.EnumKind(cls, resolveEnumTags(cls))
                cls.isValue -> {
                    val ctor = cls.primaryConstructor
                        ?: error("Value class '$fq' on $ownerName.$fieldName has no primary constructor")
                    val p = ctor.parameters.first { it.kind == IrParameterKind.Regular }
                    val prop = cls.properties.first { it.name == p.name }
                    val inner = resolveFieldKind(
                        p.type.makeNotNull(), cls.name.asString(), p.name.asString(), allowRef,
                        visiting, byKey, reserveOrder, finalizeOrder, visitNested,
                    )
                    FieldKind.ValueClassKind(cls, prop, inner)
                }
                cls.modality == Modality.SEALED -> {
                    val u = visitNested(simple)
                    FieldKind.UnionKind(u.key)
                }
                cls.kind == ClassKind.OBJECT -> {
                    val n = visitNested(simple)
                    FieldKind.NestedStruct(n.key, isRef = false)
                }
                cls.kind == ClassKind.CLASS && cls.primaryConstructor != null -> {
                    val targetKey = canonicalTypeKey(simple)
                    if (targetKey in visiting) {
                        require(allowRef) {
                            "Direct non-nullable value cycle detected at $ownerName.$fieldName -> ${cls.name}; make the recursive field nullable (T?) or a List<T>."
                        }
                        FieldKind.NestedStruct(targetKey, isRef = true)
                    } else {
                        val n = visitNested(simple)
                        FieldKind.NestedStruct(n.key, isRef = false)
                    }
                }
                else -> error("Unsupported field type '$fq' on $ownerName.$fieldName")
            }
        }
    }

    private fun sizeAlignOf(fk: FieldKind, byKey: Map<String, AnalyzedNode>): Pair<Int, Int> = when (fk) {
        is FieldKind.Scalar -> fk.size to fk.align
        FieldKind.DurationKind -> 8 to 8
        is FieldKind.UuidKind -> 16 to 8
        FieldKind.Str, FieldKind.Bytes, FieldKind.AnyStruct -> 16 to 8
        is FieldKind.EnumKind -> 4 to 4
        is FieldKind.ValueClassKind -> sizeAlignOf(fk.inner, byKey)
        is FieldKind.NestedStruct -> {
            if (fk.isRef) 4 to 4
            else {
                val s = byKey.getValue(fk.key)
                s.rowSize to s.alignment
            }
        }
        is FieldKind.UnionKind -> 8 to 4
        is FieldKind.CollectionKind, is FieldKind.StringMapKind, is FieldKind.GenericMapKind -> 4 to 4
    }

    private fun finalizeLayout(struct: AnalyzedStruct, byKey: Map<String, AnalyzedNode>) {
        data class Item(val field: AnalyzedField, val idx: Int, val size: Int, val align: Int)
        var maxAlign = 1
        var optCount = 0
        val order = struct.fieldsInCtorOrder.mapIndexed { idx, f ->
            val (sz, al) = sizeAlignOf(f.fieldKind, byKey)
            if (al > maxAlign) maxAlign = al
            if (f.presenceBit1Based > 0) optCount++
            Item(f, idx, sz, al)
        }.sortedWith(compareByDescending<Item> { it.align }.thenBy { it.idx })

        var cur = 0
        for (item in order) {
            cur = alignUp(cur, item.align)
            item.field.offset = cur
            cur += item.size
        }
        struct.optionalCount = optCount
        if (optCount > 0) {
            struct.presenceOffset = cur
            cur += (optCount + 7) ushr 3
        } else {
            struct.presenceOffset = 0
        }
        struct.alignment = maxAlign
        struct.rowSize = alignUp(maxOf(1, cur), maxAlign)
    }

    private fun compareUnsignedUtf8(a: String, b: String): Int {
        val ba = a.encodeToByteArray()
        val bb = b.encodeToByteArray()
        val n = minOf(ba.size, bb.size)
        for (i in 0 until n) {
            val d = (ba[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return ba.size - bb.size
    }

    private fun alignUp(v: Int, a: Int): Int = (v + (a - 1)) and (a - 1).inv()

    private fun IrType.makeNotNull(): IrType =
        if (this is IrSimpleType && this.isMarkedNullable()) {
            (this.classifier as? IrClassSymbol)?.let { sym ->
                sym.typeWith(this.arguments.mapNotNull { it.typeOrNull })
            } ?: this
        } else this

    // ---- Clean IR Lambda Builders ----

    private fun buildLambda1(
        ownerParent: IrDeclarationParent,
        t1: IrType,
        ret: IrType,
        bodyBuilder: IrBlockBodyBuilder.(IrBlockBodyBuilder, IrDeclarationParent, IrValueParameter) -> Unit,
    ): IrExpression {
        val fn = pluginContext.irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = Name.identifier("__rstruct_l1_${++lambdaSeq}")
            visibility = DescriptorVisibilities.LOCAL
            returnType = ret
        }.apply {
            parent = ownerParent
            val p1 = addValueParameter("p0", t1)
            body = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                bodyBuilder(this, this@apply, p1)
            }
        }
        val fnType = pluginContext.irBuiltIns.functionN(1).typeWith(t1, ret)
        return IrFunctionExpressionImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fnType, fn, IrStatementOrigin.LAMBDA)
    }

    private fun buildLambda2(
        ownerParent: IrDeclarationParent,
        t1: IrType,
        t2: IrType,
        ret: IrType,
        bodyBuilder: IrBlockBodyBuilder.(IrBlockBodyBuilder, IrDeclarationParent, IrValueParameter, IrValueParameter) -> Unit,
    ): IrExpression {
        val fn = pluginContext.irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = Name.identifier("__rstruct_l2_${++lambdaSeq}")
            visibility = DescriptorVisibilities.LOCAL
            returnType = ret
        }.apply {
            parent = ownerParent
            val p1 = addValueParameter("p0", t1)
            val p2 = addValueParameter("p1", t2)
            body = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                bodyBuilder(this, this@apply, p1, p2)
            }
        }
        val fnType = pluginContext.irBuiltIns.functionN(2).typeWith(t1, t2, ret)
        return IrFunctionExpressionImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fnType, fn, IrStatementOrigin.LAMBDA)
    }

    private fun buildLambda3(
        ownerParent: IrDeclarationParent,
        t1: IrType,
        t2: IrType,
        t3: IrType,
        ret: IrType,
        bodyBuilder: IrBlockBodyBuilder.(IrBlockBodyBuilder, IrDeclarationParent, IrValueParameter, IrValueParameter, IrValueParameter) -> Unit,
    ): IrExpression {
        val fn = pluginContext.irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = Name.identifier("__rstruct_l3_${++lambdaSeq}")
            visibility = DescriptorVisibilities.LOCAL
            returnType = ret
        }.apply {
            parent = ownerParent
            val p1 = addValueParameter("p0", t1)
            val p2 = addValueParameter("p1", t2)
            val p3 = addValueParameter("p2", t3)
            body = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                bodyBuilder(this, this@apply, p1, p2, p3)
            }
        }
        val fnType = pluginContext.irBuiltIns.functionN(3).typeWith(t1, t2, t3, ret)
        return IrFunctionExpressionImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fnType, fn, IrStatementOrigin.LAMBDA)
    }

    private fun buildLambda4(
        ownerParent: IrDeclarationParent,
        t1: IrType,
        t2: IrType,
        t3: IrType,
        t4: IrType,
        ret: IrType,
        bodyBuilder: IrBlockBodyBuilder.(IrBlockBodyBuilder, IrDeclarationParent, IrValueParameter, IrValueParameter, IrValueParameter, IrValueParameter) -> Unit,
    ): IrExpression {
        val fn = pluginContext.irFactory.buildFun {
            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
            name = Name.identifier("__rstruct_l4_${++lambdaSeq}")
            visibility = DescriptorVisibilities.LOCAL
            returnType = ret
        }.apply {
            parent = ownerParent
            val p1 = addValueParameter("p0", t1)
            val p2 = addValueParameter("p1", t2)
            val p3 = addValueParameter("p2", t3)
            val p4 = addValueParameter("p3", t4)
            body = DeclarationIrBuilder(pluginContext, symbol, SYNTHETIC_OFFSET, SYNTHETIC_OFFSET).irBlockBody {
                bodyBuilder(this, this@apply, p1, p2, p3, p4)
            }
        }
        val fnType = pluginContext.irBuiltIns.functionN(4).typeWith(t1, t2, t3, t4, ret)
        return IrFunctionExpressionImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fnType, fn, IrStatementOrigin.LAMBDA)
    }

    private fun resolveEnumTags(enumClass: IrClass): List<Pair<IrEnumEntry, Int>>? {
        val entries = enumClass.declarations.filterIsInstance<IrEnumEntry>()
        val tagged = entries.map { entry ->
            val ann = entry.annotations.firstOrNull { call ->
                call.type.classOrNull?.owner?.fqNameWhenAvailable == StructIds.TAG_FQ_NAME
            }
            val value = (ann?.arguments?.firstOrNull() as? IrConst)?.value as? Int
            entry to value
        }
        if (tagged.all { it.second == null }) return null
        val seen = HashSet<Int>()
        return tagged.map { (entry, tag) ->
            val resolved = requireNotNull(tag) {
                "Enum '${enumClass.name}' entry '${entry.name}' lacks @Tag while sibling entries are tagged"
            }
            require(resolved >= 0) { "Enum '${enumClass.name}' entry '${entry.name}' has negative @Tag($resolved)" }
            require(seen.add(resolved)) { "Enum '${enumClass.name}' has duplicate @Tag($resolved) on '${entry.name}'" }
            entry to resolved
        }
    }

    private fun emitEncodeEnumWireValue(
        lb: IrBlockBodyBuilder,
        fk: FieldKind.EnumKind,
        valueExpr: IrExpression,
    ): IrExpression {
        val ordGetter = fk.enumClass.properties.first { it.name.asString() == "ordinal" }.getter!!.symbol
        val tagged = fk.taggedEntries
        if (tagged.isNullOrEmpty()) {
            return lb.irCall(ordGetter).apply { arguments[0] = valueExpr }
        }
        val enumVar = lb.irTemporary(valueExpr, nameHint = "enumVal")
        var expr: IrExpression = lb.irCall(ordGetter).apply { arguments[0] = lb.irGet(enumVar) }
        for ((entry, tag) in tagged.asReversed()) {
            val entryExpr = IrGetEnumValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fk.enumClass.defaultType, entry.symbol)
            expr = lb.irIfThenElse(
                type = pluginContext.irBuiltIns.intType,
                condition = lb.irEquals(lb.irGet(enumVar), entryExpr),
                thenPart = lb.irInt(tag),
                elsePart = expr,
            )
        }
        return expr
    }

    private fun emitDecodeEnumWireValue(
        lb: IrBlockBodyBuilder,
        fk: FieldKind.EnumKind,
        wireExpr: IrExpression,
    ): IrExpression {
        val tagged = fk.taggedEntries
        if (!tagged.isNullOrEmpty()) {
            val tagVar = lb.irTemporary(wireExpr, nameHint = "enumTag")
            var expr: IrExpression = callRt2(
                lb,
                "throwUnknownUnionTag",
                lb.irString(fk.enumClass.name.asString()),
                lb.irGet(tagVar),
            )
            for ((entry, tag) in tagged.asReversed()) {
                val entryExpr = IrGetEnumValueImpl(SYNTHETIC_OFFSET, SYNTHETIC_OFFSET, fk.enumClass.defaultType, entry.symbol)
                expr = lb.irIfThenElse(
                    type = fk.enumClass.defaultType,
                    condition = lb.irEquals(lb.irGet(tagVar), lb.irInt(tag)),
                    thenPart = entryExpr,
                    elsePart = expr,
                )
            }
            return expr
        }
        val entriesGetter = fk.enumClass.properties.firstOrNull { it.name.asString() == "entries" }?.getter
        if (entriesGetter != null) {
            val helperFn = runtimeObj.owner.functions.first { it.name.asString() == "enumByOrdinalList" }
            return lb.irCall(helperFn.symbol).apply {
                typeArguments[0] = fk.enumClass.defaultType
                arguments[0] = lb.irGetObject(runtimeObj)
                arguments[1] = lb.irCall(entriesGetter.symbol)
                arguments[2] = wireExpr
                arguments[3] = lb.irString(fk.enumClass.name.asString())
            }
        }
        val valuesFn = fk.enumClass.functions.first { it.name.asString() == "values" }
        val helperFn = runtimeObj.owner.functions.first { it.name.asString() == "enumByOrdinalArray" }
        return lb.irCall(helperFn.symbol).apply {
            typeArguments[0] = fk.enumClass.defaultType
            arguments[0] = lb.irGetObject(runtimeObj)
            arguments[1] = lb.irCall(valuesFn.symbol)
            arguments[2] = wireExpr
            arguments[3] = lb.irString(fk.enumClass.name.asString())
        }
    }
}
