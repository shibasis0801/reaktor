package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.codegen.StyleStructureKernel
import dev.shibasis.dependeasy.model.codegen.StyleStructurePolicy
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StyleStructureKernelTest {
    @Test
    fun catchesDottedDirsEmptyDirsPackageCeilingStrictSuppressAndCopybaraTokens() {
        val dir = createTempDirectory("style-structure").toFile()
        try {
            val src = dir.resolve("src/commonMain/kotlin")
            val dotted = src.resolve("dev.example.dotted").apply { mkdirs() }
            dotted.resolve("Sample.kt").writeText("package dev.example.dotted\nclass Sample\n")

            src.resolve("dev/example/empty").mkdirs()

            val crowded = src.resolve("dev/example/crowded").apply { mkdirs() }
            for (index in 1..4) {
                crowded.resolve("File$index.kt").writeText("package dev.example.crowded\nclass File$index\n")
            }

            val cleanPkg = src.resolve("dev/example/clean").apply { mkdirs() }
            cleanPkg.resolve("Suppressed.kt").writeText(
                "package dev.example.clean\n@Suppress(\"UNUSED\")\nval secret = \"private-token-xyz\"\n",
            )
            cleanPkg.resolve("Aliases.kt").writeText(
                "package dev.example.clean\n" +
                    (1..6).joinToString("\n") { "typealias Alias$it = String" } + "\n",
            )

            val policy = StyleStructurePolicy(
                moduleName = "reaktor-exemplar",
                strict = true,
                maxFilesPerPackage = 3,
                forbiddenPublicTokens = listOf("private-token-xyz"),
            )
            val report = StyleStructureKernel.analyze(listOf(src), policy)
            assertFalse(report.isClean)
            assertEquals(
                setOf(
                    "LiteralDottedDirectory",
                    "EmptySourceDirectory",
                    "PackageFileCeiling",
                    "PassThroughAliasFile",
                    "StrictNoSuppress",
                    "CopybaraPublicHygiene",
                ),
                report.violations.map { it.rule }.toSet(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun baselineFiltersLegacyDebtButStrictModeRefusesBaselines() {
        val dir = createTempDirectory("style-baseline").toFile()
        try {
            val src = dir.resolve("src/commonMain/kotlin")
            src.resolve("dev/example/zombie").mkdirs()
            val baselineFile = dir.resolve("style-structure-baseline.txt")
            baselineFile.writeText("EmptySourceDirectory|dev/example/zombie\n")
            val resultFile = dir.resolve("build/result.txt")

            StyleStructureKernel.verify(
                sourceRoots = listOf(src),
                policy = StyleStructurePolicy(moduleName = "legacy-module", strict = false),
                baselineFile = baselineFile,
                resultFile = resultFile,
                onInfo = {},
                onWarn = {},
            )
            assertTrue(resultFile.isFile)

            assertFailsWith<IllegalStateException> {
                StyleStructureKernel.verify(
                    sourceRoots = listOf(src),
                    policy = StyleStructurePolicy(moduleName = "reaktor-exemplar", strict = true),
                    baselineFile = baselineFile,
                    resultFile = resultFile,
                    onInfo = {},
                    onWarn = {},
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeBaselineCreatesRatchetFileAndVerifyPassesAgainstIt() {
        val dir = createTempDirectory("style-write-baseline").toFile()
        try {
            val src = dir.resolve("src/commonMain/kotlin")
            src.resolve("dev/example/zombie").mkdirs()
            val baselineFile = dir.resolve("style-structure-baseline.txt")
            val resultFile = dir.resolve("build/result.txt")
            val policy = StyleStructurePolicy(moduleName = "legacy-module", strict = false)

            StyleStructureKernel.writeBaseline(listOf(src), policy, baselineFile) {}
            assertTrue(baselineFile.isFile)
            assertTrue(baselineFile.readText().contains("EmptySourceDirectory|dev/example/zombie"))

            StyleStructureKernel.verify(listOf(src), policy, baselineFile, resultFile, {}, {})
            assertTrue(resultFile.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
