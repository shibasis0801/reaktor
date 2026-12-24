package dev.shibasis.reaktor.ksp.struct

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter

internal const val STRUCT_INTERFACE_FQ = "dev.shibasis.reaktor.struct.Struct"
internal const val INTERNED_STRUCT_INTERFACE_FQ = "dev.shibasis.reaktor.struct.InternedStruct"
internal const val TILED_STRUCT_INTERFACE_FQ = "dev.shibasis.reaktor.struct.TiledStruct"
internal const val GPU_LAYOUT_ANNOTATION_FQ = "dev.shibasis.reaktor.struct.GpuLayout"

internal data class ParsedField(
    val name: String,
    val kotlinTypeStr: String,
    val nonNullKotlinTypeStr: String,
    val isMutable: Boolean,
    val isNullable: Boolean,
    val kind: KspSlotKind,
    val elemKind: KspSlotKind = KspSlotKind.NONE,
    val nestedStructFqName: String? = null,
    val presenceBit1Based: Int = 0,
)

internal data class ParsedStruct(
    val decl: KSClassDeclaration,
    val packageName: String,
    val simpleName: String,
    val qualifiedName: String,
    val internStrings: Boolean,
    val targets: Set<String>,
    val fields: List<ParsedField>,
    val hasMutableFields: Boolean,
    val gpuAlign: Int = 0,
    val gpuPacking: String = "STD140",
)

internal object StructModelParser {
    private val ALL_TARGETS = setOf("KMM", "CPP23", "SWIFT", "TS", "STATIC_HERMES", "PYTHON", "CSHARP", "GLSL", "WGSL")
    private val VALID_GPU_ALIGNS = setOf(16, 64, 256)

    fun implementsStruct(decl: KSClassDeclaration): Boolean {
        val fq = decl.qualifiedName?.asString() ?: return false
        if (fq == STRUCT_INTERFACE_FQ ||
            fq == INTERNED_STRUCT_INTERFACE_FQ ||
            fq == TILED_STRUCT_INTERFACE_FQ ||
            fq == "dev.shibasis.reaktor.struct.dynamic.StructBlock"
        ) return false
        if (decl.classKind != com.google.devtools.ksp.symbol.ClassKind.CLASS) return false
        if (com.google.devtools.ksp.symbol.Modifier.ABSTRACT in decl.modifiers ||
            com.google.devtools.ksp.symbol.Modifier.SEALED in decl.modifiers
        ) return false
        return hasSuperInterface(decl, STRUCT_INTERFACE_FQ, HashSet())
    }

    private fun hasSuperInterface(decl: KSClassDeclaration, targetFq: String, seen: MutableSet<String>): Boolean {
        for (st in decl.superTypes) {
            val resolved = st.resolve().declaration as? KSClassDeclaration ?: continue
            val fq = resolved.qualifiedName?.asString() ?: continue
            if (fq == targetFq) return true
            if (seen.add(fq) && hasSuperInterface(resolved, targetFq, seen)) return true
        }
        return false
    }

