package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.*
import kotlinx.serialization.json.*
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class JavaScriptRuntimeTest {
    @TempDir lateinit var directory: File
    private val product get() = directory.resolve("reaktor")
    private val runtime get() = directory.resolve("dependeasy/javascript")

    private fun runner(vararg tasks: String) = gradleRunner().withProjectDir(product).withPluginClasspath()
        .withArguments(*tasks, "--configuration-cache", "--stacktrace")
    private fun run(vararg tasks: String) = runner(*tasks).build()

    private fun manifest(vararg linked: String) =
        """{"name":"fixture-runtime","private":true,"dependencies":{${linked.joinToString(",") { "\"$it\":\"link:../../$it\"" }}}}"""

    private fun write(file: File, text: String) = file.apply { parentFile.mkdirs(); writeText(text) }

    private fun fixture() {
        write(product.resolve("settings.gradle.kts"), "rootProject.name = \"reaktor\"\ninclude(${Reaktor.modules.joinToString { "\"${it.path}\"" }})")
        Reaktor.modules.forEach { product.resolve(it.name).mkdirs() }
        write(product.resolve("build.gradle.kts"), """
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy { javascript("first", "packages/first") }
        """.trimIndent())
        write(product.resolve("package.json"), """{"name":"fixture-root","private":true}""")
        write(product.resolve("pnpm-workspace.yaml"), "packages:\n  - 'packages/*'\n")
        write(product.resolve("packages/first/package.json"), """{"name":"fixture-first","private":true}""")
        write(directory.resolve("dependeasy/settings.gradle.kts"), "rootProject.name = \"dependeasy\"")
        listOf("fixture-linked", "fixture-other").forEach { write(directory.resolve("$it/package.json"), """{"name":"$it","private":true}""") }
        write(runtime.resolve("package.json"), manifest("fixture-linked"))
    }

    @Test fun `runtime drift fails the frozen install and names the lock task that refreshes it`() {
        fixture()
        assertEquals(TaskOutcome.SUCCESS, run("pnpmLockRuntime").task(":pnpmLockRuntime")?.outcome)
        val lock = runtime.resolve("pnpm-lock.yaml")
        val original = lock.readText()
        assertEquals(TaskOutcome.SUCCESS, run("pnpmInstallRuntime").task(":pnpmInstallRuntime")?.outcome)
        runtime.resolve("package.json").writeText(manifest("fixture-linked", "fixture-other"))
        val failure = runner("pnpmInstall").buildAndFail()
        assertEquals(TaskOutcome.FAILED, failure.task(":pnpmInstallRuntime")?.outcome)
        assertContains(failure.output, "OUTDATED_LOCKFILE")
        assertContains(failure.output, "run :pnpmLockRuntime and commit the updated pnpm-lock.yaml")
        assertEquals(original, lock.readText())
        assertEquals(TaskOutcome.SUCCESS, run("pnpmLockRuntime").task(":pnpmLockRuntime")?.outcome)
        assertNotEquals(original, lock.readText())
        assertEquals(TaskOutcome.SUCCESS, run("pnpmInstallRuntime").task(":pnpmInstallRuntime")?.outcome)
    }

    @Test fun `the runtime lockfile refreshes only on this machine and publishes nothing for a worker`() {
        fixture()
        run("exportBuildModel")
        val hosts = BuildModelReader.json.decodeFromString<RemoteHostsContract>(product.resolve("build/dependeasy/remote/hosts.json").readText())
        assertEquals(HostRequirement(execution = ExecutionHost.Local), hosts.taskHosts[":pnpmLockRuntime"])
        assertNull(hosts.publicOutputs[":pnpmLockRuntime"])
        assertNotEquals(ExecutionHost.Local, assertNotNull(hosts.taskHosts[":pnpmLock"]).execution)
        assertEquals(listOf("pnpm-lock.yaml"), hosts.publicOutputs[":pnpmLock"])
    }

    @Test fun `a dependeasy build beside and another inside the product stop the build`() {
        fixture()
        write(product.resolve("dependeasy/settings.gradle.kts"), "rootProject.name = \"dependeasy\"")
        assertContains(runner("help").buildAndFail().output, "Two dependeasy builds")
    }
}
