package dev.shibasis.reaktor.compiler.plugin

import dev.shibasis.reaktor.compiler.plugin.checkers.OperationEffectChecker
import dev.shibasis.reaktor.compiler.plugin.struct.StructIds
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReaktorCompilerPluginTest {
    private data class CompileOutcome(
        val exitCode: ExitCode,
        val errors: List<String>,
        val warnings: List<String>,
    )

    @Test
    fun registrarDeclaresStablePluginIdAndK2Support() {
        val registrar = ReaktorCompilerPluginRegistrar()
        assertEquals("dev.shibasis.reaktor.compiler.plugin", registrar.pluginId)
        assertTrue(registrar.supportsK2)
    }

    @Test
    fun versionGuardAdmitsK2WindowAndRejectsUnsupportedCompilers() {
        assertIs<VersionCheckResult.Supported>(VersionGuard.check("2.5.0"))
        assertIs<VersionCheckResult.Supported>(VersionGuard.check("2.4.21-RC"))
        assertIs<VersionCheckResult.Supported>(VersionGuard.check())
        assertIs<VersionCheckResult.Unsupported>(VersionGuard.check("1.9.25"))
        assertIs<VersionCheckResult.Unsupported>(VersionGuard.check("3.0.0"))
        assertIs<VersionCheckResult.Unsupported>(VersionGuard.check("not-a-version"))
    }

    @Test
    fun structIdsAndOperationMatrixStayAlignedWithRuntimeContracts() {
        assertEquals("dev.shibasis.reaktor.struct.Struct", StructIds.STRUCT_FQ_NAME.asString())
        assertEquals("dev.shibasis.reaktor.struct.Tag", StructIds.TAG_FQ_NAME.asString())
        assertEquals(
            "dev.shibasis.reaktor.service.contract.BinaryCodec",
            StructIds.BINARY_CODEC_CLASS_ID.asFqNameString(),
        )
        assertTrue(OperationEffectChecker.exposureAdmits("Read", "ReadOnly"))
        assertFalse(OperationEffectChecker.exposureAdmits("Read", "SourceWrite"))
        assertFalse(OperationEffectChecker.exposureAdmits("Act", "Destructive"))
        assertTrue(OperationEffectChecker.exposureAdmits("Confirm", "Destructive"))
        assertTrue(OperationEffectChecker.isValidRouteTemplate("/orders/{id}/items/{itemId}"))
        assertFalse(OperationEffectChecker.isValidRouteTemplate("orders/{id}"))
        assertFalse(OperationEffectChecker.isValidRouteTemplate("/orders/{id}/{id}"))
    }

    @Test
    fun structShapeCheckerReportsMissingCtorAndNonPropertyParam() {
        val badCtor = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            class NoPrimary : Struct {
                constructor(x: Int)
            }
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, badCtor.exitCode)
        assertTrue(badCtor.errors.any { "must declare a primary constructor" in it }, "Errors: ${badCtor.errors}")

        val badParam = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            class NonProp(raw: Int) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, badParam.exitCode)
        assertTrue(badParam.errors.any { "must be declared as val or var" in it }, "Errors: ${badParam.errors}")
    }

    @Test
    fun structShapeCheckerValidatesEnumTags() {
        val dupTag = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            import dev.shibasis.reaktor.struct.Tag
            enum class DupEnum { @Tag(7) A, @Tag(7) B }
            data class UsesDup(val state: DupEnum) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, dupTag.exitCode)
        assertTrue(dupTag.errors.any { "duplicate @Tag(7)" in it }, "Errors: ${dupTag.errors}")

        val incompleteTag = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            import dev.shibasis.reaktor.struct.Tag
            enum class PartialEnum { @Tag(1) A, B }
            data class UsesPartial(val state: PartialEnum) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, incompleteTag.exitCode)
        assertTrue(incompleteTag.errors.any { "must declare @Tag(n)" in it }, "Errors: ${incompleteTag.errors}")

        val missingTagWarning = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            enum class UntaggedEnum { A, B }
            data class UsesUntagged(val state: UntaggedEnum) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.OK, missingTagWarning.exitCode)
        assertTrue(
            missingTagWarning.warnings.any { "lacks explicit @Tag(n)" in it },
            "Warnings: ${missingTagWarning.warnings}",
        )
    }

    @Test
    fun structShapeCheckerAdmitsValidTaggedEnumWithoutWarnings() {
        val validTagged = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.struct.Struct
            import dev.shibasis.reaktor.struct.Tag
            enum class StableEnum { @Tag(42) A, @Tag(7) B }
            data class UsesStable(val state: StableEnum) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.OK, validTagged.exitCode, "Errors: ${validTagged.errors}")
        assertTrue(validTagged.warnings.none { "@Tag" in it }, "Warnings: ${validTagged.warnings}")
    }

    @Test
    fun portReadInInitCheckerRejectsDirectInitReadAndAllowsDeferredReads() {
        val badInit = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.portgraph.port.ConsumerPort
            import dev.shibasis.reaktor.portgraph.port.PortCapability
            class BrokenNode(val clock: ConsumerPort<String>) : PortCapability {
                init {
                    clock()
                }
            }
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, badInit.exitCode)
        assertTrue(badInit.errors.any { "cannot be read or invoked inside init" in it }, "Errors: ${badInit.errors}")

        val safeDeferred = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.portgraph.port.ConsumerPort
            import dev.shibasis.reaktor.portgraph.port.PortCapability
            class SafeNode(val clock: ConsumerPort<String>) : PortCapability {
                val callback: () -> String = { clock() }
                val deferred by lazy { clock() }
                fun readNow(): String = clock()
            }
            """.trimIndent(),
        )
        assertEquals(ExitCode.OK, safeDeferred.exitCode, "Errors: ${safeDeferred.errors}")
    }

    @Test
    fun operationEffectCheckerRejectsIncompatibleMcpExposureAndBadRoutes() {
        val badMcp = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.service.contract.Effect
            import dev.shibasis.reaktor.service.contract.McpExposure
            import dev.shibasis.reaktor.service.contract.Service
            import dev.shibasis.reaktor.service.contract.mcp
            class BadService : Service("demo") {
                val drop = post("/drop", effect = Effect.Destructive) mcp McpExposure.Act
                val write = post("/write", effect = Effect.SourceWrite) mcp McpExposure.Read
                val badPath = get("missing-slash", effect = Effect.ReadOnly) mcp McpExposure.Read
            }
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, badMcp.exitCode)
        assertTrue(
            badMcp.errors.any { "McpExposure.Act does not admit Effect.Destructive" in it },
            "Errors: ${badMcp.errors}",
        )
        assertTrue(
            badMcp.errors.any { "McpExposure.Read does not admit Effect.SourceWrite" in it },
            "Errors: ${badMcp.errors}",
        )
        assertTrue(
            badMcp.errors.any { "Invalid Service route path 'missing-slash'" in it },
            "Errors: ${badMcp.errors}",
        )

        val validService = compileWithPlugin(
            """
            package demo
            import dev.shibasis.reaktor.service.contract.Effect
            import dev.shibasis.reaktor.service.contract.McpExposure
            import dev.shibasis.reaktor.service.contract.Service
            import dev.shibasis.reaktor.service.contract.mcp
            class GoodService : Service("demo") {
                val status = get("/status/{id}", effect = Effect.ReadOnly) mcp McpExposure.Read
                val drop = post("/drop", effect = Effect.Destructive) mcp McpExposure.Confirm
            }
            """.trimIndent(),
        )
        assertEquals(ExitCode.OK, validService.exitCode, "Errors: ${validService.errors}")
    }

    @Test
    fun distinguishesEagerReadsAndEmbeddedCyclesFromDeferredReferences() {
        val eager = compileWithPlugin(
            diagnosticHeader + """
                class Eager(val port: ConsumerPort<Int>) : PortCapability {
                    val value = run { port() }
                }
                data class Parent(val child: Child) : Struct
                data class Child(val parent: Parent) : Struct
            """.trimIndent(),
        )
        assertEquals(ExitCode.COMPILATION_ERROR, eager.exitCode)
        assertTrue(eager.errors.any { "inside init" in it }, eager.errors.toString())
        assertTrue(eager.errors.any { "Non-nullable Struct cycle" in it }, eager.errors.toString())

        val tree = compileWithPlugin(
            diagnosticHeader + "data class Node(val parent: Node?, val children: List<Node>) : Struct",
        )
        assertEquals(ExitCode.OK, tree.exitCode, tree.errors.toString())
    }

    @Test
    fun twelveNegativeFixturesReportTheOffendingSourceLine() {
        val cases = negativeFixtures
        val header = diagnosticHeader
        val result = compileWithPlugin(header + cases.joinToString("\n") { it.first })
        assertEquals(ExitCode.COMPILATION_ERROR, result.exitCode, result.errors.toString())
        cases.forEachIndexed { index, (_, message) ->
            val line = header.count { it == '\n' } + index + 1
            assertTrue(result.errors.any { it.startsWith("Sample.kt:$line:") && message in it }, result.errors.toString())
        }
    }

    private fun compileWithPlugin(userSource: String): CompileOutcome {
        val workRoot = Files.createTempDirectory("reaktor-plugin-k2-")
        val workDir = workRoot.toFile()
        try {
            val pluginJar = buildPluginJar(workDir)
            val stubFiles = writeStubFiles(workDir)
            val userFile = File(workDir, "Sample.kt").apply { writeText(userSource) }
            val outDir = File(workDir, "classes").apply { mkdirs() }
            val errors = ArrayList<String>()
            val warnings = ArrayList<String>()
            val collector = collectingMessageCollector(errors, warnings)
            val args = K2JVMCompilerArguments().apply {
                freeArgs = stubFiles.map { it.absolutePath } + userFile.absolutePath
                destination = outDir.absolutePath
                classpath = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).path
                pluginClasspaths = arrayOf(pluginJar.absolutePath)
                noStdlib = true
                noReflect = true
                jvmTarget = "21"
            }
            val exitCode = K2JVMCompiler().exec(collector, Services.EMPTY, args)
            return CompileOutcome(exitCode, errors, warnings)
        } finally {
            deleteTree(workRoot)
        }
    }

    private fun deleteTree(root: Path) {
        if (Files.exists(root)) {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private fun collectingMessageCollector(
        errors: MutableList<String>,
        warnings: MutableList<String>,
    ): MessageCollector = object : MessageCollector {
        override fun clear() = Unit
        override fun hasErrors(): Boolean = errors.isNotEmpty()
        override fun report(
            severity: CompilerMessageSeverity,
            message: String,
            location: CompilerMessageSourceLocation?,
        ) {
            when (severity) {
                CompilerMessageSeverity.ERROR, CompilerMessageSeverity.EXCEPTION -> {
                    val prefix = location?.let { "${File(it.path).name}:${it.line}:${it.column}: " }.orEmpty()
                    errors.add(prefix + message)
                }
                CompilerMessageSeverity.WARNING, CompilerMessageSeverity.STRONG_WARNING -> warnings.add(message)
                else -> Unit
            }
        }
    }

    private fun buildPluginJar(workDir: File): File {
        val jarFile = File(workDir, "reaktor-plugin.jar")
        val codeSource = ReaktorCompilerPluginRegistrar::class.java.protectionDomain.codeSource
        val classLocation = File(codeSource.location.toURI())
        val serviceResource = ReaktorCompilerPluginRegistrar::class.java.classLoader
            .getResource("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar")
        val roots = linkedSetOf(classLocation)
        if (serviceResource != null && serviceResource.protocol == "file") {
            val svcFile = File(serviceResource.toURI())
            roots.add(svcFile.parentFile.parentFile.parentFile)
        }
        JarOutputStream(jarFile.outputStream()).use { jos ->
            val added = HashSet<String>()
            for (root in roots) {
                addDirectoryToJar(root, jos, added)
            }
        }
        return jarFile
    }

    private fun addDirectoryToJar(root: File, jos: JarOutputStream, added: MutableSet<String>) {
        if (!root.isDirectory) return
        root.walkTopDown().filter { it.isFile }.forEach { file ->
            val entryName = file.relativeTo(root).invariantSeparatorsPath
            if (added.add(entryName)) {
                jos.putNextEntry(JarEntry(entryName))
                file.inputStream().use { it.copyTo(jos) }
                jos.closeEntry()
            }
        }
    }

    private fun writeStubFiles(workDir: File): List<File> = listOf(
        File(workDir, "StructStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.struct
                interface Struct
                @Target(AnnotationTarget.FIELD, AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
                annotation class Tag(val value: Int)
                """.trimIndent(),
            )
        },
        File(workDir, "PortStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.portgraph.port
                interface PortCapability
                class ConsumerPort<T> {
                    val impl: T get() = error("stub")
                    fun isConnected(): Boolean = false
                    operator fun invoke(): T = error("stub")
                }
                """.trimIndent(),
            )
        },
        File(workDir, "ServiceStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.service.contract
                enum class Effect {
                    ReadOnly, SourceWrite, LiveRead, Destructive, UnknownRemoteEffect
                }
                enum class McpExposure { Hidden, Read, Confirm, Act }
                class OperationDecl
                open class Service(val id: String) {
                    fun get(path: String, effect: Effect = Effect.UnknownRemoteEffect): OperationDecl = OperationDecl()
                    fun post(path: String, effect: Effect = Effect.UnknownRemoteEffect): OperationDecl = OperationDecl()
                }
                infix fun OperationDecl.mcp(exposure: McpExposure): OperationDecl = this
                """.trimIndent(),
            )
        },
    )
}