    fun parse(
        decl: KSClassDeclaration,
        knownStructs: Map<String, KSClassDeclaration>,
        logger: KSPLogger,
    ): ParsedStruct? {
        val ctor = decl.primaryConstructor
        if (ctor == null) {
            logger.error("Struct class ${decl.simpleName.asString()} must have a primary constructor", decl)
            return null
        }

        val internStrings = hasSuperInterface(decl, INTERNED_STRUCT_INTERFACE_FQ, HashSet())
        val targets = ALL_TARGETS
        var gpuAlign = 0
        var gpuPacking = "STD140"
        val gpuAnn = decl.annotations.firstOrNull { ann ->
            ann.annotationType.resolve().declaration.qualifiedName?.asString() == GPU_LAYOUT_ANNOTATION_FQ
        }
        if (gpuAnn != null) {
            val alignArg = gpuAnn.arguments.firstOrNull { it.name?.asString() == "align" }?.value as? Int ?: 16
            if (alignArg !in VALID_GPU_ALIGNS) {
                logger.error("@GpuLayout align must be 16, 64, or 256 (got $alignArg)", decl)
                return null
            }
            gpuAlign = alignArg
            val packVal = gpuAnn.arguments.firstOrNull { it.name?.asString() == "packing" }?.value
            gpuPacking = packVal?.toString()?.substringAfterLast('.') ?: "STD140"
        }

        val propMap: Map<String, KSPropertyDeclaration> = decl.getAllProperties()
            .associateBy { it.simpleName.asString() }

        var optIdx = 0
        val fields = ArrayList<ParsedField>()
        var anyMutable = false

        for (param: KSValueParameter in ctor.parameters) {
            val pname = param.name?.asString() ?: continue
            if (!param.isVal && !param.isVar) {
                logger.error("Struct parameter '$pname' must be declared as val or var", param)
                return null
            }
            val prop = propMap[pname]
            val isMutable = prop?.isMutable ?: param.isVar
            if (isMutable) anyMutable = true

            val ksType: KSType = param.type.resolve()
            val nullable = ksType.isMarkedNullable
            val nonNullFq = ksType.declaration.qualifiedName?.asString()
                ?: ksType.declaration.simpleName.asString()

            val (kind, nestedFq) = when (nonNullFq) {
                "kotlin.Boolean" -> KspSlotKind.BOOL to null
                "kotlin.Byte" -> KspSlotKind.I8 to null
                "kotlin.Short" -> KspSlotKind.I16 to null
                "kotlin.Int" -> KspSlotKind.I32 to null
                "kotlin.Long" -> KspSlotKind.I64 to null
                "kotlin.Float" -> KspSlotKind.F32 to null
                "kotlin.Double" -> KspSlotKind.F64 to null
                "kotlin.String" -> KspSlotKind.STR to null
                "kotlin.ByteArray" -> KspSlotKind.BYTES to null
                else -> {
                    if (nonNullFq in knownStructs) {
                        KspSlotKind.STRUCT to nonNullFq
                    } else {
                        // Types beyond legacy KSP's subset (List/Map/enum/transitive closures) are handled by reaktor-compiler-plugin (K2 IR).
                        return null
                    }
                }
            }

            val presenceBit = if (nullable) ++optIdx else 0
            val simpleKtType = nestedFq ?: ksType.declaration.simpleName.asString()
            fields.add(
                ParsedField(
                    name = pname,
                    kotlinTypeStr = if (nullable) "$simpleKtType?" else simpleKtType,
                    nonNullKotlinTypeStr = simpleKtType,
                    isMutable = isMutable,
                    isNullable = nullable,
                    kind = kind,
                    nestedStructFqName = nestedFq,
                    presenceBit1Based = presenceBit,
                ),
            )
        }

        return ParsedStruct(
            decl = decl,
            packageName = decl.packageName.asString(),
            simpleName = decl.simpleName.asString(),
            qualifiedName = decl.qualifiedName?.asString() ?: decl.simpleName.asString(),
            internStrings = internStrings,
            targets = targets,
            fields = fields,
            hasMutableFields = anyMutable,
            gpuAlign = gpuAlign,
            gpuPacking = gpuPacking,
        )
    }

    /** Recursive references require the IR codec. Only fixed-size, acyclic closures have KSP views. */
    fun topoSort(parsed: Map<String, ParsedStruct>, logger: KSPLogger): List<ParsedStruct> {
        val result = mutableListOf<ParsedStruct>()
        val visiting = linkedMapOf<String, Boolean>()
        val complete = mutableMapOf<String, Boolean>()
        fun visit(name: String, nullable: Boolean): Boolean {
            complete[name]?.let { return it }
            val struct = parsed[name] ?: return false
            if (name in visiting) {
                val cycle = visiting.keys.dropWhile { it != name }
                val indirect = nullable || cycle.drop(1).any { visiting[it] == true }
                if (!indirect) {
                    val path = (cycle + name).joinToString(" -> ")
                    logger.error("Non-nullable Struct cycle: $path. Use a nullable reference.", struct.decl)
                }
                return false
            }
            visiting[name] = nullable
            val supported = struct.fields.all { field ->
                field.nestedStructFqName?.let { visit(it, field.isNullable) } ?: true
            }
            visiting.remove(name)
            complete[name] = supported
            if (supported) result.add(struct)
            return supported
        }
        parsed.keys.sorted().forEach { visit(it, false) }
        return result
    }

    fun collectReachable(ps: ParsedStruct, parsed: Map<String, ParsedStruct>): List<ParsedStruct> {
        val out = ArrayList<ParsedStruct>()
        val seen = HashSet<String>()
        fun visit(cur: ParsedStruct) {
            if (!seen.add(cur.qualifiedName)) return
            for (f in cur.fields) {
                f.nestedStructFqName?.let { parsed[it] }?.let(::visit)
            }
            out.add(cur)
        }
        visit(ps)
        return out
    }
}
