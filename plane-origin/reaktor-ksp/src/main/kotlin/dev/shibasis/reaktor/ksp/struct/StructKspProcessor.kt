package dev.shibasis.reaktor.ksp.struct

import com.google.devtools.ksp.buildApiFeatures
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.validate
import dev.shibasis.reaktor.ksp.struct.emit.CSharpStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.CppStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.GpuShaderStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.KotlinStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.PythonStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.StaticHermesStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.SwiftStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.TypeScriptStructEmitter

internal class StructKspProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    override val apiFeatures = buildApiFeatures {
        enableBackingFields = true
        enableContextParameters = true
    }

    private val emitted = HashSet<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val (valid, deferred) = resolver.getAllFiles()
            .flatMap { file -> collectClasses(file.declarations) }
            .filter(StructModelParser::implementsStruct)
            .sortedBy { it.qualifiedName?.asString() }
            .partition { it.validate(apiFeatures = apiFeatures) }
        val declarations = valid.associateBy { requireNotNull(it.qualifiedName).asString() }
        if (emitted.containsAll(declarations.keys)) return deferred
        val parsed = valid.mapNotNull { StructModelParser.parse(it, declarations, logger) }
            .associateBy(ParsedStruct::qualifiedName)
        val ordered = StructModelParser.topoSort(parsed, logger)
        val shapes = computeShapes(ordered)
        val ffm = resolver.getKSNameFromString("dev.shibasis.reaktor.struct.memory.FfmBlockView")
        val emitFfm = resolver.getClassDeclarationByName(ffm) != null
        val collisions = ordered.groupBy { it.simpleName.lowercase() }.values
            .filter { it.size > 1 }.flatten().mapTo(hashSetOf()) { it.simpleName }
        for (struct in ordered) {
            if (!emitted.add(struct.qualifiedName)) continue
            val closure = StructModelParser.collectReachable(struct, parsed)
            emit(struct, shapes.getValue(struct.qualifiedName), closure, collisions, emitFfm)
        }
        return deferred
    }

    private fun computeShapes(ordered: List<ParsedStruct>): Map<String, ComputedShape> {
        val allShapes = ArrayList<ComputedShape>()
        val shapeIdByFq = HashMap<String, Int>()
        val shapeByFq = HashMap<String, ComputedShape>()

        for (ps in ordered) {
            val fields = ps.fields.map { f ->
                val aux = if (f.kind == KspSlotKind.STRUCT && f.nestedStructFqName != null) {
                    shapeIdByFq[f.nestedStructFqName]
                        ?: error("Nested @Struct ${f.nestedStructFqName} was not resolved before ${ps.qualifiedName}")
                } else 0
                LayoutField(
                    name = f.name,
                    kind = f.kind,
                    elemKind = f.elemKind,
                    aux = aux,
                    presence = f.presenceBit1Based,
                )
            }.toMutableList()

            val shape = ComputedShape(name = ps.simpleName, fields = fields, gpuAlign = ps.gpuAlign)
            StructLayoutCalculator.finalizeLayout(shape, allShapes)
            allShapes.add(shape)
            val sid = allShapes.size
            shape.fingerprint = StructLayoutCalculator.computeFingerprint(allShapes, sid)
            shapeIdByFq[ps.qualifiedName] = sid
            shapeByFq[ps.qualifiedName] = shape
        }

        return shapeByFq
    }

    private fun emit(
        ps: ParsedStruct,
        shape: ComputedShape,
        closure: List<ParsedStruct>,
        collisions: Set<String>,
        emitFfm: Boolean,
    ) {
        KotlinStructEmitter.emit(codeGenerator, ps, shape, closure, emitFfm)
        if ("CPP23" in ps.targets) CppStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if ("SWIFT" in ps.targets) SwiftStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if ("TS" in ps.targets) TypeScriptStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if ("STATIC_HERMES" in ps.targets) StaticHermesStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if ("CSHARP" in ps.targets) CSharpStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if ("PYTHON" in ps.targets) PythonStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
        if (ps.gpuAlign > 0) GpuShaderStructEmitter.emit(codeGenerator, ps, shape, closure, collisions)
    }

    private fun collectClasses(decls: Sequence<KSDeclaration>): Sequence<KSClassDeclaration> =
        decls.filterIsInstance<KSClassDeclaration>().flatMap { cls ->
            sequenceOf(cls) + collectClasses(cls.declarations)
        }
}
