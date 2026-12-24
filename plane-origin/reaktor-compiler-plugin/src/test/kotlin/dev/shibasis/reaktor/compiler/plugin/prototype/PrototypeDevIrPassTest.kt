package dev.shibasis.reaktor.compiler.plugin.prototype

import dev.shibasis.reaktor.compiler.plugin.ReaktorCommandLineProcessor
import dev.shibasis.reaktor.compiler.plugin.ReaktorCompilerPluginRegistrar
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrototypeDevIrPassTest {

    @Test
    fun prototypeDevModeLowersComposableLiteralsAndAttachesExactSourceAnchors() {
        val workDir = Files.createTempDirectory("reaktor-proto-ir-dev").toFile()
        try {
            val outDir = File(workDir, "classes").apply { mkdirs() }
            val result = compile(workDir, outDir, prototypeDev = true)
            assertEquals(ExitCode.OK, result.exitCode, "Errors: ${result.errors}")

            URLClassLoader(arrayOf(outDir.toURI().toURL()), javaClass.classLoader).use { loader ->
                val sample = loader.loadClass("demo.SampleScreenKt")
                val render = sample.getDeclaredMethod("renderSample")
                val before = render.invoke(null) as List<*>
                assertEquals("Hello", before[0])
                assertEquals(16, before[1])
                val anchorText = before[2] as String
                assertTrue(anchorText.contains("SampleScreen.kt:"), "Expected file:line anchor, got $anchorText")
                assertTrue(anchorText.contains("demo.SurfaceButton"), "Expected callee symbol, got $anchorText")

                val store = loader.loadClass("dev.shibasis.reaktor.surface.compose.prototype.LiveLiteralStore")
                val instance = store.getField("INSTANCE").get(null)
                val keysMethod = store.getDeclaredMethod("keys")
                val keys = keysMethod.invoke(instance) as Set<*>
                assertTrue(keys.size >= 2, "Expected recorded literal keys, got $keys")

                val stringKey = keys.first { (it as String).contains("SampleScreen.kt:") } as String
                val setMethod = store.getDeclaredMethod("putString", String::class.java, String::class.java)
                val findKey = store.getDeclaredMethod("keyForDefault", Any::class.java)
                val helloKey = findKey.invoke(instance, "Hello") as String
                val padKey = findKey.invoke(instance, 16) as String
                assertNotNull(stringKey)
                setMethod.invoke(instance, helloKey, "Instant!")
                store.getDeclaredMethod("putInt", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(instance, padKey, 32)

                val after = render.invoke(null) as List<*>
                assertEquals("Instant!", after[0])
                assertEquals(32, after[1])
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun releaseModeLeavesComposableLiteralsAndModifiersUntouched() {
        val workDir = Files.createTempDirectory("reaktor-proto-ir-rel").toFile()
        try {
            val outDir = File(workDir, "classes").apply { mkdirs() }
            val result = compile(workDir, outDir, prototypeDev = false)
            assertEquals(ExitCode.OK, result.exitCode, "Errors: ${result.errors}")

            URLClassLoader(arrayOf(outDir.toURI().toURL()), javaClass.classLoader).use { loader ->
                val sample = loader.loadClass("demo.SampleScreenKt")
                val before = sample.getDeclaredMethod("renderSample").invoke(null) as List<*>
                assertEquals("Hello", before[0])
                assertEquals(16, before[1])
                assertNull(before[2], "Release mode must not attach SourceAnchor metadata")

                val store = loader.loadClass("dev.shibasis.reaktor.surface.compose.prototype.LiveLiteralStore")
                val instance = store.getField("INSTANCE").get(null)
                val keys = store.getDeclaredMethod("keys").invoke(instance) as Set<*>
                assertTrue(keys.isEmpty(), "Release mode must not invoke LiveLiteralStore, got $keys")

                val reloadRegistry = loader.loadClass("dev.shibasis.reaktor.surface.compose.prototype.LiveReloadKeyRegistry")
                val regInstance = reloadRegistry.getField("INSTANCE").get(null)
                val symbols = reloadRegistry.getDeclaredMethod("recordedSymbols").invoke(regInstance) as Set<*>
                assertTrue(symbols.isEmpty(), "Release mode must not invoke LiveReloadKeyRegistry, got $symbols")
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun hotReloadGroupKeysChangeOnBodyEditAndStayStableForUnchangedSiblings() {
        val workDirA = Files.createTempDirectory("reaktor-proto-keys-a").toFile()
        val workDirB = Files.createTempDirectory("reaktor-proto-keys-b").toFile()
        try {
            val outA = File(workDirA, "classes").apply { mkdirs() }
            val outB = File(workDirB, "classes").apply { mkdirs() }
            val sourceV1 = """
                package demo
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                import dev.shibasis.reaktor.surface.compose.capturedAnchor

                fun SurfaceButton(label: String, pad: Int, modifier: Modifier = Modifier): List<Any?> =
                    listOf(label, pad, modifier.capturedAnchor())

                @Composable
                fun renderSample(): List<Any?> = SurfaceButton("Hello", 16)

                @Composable
                fun renderSibling(): String = "Unchanged"
            """.trimIndent()
            val sourceV2 = sourceV1.replace("""SurfaceButton("Hello", 16)""", """SurfaceButton("ChangedBody", 24)""")

            assertEquals(ExitCode.OK, compile(workDirA, outA, prototypeDev = true, screenSource = sourceV1).exitCode)
            assertEquals(ExitCode.OK, compile(workDirB, outB, prototypeDev = true, screenSource = sourceV2).exitCode)

            val keysA = collectGroupKeys(outA)
            val keysB = collectGroupKeys(outB)
            assertNotNull(keysA["demo.renderSample"])
            assertNotNull(keysA["demo.renderSibling"])
            assertNotEquals(keysA["demo.renderSample"], keysB["demo.renderSample"], "Edited composable must shift functional group key")
            assertEquals(keysA["demo.renderSibling"], keysB["demo.renderSibling"], "Unchanged sibling must retain identical group key")
        } finally {
            workDirA.deleteRecursively()
            workDirB.deleteRecursively()
        }
    }

    @Test
    fun releaseModeProducesByteIdenticalClassesToCompilationWithoutPlugin() {
        val workDirRel = Files.createTempDirectory("reaktor-proto-byte-rel").toFile()
        val workDirNone = Files.createTempDirectory("reaktor-proto-byte-none").toFile()
        try {
            val outRel = File(workDirRel, "classes").apply { mkdirs() }
            val outNone = File(workDirNone, "classes").apply { mkdirs() }
            val rel = compile(workDirRel, outRel, prototypeDev = false, includePlugin = true)
            val none = compile(workDirNone, outNone, prototypeDev = false, includePlugin = false)
            assertEquals(ExitCode.OK, rel.exitCode, "Release errors: ${rel.errors}")
            assertEquals(ExitCode.OK, none.exitCode, "Baseline errors: ${none.errors}")

            val relHashes = classFileDigests(outRel)
            val noneHashes = classFileDigests(outNone)
            assertEquals(noneHashes.keys, relHashes.keys)
            assertEquals(
                noneHashes["demo/SampleScreenKt.class"],
                relHashes["demo/SampleScreenKt.class"],
                "Release compilation with plugin must emit byte-identical SampleScreenKt.class",
            )
        } finally {
            workDirRel.deleteRecursively()
            workDirNone.deleteRecursively()
        }
    }

    private fun collectGroupKeys(outDir: File): Map<String, Int> =
        URLClassLoader(arrayOf(outDir.toURI().toURL()), javaClass.classLoader).use { loader ->
            val sample = loader.loadClass("demo.SampleScreenKt")
            sample.getDeclaredMethod("renderSample").invoke(null)
            sample.getDeclaredMethod("renderSibling").invoke(null)
            val reg = loader.loadClass("dev.shibasis.reaktor.surface.compose.prototype.LiveReloadKeyRegistry")
            val instance = reg.getField("INSTANCE").get(null)
            val symbols = reg.getDeclaredMethod("recordedSymbols").invoke(instance) as Set<*>
            val keyFor = reg.getDeclaredMethod("keyFor", String::class.java)
            symbols.associate { sym ->
                val name = sym as String
                name to (keyFor.invoke(instance, name) as Int)
            }
        }

    private fun classFileDigests(dir: File): Map<String, String> =
        dir.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .associate { file ->
                val rel = file.relativeTo(dir).invariantSeparatorsPath
                val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { "%02x".format(it) }
                rel to digest
            }

    private data class Outcome(val exitCode: ExitCode, val errors: List<String>)

    private fun compile(
        workDir: File,
        outDir: File,
        prototypeDev: Boolean,
        includePlugin: Boolean = true,
        screenSource: String = """
            package demo

            import androidx.compose.runtime.Composable
            import androidx.compose.ui.Modifier
            import dev.shibasis.reaktor.surface.compose.capturedAnchor

            fun SurfaceButton(label: String, pad: Int, modifier: Modifier = Modifier): List<Any?> =
                listOf(label, pad, modifier.capturedAnchor())

            @Composable
            fun renderSample(): List<Any?> = SurfaceButton("Hello", 16)
        """.trimIndent(),
    ): Outcome {
        val pluginJar = if (includePlugin) buildPluginJar(workDir) else null
        val stubs = writeStubs(workDir)
        val screenFile = File(workDir, "SampleScreen.kt").apply { writeText(screenSource) }
        val errors = mutableListOf<String>()
        val collector = object : MessageCollector {
            override fun clear() {}
            override fun hasErrors(): Boolean = errors.isNotEmpty()
            override fun report(
                severity: CompilerMessageSeverity,
                message: String,
                location: CompilerMessageSourceLocation?,
            ) {
                if (severity.isError) errors += message
            }
        }
        val args = K2JVMCompilerArguments().apply {
            freeArgs = (stubs + screenFile).map(File::getAbsolutePath)
            destination = outDir.absolutePath
            classpath = System.getProperty("java.class.path")
            noStdlib = true
            noReflect = true
            jvmTarget = "21"
            if (pluginJar != null) {
                pluginClasspaths = arrayOf(pluginJar.absolutePath)
            }
            if (prototypeDev) {
                pluginOptions = arrayOf(
                    "plugin:${ReaktorCommandLineProcessor().pluginId}:${ReaktorCommandLineProcessor.OPTION_PROTOTYPE_DEV}=true",
                )
            }
        }
        val code = K2JVMCompiler().exec(collector, Services.EMPTY, args)
        return Outcome(code, errors)
    }

    private fun writeStubs(workDir: File): List<File> = listOf(
        File(workDir, "ComposeStubs.kt").apply {
            writeText(
                """
                package androidx.compose.runtime
                annotation class Composable
                """.trimIndent(),
            )
        },
        File(workDir, "ModifierStubs.kt").apply {
            writeText(
                """
                package androidx.compose.ui
                interface Modifier {
                    companion object : Modifier
                }
                """.trimIndent(),
            )
        },
        File(workDir, "SurfaceStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.surface.target
                data class SourceAnchor(
                    val file: String,
                    val line: Int? = null,
                    val column: Int? = null,
                    val symbol: String? = null,
                    val module: String? = null,
                )
                """.trimIndent(),
            )
        },
        File(workDir, "SurfaceComposeStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.surface.compose
                import androidx.compose.ui.Modifier
                import dev.shibasis.reaktor.surface.target.SourceAnchor
                private data class AnchoredModifier(val anchor: SourceAnchor) : Modifier
                fun Modifier.sourceAnchor(anchor: SourceAnchor): Modifier = AnchoredModifier(anchor)
                fun Modifier.capturedAnchor(): String? =
                    (this as? AnchoredModifier)?.anchor?.let { "${'$'}{it.file}:${'$'}{it.line}:${'$'}{it.column}#${'$'}{it.symbol}" }
                """.trimIndent(),
            )
        },
        File(workDir, "LiveLiteralStubs.kt").apply {
            writeText(
                """
                package dev.shibasis.reaktor.surface.compose.prototype
                object LiveLiteralStore {
                    private val overrides = LinkedHashMap<String, Any>()
                    private val seenDefaults = LinkedHashMap<Any, String>()
                    private val recorded = LinkedHashSet<String>()
                    fun keys(): Set<String> = recorded.toSet()
                    fun keyForDefault(default: Any): String? = seenDefaults[default]
                    fun putString(key: String, value: String) { overrides[key] = value }
                    fun putInt(key: String, value: Int) { overrides[key] = value }
                    fun string(key: String, default: String): String {
                        recorded += key; seenDefaults[default] = key
                        return overrides[key] as? String ?: default
                    }
                    fun int(key: String, default: Int): Int {
                        recorded += key; seenDefaults[default] = key
                        return overrides[key] as? Int ?: default
                    }
                    fun long(key: String, default: Long): Long = overrides[key] as? Long ?: default
                    fun float(key: String, default: Float): Float = overrides[key] as? Float ?: default
                    fun double(key: String, default: Double): Double = overrides[key] as? Double ?: default
                    fun boolean(key: String, default: Boolean): Boolean = overrides[key] as? Boolean ?: default
                }
                object LiveReloadKeyRegistry {
                    private val keysMap = LinkedHashMap<String, Int>()
                    private val epochs = LinkedHashMap<String, Int>()
                    fun enterGroup(key: Int, symbol: String): Int {
                        keysMap[symbol] = key
                        return epochs[symbol] ?: 0
                    }
                    fun keyFor(symbol: String): Int? = keysMap[symbol]
                    fun recordedSymbols(): Set<String> = keysMap.keys.toSet()
                }
                """.trimIndent(),
            )
        },
    )

    private fun buildPluginJar(workDir: File): File {
        val jarFile = File(workDir, "reaktor-plugin.jar")
        val codeSource = ReaktorCompilerPluginRegistrar::class.java.protectionDomain.codeSource
        val classLocation = File(codeSource.location.toURI())
        val serviceResource = ReaktorCompilerPluginRegistrar::class.java.classLoader
            .getResource("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar")
        val roots = linkedSetOf(classLocation)
        if (serviceResource != null && serviceResource.protocol == "file") {
            roots.add(File(serviceResource.toURI()).parentFile.parentFile.parentFile)
        }
        JarOutputStream(jarFile.outputStream()).use { jos ->
            val added = HashSet<String>()
            for (root in roots) {
                if (!root.isDirectory) continue
                root.walkTopDown().filter(File::isFile).forEach { file ->
                    val entryName = file.relativeTo(root).invariantSeparatorsPath
                    if (added.add(entryName)) {
                        jos.putNextEntry(JarEntry(entryName))
                        file.inputStream().use { it.copyTo(jos) }
                        jos.closeEntry()
                    }
                }
            }
        }
        return jarFile
    }
}
