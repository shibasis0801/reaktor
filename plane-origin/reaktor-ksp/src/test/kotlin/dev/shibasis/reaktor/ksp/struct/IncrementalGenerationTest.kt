package dev.shibasis.reaktor.ksp.struct

import com.google.devtools.ksp.impl.CommandLineKSPLogger
import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.KSPJvmConfig
import dev.shibasis.reaktor.ksp.ReaktorKspProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Comparator
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IncrementalGenerationTest {
    @Test
    fun changedLeafRegeneratesEveryAncestorByteForByte() {
        val root = createTempDirectory("struct-incremental").toFile()
        try {
            val source = root.resolve("src").apply { mkdirs() }
            source.resolve("Struct.kt").writeText("package dev.shibasis.reaktor.struct\ninterface Struct")
            val leaf = source.resolve("Leaf.kt")
            leaf.writeText(model("leaf", "Leaf(val value: Int)"))
            source.resolve("Middle.kt").writeText(model("mid", "Middle(val leaf: leaf.Leaf?)"))
            source.resolve("Root.kt").writeText(model("top", "Root(val middle: mid.Middle)"))
            val original = generate(root, "incremental")
            leaf.writeText(model("leaf", "Leaf(val value: Long, val label: String)"))
            val updated = generate(root, "incremental", listOf(leaf))
            val clean = generate(root, "clean")
            assertEquals(24, clean.size)
            assertEquals(clean, updated)
            val swift = "resources/polyglot/swift/Root.rstruct.swift"
            assertNotEquals(original.getValue(swift), updated.getValue(swift))
            val middle = updated.getValue("kotlin/mid/MiddleStruct.kt")
            assertTrue("import leaf.LeafView as Nested0View" in middle)
            assertTrue("else Nested0View(data," in middle)
            assertTrue("mid.MiddleView" in updated.getValue("kotlin/top/RootStruct.kt"))
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun addingANameCollisionRekeysExistingPolyglotOutputs() {
        val root = createTempDirectory("struct-collision").toFile()
        try {
            val source = root.resolve("src").apply { mkdirs() }
            source.resolve("Struct.kt").writeText("package dev.shibasis.reaktor.struct\ninterface Struct")
            source.resolve("First.kt").writeText(model("first", "Item(val id: Int)"))
            generate(root, "incremental")
            val second = source.resolve("Second.kt")
            second.writeText(model("second", "Item(val id: Int)"))
            val updated = generate(root, "incremental", listOf(second))
            val clean = generate(root, "clean")
            assertEquals(clean.keys, updated.keys)
            clean.forEach { (path, text) -> assertEquals(text, updated[path], path) }
            assertTrue("resources/polyglot/swift/first_Item.rstruct.swift" in updated)
        } finally {
            deleteTree(root)
        }
    }

    private fun deleteTree(target: File): Boolean {
        val root = target.toPath()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
        Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
    }

    private fun model(pkg: String, declaration: String) =
        "package $pkg\ndata class $declaration : dev.shibasis.reaktor.struct.Struct"

    private fun generate(root: File, name: String, changes: List<File> = emptyList()): Map<String, String> {
        val output = root.resolve(name)
        // Match KspAAWorkerAction: retain the cache and let KSP restore unchanged outputs.
        if (changes.isNotEmpty()) check(deleteTree(output))
        val config = KSPJvmConfig.Builder().apply {
            moduleName = "struct-test"
            projectBaseDir = root
            sourceRoots = listOf(root.resolve("src"))
            libraries = listOf(File(Unit::class.java.protectionDomain.codeSource.location.toURI()))
            outputBaseDir = output
            cachesDir = root.resolve("$name-cache")
            classOutputDir = output.resolve("classes")
            kotlinOutputDir = output.resolve("kotlin")
            javaOutputDir = output.resolve("java")
            resourceOutputDir = output.resolve("resources")
            jdkHome = File(System.getProperty("java.home"))
            jvmTarget = "21"
            apiVersion = "2.3"
            languageVersion = "2.3"
            incremental = true
            modifiedSources = changes
        }.build()
        val ksp = KotlinSymbolProcessing(config, listOf(ReaktorKspProvider()), CommandLineKSPLogger())
        assertEquals(KotlinSymbolProcessing.ExitCode.OK, ksp.execute())
        return output.walkTopDown().filter(File::isFile).associate { it.relativeTo(output).path to it.readText() }
    }
}
