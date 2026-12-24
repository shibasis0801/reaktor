package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.handles.Reaktor
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import dev.shibasis.dependeasy.handles.directory
import dev.shibasis.dependeasy.model.BuildHandle
import dev.shibasis.dependeasy.model.ModuleHandle
import dev.shibasis.dependeasy.planes.ReaktorPlanes

class ModulePlacementTest {
    @TempDir lateinit var directory: File

    private fun runner(vararg tasks: String, cache: Boolean = true) = gradleRunner().withProjectDir(directory).withPluginClasspath()
        .withArguments(*tasks, if (cache) "--configuration-cache" else "--no-configuration-cache", "--no-watch-fs", "--console=plain", "--stacktrace")

    private fun module(folder: String, vararg dependencies: String, tooling: String? = null) = directory.resolve("$folder/build.gradle.kts").apply {
        parentFile.mkdirs()
        writeText((listOf("plugins { id(\"dev.shibasis.dependeasy.jvm\") }", "dependencies {") +
            dependencies.map { "    implementation(project(\":$it\"))" } + "}" +
            "tasks.register(\"folder\") { val folder = projectDir.invariantSeparatorsPath; doLast { println(\"folder=\" + folder) } }" +
            listOfNotNull(tooling?.let { "configurations.dependencyScope(\"tooling\")\ndependencies.add(\"tooling\", project(\":$it\"))" }))
            .joinToString("\n"))
    }

    @Test
    fun `the plane table places every catalogued module`() {
        assertEquals(emptyList(), Reaktor.placementProblems())
        assertEquals(emptyList(), Reaktor.placedAhead())
    }

    @Test
    fun `standalone owners can prohibit private coordinate prefixes including in tests`() {
        directory.resolve("settings.gradle.kts").writeText(
            """
            plugins { id("dev.shibasis.dependeasy.settings") }
            rootProject.name = "reaktor"
            include(":reaktor-core")
            """.trimIndent(),
        )
        val core = module("reaktor-core")
        core.appendText("\ndependencies { testImplementation(\"example.private.app:design:1\") }\n")
        val failure = runner(":reaktor-core:verifyPlacement", "-Pdependeasy.privateGroups=example.private").buildAndFail()
        assertContains(failure.output, "example.private.app:design (private)")
    }

    @Test fun `a module lives in its plane folder once that holds a build, and in the flat folder until then`() {
        val cluster = Reaktor.Cluster
        val flat = directory.resolve(cluster.name)
        val placed = directory.resolve("${ReaktorPlanes.folder(cluster.name)}/${cluster.name}").apply { mkdirs() }
        assertEquals(flat, cluster.directory(directory))
        placed.resolve("build.gradle.kts").writeText("")
        assertEquals(placed, cluster.directory(directory))
        assertEquals(flat, ModuleHandle(BuildHandle("consumer", "example.consumer"), cluster.name).directory(directory))
    }

    @Test fun `modules check their placement and live in plane folders under unchanged paths`() {
        directory.resolve("settings.gradle.kts").writeText("""
            plugins { id("dev.shibasis.dependeasy.settings") }
            rootProject.name = "reaktor"
            include(":reaktor-core", ":reaktor-db", ":reaktor-graph-runtime")
        """.trimIndent())
        val core = module("plane-origin/reaktor-core", tooling = "reaktor-db")
        module("reaktor-db")
        module("reaktor-graph-runtime", "reaktor-core")
        val tasks = arrayOf(":reaktor-core:folder", ":reaktor-core:verifyPlacement", ":reaktor-graph-runtime:verifyPlacement", ":reaktor-db:verifyPlacement")
        val first = runner(*tasks).build()
        assertContains(first.output, "/plane-origin/reaktor-core\n")
        listOf(":reaktor-core", ":reaktor-graph-runtime", ":reaktor-db").forEach {
            assertEquals(TaskOutcome.SUCCESS, first.task("$it:verifyPlacement")?.outcome)
        }
        assertContains(runner(*tasks).build().output, "Reusing configuration cache")
        assertContains(runner("check", "--dry-run", cache = false).build().output, ":reaktor-core:verifyPlacement SKIPPED")
        core.writeText(core.readText().replace("dependencies {", "dependencies {\n    implementation(project(\":reaktor-db\"))"))
        assertContains(runner(":reaktor-core:verifyPlacement").buildAndFail().output,
            "reaktor-core (Origin) uses reaktor-db (Data) through implementation: Origin may use nothing.")
    }
}
