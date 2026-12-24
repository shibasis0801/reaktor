package dev.shibasis.dependeasy

import java.io.File
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.SourceSite
import dev.shibasis.dependeasy.model.Invocation
import dev.shibasis.dependeasy.model.RemoteHostsContract
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class KotlinExportCatalogTest {
    @TempDir lateinit var directory: File

    @Test fun `owned exports are discoverable without compiling or installing tools`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"catalogFixture\"\ninclude(\"library\")")
        directory.resolve("build.gradle.kts").writeText("plugins { id(\"dev.shibasis.dependeasy.pipeline\") }")
        directory.resolve("library/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("""
                import dev.shibasis.dependeasy.web.web
                plugins { id("org.jetbrains.kotlin.multiplatform") }
                kotlin { web { } }
            """.trimIndent())
        }
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("reportKotlinExports", "exportBuildModel", "--configuration-cache", "--stacktrace").build()
        val first = run()
        assertEquals(TaskOutcome.SUCCESS, first.task(":reportKotlinExports")?.outcome)
        assertNull(first.task(":pnpmInstall"))
        assertNull(first.task(":library:exportKotlinLibrary"))
        val metadata = Json.parseToJsonElement(directory.resolve("build/dependeasy/kotlin-exports.json").readText()).jsonObject
        assertEquals(listOf("library/build/dependeasy/kotlin/library"), metadata.getValue("directories").jsonArray.map { it.jsonPrimitive.content })
        val catalog = BuildModelReader.read(directory).nodes.single { it.id.project == ":" && it.id.name == "reportKotlinExports" }
        assertEquals(SourceSite("catalogFixture", "library/build.gradle.kts", 3), catalog.declaredAt?.copy(symbol = null, callPath = emptyList()))
        assertEquals(Invocation.Gradle(listOf(":reportKotlinExports")), catalog.invocation)
        assertEquals("dev.shibasis.dependeasy.model.web.KotlinExportCatalogKernel", catalog.kernel!!.className)
        val spec = catalog.kernel!!.spec as dev.shibasis.dependeasy.model.KernelSpec.KotlinExportCatalog
        assertEquals(listOf("library/build/dependeasy/kotlin/library"), spec.directories.paths)
        val repeated = run()
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":reportKotlinExports")?.outcome)
        assertEquals(catalog, BuildModelReader.read(directory).nodes.single { it.id == catalog.id })
    }

    @Test fun `a declared sibling export uses a repository relative identity`() {
        val root = directory.resolve("product").apply { mkdirs() }
        directory.resolve(".git").mkdirs()
        directory.resolve(".dependeasy-ownership.json").writeText("""{"privateBuilds":["product"]}""")
        root.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "catalogFixture"
            fun includeWithPath(name: String, path: String) {
                include(name)
                project(":${'$'}name").projectDir = file(path)
            }
            includeWithPath("library", "../feature")
        """.trimIndent())
        root.resolve("build.gradle.kts").writeText("plugins { id(\"dev.shibasis.dependeasy.pipeline\") }")
        directory.resolve("feature/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("""
                import dev.shibasis.dependeasy.web.web
                plugins { id("org.jetbrains.kotlin.multiplatform") }
                kotlin { web { } }
            """.trimIndent())
        }
        val result = gradleRunner().withProjectDir(root).withPluginClasspath()
            .withArguments("reportKotlinExports", "exportBuildModel", "--configuration-cache", "--stacktrace").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":reportKotlinExports")?.outcome)
        val expected = listOf("@repo/feature/build/dependeasy/kotlin/library")
        val metadata = Json.parseToJsonElement(root.resolve("build/dependeasy/kotlin-exports.json").readText()).jsonObject
        assertEquals(expected, metadata.getValue("directories").jsonArray.map { it.jsonPrimitive.content })
        val hosts = BuildModelReader.json.decodeFromString<RemoteHostsContract>(root.resolve("build/dependeasy/remote/hosts.json").readText())
        assertEquals(expected, hosts.kotlinExports)
        val catalog = BuildModelReader.read(root).nodes.single { it.id.project == ":" && it.id.name == "reportKotlinExports" }
        assertEquals("@repo/feature/build.gradle.kts", catalog.declaredAt?.file)
    }
}
