package dev.shibasis.reaktor.tooling

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BuildOutputPathsTest {
    private val excluded = setOf(".git", ".gradle", "build", "node_modules")

    @Test
    fun distinguishesGradleBuildOutputsFromBuildPackagesUnderSrc() {
        assertTrue(BuildOutputPaths.isBuildOutput(Path.of("build/generated/Foo.kt")))
        assertTrue(BuildOutputPaths.isBuildOutput(Path.of("hangar/core/build/classes/Foo.class")))
        assertFalse(BuildOutputPaths.isBuildOutput(Path.of("hangar/core/src/jvmMain/kotlin/build/reaktor/Foo.kt")))
        assertFalse(BuildOutputPaths.isBuildOutput(Path.of("src/jvmMain/kotlin/build/reaktor/panes/build/Bar.kt")))

        assertTrue(BuildOutputPaths.isExcludedRelativePath("hangar/core/build/generated/Foo.kt", excluded))
        assertTrue(BuildOutputPaths.isExcludedRelativePath("hangar/core/src/main/kotlin/.git/config", excluded))
        assertFalse(BuildOutputPaths.isExcludedRelativePath("hangar/core/src/jvmMain/kotlin/build/reaktor/Foo.kt", excluded))
    }

    @Test
    fun kotlinSourceIndexIndexesBuildPackagesUnderSrcWhileSkippingGradleBuildOutputs() {
        val root = Files.createTempDirectory("build-pkg-index-").toFile()
        try {
            val srcFile = root.resolve("mod/src/main/kotlin/build/reaktor/Sample.kt").apply {
                parentFile.mkdirs()
                writeText("package build.reaktor\n\nclass Sample\n")
            }
            root.resolve("mod/build/generated/Generated.kt").apply {
                parentFile.mkdirs()
                writeText("package build.reaktor\n\nclass Generated\n")
            }
            val index = KotlinSourceIndex.read(listOf(root))
            assertTrue(index.find("build.reaktor.Sample").any { it.file.canonicalPath == srcFile.canonicalPath })
            assertTrue(index.find("build.reaktor.Generated").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }
}
