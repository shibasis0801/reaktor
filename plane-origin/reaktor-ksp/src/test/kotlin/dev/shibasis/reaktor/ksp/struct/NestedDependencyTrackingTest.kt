package dev.shibasis.reaktor.ksp.struct

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import dev.shibasis.reaktor.ksp.struct.emit.CSharpStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.CppStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.KotlinStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.PythonStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.StaticHermesStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.SwiftStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.TypeScriptStructEmitter
import dev.shibasis.reaktor.ksp.struct.emit.collectReachableFiles
import dev.shibasis.reaktor.ksp.struct.emit.dependenciesFor
import dev.shibasis.reaktor.ksp.struct.emit.kotlinGeneratedFileName
import dev.shibasis.reaktor.ksp.struct.emit.polyglotFileKey
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class NestedDependencyTrackingTest {

    private data class EmittedFile(
        val path: String,
        val dependencies: Dependencies,
        val stream: ByteArrayOutputStream,
    )

    @Test
    fun collectReachableFilesTracksTransitiveNestedStructFilesAcrossAllEmitters() {
        val leafFile = fakeFile("/src/Leaf.kt", "Leaf.kt")
        val middleFile = fakeFile("/src/Middle.kt", "Middle.kt")
        val rootFile = fakeFile("/src/Root.kt", "Root.kt")

        val leaf = parsedStruct("demo.leaf", "Leaf", leafFile, listOf(scalarField("code", KspSlotKind.I32)))
        val middle = parsedStruct("demo.mid", "Middle", middleFile, listOf(nestedField("leaf", leaf)))
        val root = parsedStruct("demo.root", "Root", rootFile, listOf(nestedField("middle", middle)))
        val byFq = mapOf(leaf.qualifiedName to leaf, middle.qualifiedName to middle, root.qualifiedName to root)

        val reachable = StructModelParser.collectReachable(root, byFq)
        val files = collectReachableFiles(root, reachable)
        assertEquals(listOf("/src/Leaf.kt", "/src/Middle.kt", "/src/Root.kt"), files.map { it.filePath })

        val deps = dependenciesFor(root, reachable)
        assertTrue(deps.aggregating)
        assertEquals(setOf(leafFile, middleFile, rootFile), deps.originatingFiles.toSet())

        val leafDeps = dependenciesFor(leaf, listOf(leaf))
        assertFalse(leafDeps.aggregating)
        assertEquals(setOf(leafFile), leafDeps.originatingFiles.toSet())

        val (generator, emitted) = recordingCodeGenerator()
        val shapes = computeShapes(listOf(leaf, middle, root))
        val rootShape = shapes.getValue(root.qualifiedName)

        KotlinStructEmitter.emit(generator, root, rootShape, reachable)
        CppStructEmitter.emit(generator, root, rootShape, reachable)
        TypeScriptStructEmitter.emit(generator, root, rootShape, reachable)
        StaticHermesStructEmitter.emit(generator, root, rootShape, reachable)
        CSharpStructEmitter.emit(generator, root, rootShape, reachable)
        PythonStructEmitter.emit(generator, root, rootShape, reachable)

        SwiftStructEmitter.emit(generator, root, rootShape, reachable)
        assertEquals(8, emitted.size)
        for (artifact in emitted) {
            assertTrue(artifact.dependencies.aggregating, "${artifact.path} must aggregate cross-file nested deps")
            assertEquals(
                setOf(leafFile, middleFile, rootFile),
                artifact.dependencies.originatingFiles.toSet(),
                "${artifact.path} missed a reachable nested KSFile",
            )
        }
    }

    @Test
    fun collidingAndNestedStructsEmitDeterministicQualifiedFileKeys() {
        val alphaFile = fakeFile("/src/alpha/Item.kt", "Item.kt")
        val betaFile = fakeFile("/src/beta/Item.kt", "Item.kt")
        val nestedFile = fakeFile("/src/gamma/Outer.kt", "Outer.kt")

        val alpha = parsedStruct("demo.alpha", "Item", alphaFile, listOf(scalarField("id", KspSlotKind.I64)))
        val beta = parsedStruct("demo.beta", "Item", betaFile, listOf(scalarField("id", KspSlotKind.I64)))
        val nested = parsedStruct(
            pkg = "demo.gamma",
            simpleName = "Entry",
            file = nestedFile,
            fields = listOf(scalarField("id", KspSlotKind.I32)),
            qualifiedOverride = "demo.gamma.Outer.Entry",
        )
        val colliding = setOf("Item")

        assertEquals("demo_alpha_Item", polyglotFileKey(alpha, colliding))
        assertEquals("demo_beta_Item", polyglotFileKey(beta, colliding))
        assertEquals("demo_gamma_Outer_Entry", polyglotFileKey(nested, colliding))
        assertEquals("Outer_EntryStruct", kotlinGeneratedFileName(nested))
        assertNotEquals(polyglotFileKey(alpha, colliding), polyglotFileKey(beta, colliding))

        val (generator, emitted) = recordingCodeGenerator()
        val shapes = computeShapes(listOf(alpha, beta, nested))
        for (ps in listOf(alpha, beta, nested)) {
            val shape = shapes.getValue(ps.qualifiedName)
            KotlinStructEmitter.emit(generator, ps, shape, listOf(ps))
            CppStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
            TypeScriptStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
            StaticHermesStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
            CSharpStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
            PythonStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
            SwiftStructEmitter.emit(generator, ps, shape, listOf(ps), colliding)
        }

        val paths = emitted.map { it.path }
        assertEquals(paths.size, paths.distinct().size, "All generated file paths must be unique: $paths")
        val nestedKotlin = emitted.first { it.path.endsWith("Outer_EntryStruct.kt") }.stream.toString(Charsets.UTF_8)
        assertTrue("object Outer_EntrySchema" in nestedKotlin)
        assertTrue("value: Outer.Entry" in nestedKotlin)
    }

    private fun computeShapes(ordered: List<ParsedStruct>): Map<String, ComputedShape> {
        val allShapes = ArrayList<ComputedShape>()
        val shapeIdByFq = HashMap<String, Int>()
        val shapeByFq = HashMap<String, ComputedShape>()
        for (ps in ordered) {
            val fields = ps.fields.map { f ->
                val aux = f.nestedStructFqName?.let(shapeIdByFq::get) ?: 0
                LayoutField(
                    name = f.name,
                    kind = f.kind,
                    elemKind = f.elemKind,
                    aux = aux,
                    presence = f.presenceBit1Based,
                )
            }.toMutableList()
            val shape = ComputedShape(ps.simpleName, fields = fields)
            StructLayoutCalculator.finalizeLayout(shape, allShapes)
            allShapes.add(shape)
            val sid = allShapes.size
            shape.fingerprint = StructLayoutCalculator.computeFingerprint(allShapes, sid)
            shapeIdByFq[ps.qualifiedName] = sid
            shapeByFq[ps.qualifiedName] = shape
        }
        return shapeByFq
    }

    private fun parsedStruct(
        pkg: String,
        simpleName: String,
        file: KSFile,
        fields: List<ParsedField>,
        qualifiedOverride: String? = null,
    ): ParsedStruct = ParsedStruct(
        decl = fakeClass(file),
        packageName = pkg,
        simpleName = simpleName,
        qualifiedName = qualifiedOverride ?: "$pkg.$simpleName",
        internStrings = false,
        targets = setOf("KMM", "CPP23", "TS", "STATIC_HERMES", "PYTHON", "CSHARP"),
        fields = fields,
        hasMutableFields = false,
    )

    private fun scalarField(name: String, kind: KspSlotKind): ParsedField {
        val kt = if (kind == KspSlotKind.I64) "Long" else "Int"
        return ParsedField(name, kt, kt, isMutable = false, isNullable = false, kind = kind)
    }

    private fun nestedField(name: String, nested: ParsedStruct): ParsedField = ParsedField(
        name = name,
        kotlinTypeStr = nested.simpleName,
        nonNullKotlinTypeStr = nested.simpleName,
        isMutable = false,
        isNullable = false,
        kind = KspSlotKind.STRUCT,
        nestedStructFqName = nested.qualifiedName,
    )

    private fun fakeFile(path: String, name: String): KSFile = Proxy.newProxyInstance(
        KSFile::class.java.classLoader,
        arrayOf(KSFile::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getFilePath" -> path
            "getFileName" -> name
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> path.hashCode()
            "toString" -> "KSFile($path)"
            else -> error("Unexpected KSFile.${method.name}")
        }
    } as KSFile

    private fun fakeClass(file: KSFile): KSClassDeclaration = Proxy.newProxyInstance(
        KSClassDeclaration::class.java.classLoader,
        arrayOf(KSClassDeclaration::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getContainingFile" -> file
            "toString" -> "KSClassDeclaration(${file.fileName})"
            else -> error("Unexpected KSClassDeclaration.${method.name}")
        }
    } as KSClassDeclaration

    private fun recordingCodeGenerator(): Pair<CodeGenerator, MutableList<EmittedFile>> {
        val emitted = ArrayList<EmittedFile>()
        val generator = Proxy.newProxyInstance(
            CodeGenerator::class.java.classLoader,
            arrayOf(CodeGenerator::class.java),
        ) { _, method, args ->
            when (method.name) {
                "createNewFile" -> {
                    val deps = args[0] as Dependencies
                    val pkg = args[1] as String
                    val name = args[2] as String
                    val ext = if (args.size >= 4) args[3] as String else "kt"
                    val stream = ByteArrayOutputStream()
                    val relPath = if (pkg.isEmpty()) "$name.$ext" else "${pkg.replace('.', '/')}/$name.$ext"
                    emitted.add(EmittedFile(relPath, deps, stream))
                    stream as OutputStream
                }

                "createNewFileByPath" -> {
                    val deps = args[0] as Dependencies
                    val path = args[1] as String
                    val ext = args[2] as String
                    val stream = ByteArrayOutputStream()
                    emitted.add(EmittedFile("$path.$ext", deps, stream))
                    stream as OutputStream
                }

                else -> error("Unexpected CodeGenerator.${method.name}")
            }
        } as CodeGenerator
        return generator to emitted
    }
}
