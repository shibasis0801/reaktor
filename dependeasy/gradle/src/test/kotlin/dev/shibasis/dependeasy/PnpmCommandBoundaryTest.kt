package dev.shibasis.dependeasy

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class PnpmCommandBoundaryTest {
    @TempDir lateinit var directory: File

    private fun runner(vararg tasks: String, root: File = directory) = gradleRunner().withProjectDir(root)
        .withPluginClasspath().withArguments(*tasks, "--configuration-cache", "--stacktrace")

    @Test fun `component and nested Node commands cannot implicitly rewrite an outdated lock`() {
        directory.resolve("base.json").writeText(File("javascript/tsconfig/base.json").readText())
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"commandBoundary\"")
        directory.resolve("package.json").writeText("""{"name":"fixture-root","private":true}""")
        directory.resolve("pnpm-workspace.yaml").writeText("packages: ['web', 'other']\n")
        val manifest = directory.resolve("web/package.json").apply {
            parentFile.mkdirs()
            writeText("""{"name":"fixture-web","private":true,"scripts":{"check":"node -e \"console.log('command reached')\""}}""")
        }
        directory.resolve("nested.mjs").writeText("""
            import { spawnSync } from 'node:child_process';
            const result = spawnSync('pnpm', ['--dir', 'web', 'run', 'check'], { stdio: 'inherit' });
            if (result.error) throw result.error;
            process.exitCode = result.status ?? 1;
        """.trimIndent())
        directory.resolve("web/check.test.mjs").writeText("console.log('command reached');\n")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.model.FileSet
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val web = javascript("web", "web")
                web.tests(FileSet(listOf("check.test.mjs")), web.installation)
                nodeScript("nestedCheck", file("nested.mjs")) {
                    dependsOn("pnpmInstall")
                    sourceFiles.from("web/package.json")
                }
            }
            tasks.withType<dev.shibasis.dependeasy.web.WebContractTask>().configureEach {
                baseConfiguration.set(layout.projectDirectory.file("base.json"))
            }
        """.trimIndent())
        runner("pnpmLock").build()
        val initial = runner("webCheck", "nestedCheck").build()
        assertEquals(TaskOutcome.SUCCESS, initial.task(":webCheck")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, initial.task(":nestedCheck")?.outcome)
        val repeat = runner("webCheck", "nestedCheck").build()
        assertContains(repeat.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":webCheck")?.outcome)
        val lock = directory.resolve("pnpm-lock.yaml")
        val original = lock.readText()
        manifest.writeText("""{"name":"fixture-web","private":true,"dependencies":{"fixture-other":"workspace:*"},"scripts":{"check":"node -e \"console.log('command reached')\""}}""")
        directory.resolve("other/package.json").apply {
            parentFile.mkdirs(); writeText("""{"name":"fixture-other","private":true}""")
        }
        for (task in listOf("webCheck", "nestedCheck")) {
            val refused = runner(task, "-x", "pnpmInstall").buildAndFail()
            assertContains(refused.output, "ERR_PNPM_VERIFY_DEPS_BEFORE_RUN")
            assertFalse(refused.output.contains("command reached"), refused.output)
            assertEquals(original, lock.readText())
        }
        runner("pnpmLock").build()
        val repaired = runner("webCheck", "nestedCheck").build()
        assertEquals(TaskOutcome.SUCCESS, repaired.task(":webCheck")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, repaired.task(":nestedCheck")?.outcome)
        assertNotEquals(original, lock.readText())
    }

    @Test fun `a sibling package command verifies the owning workspace lock`() {
        directory.resolve(".git").mkdir()
        directory.resolve(".dependeasy-ownership.json").writeText("""{"privateBuilds":["app"]}""")
        val root = directory.resolve("app").apply { mkdir() }
        val web = directory.resolve("web").apply { mkdir() }
        val manifest = web.resolve("package.json")
        manifest.writeText("""{"name":"fixture-web","private":true}""")
        web.resolve("check.test.mjs").writeText("console.log('sibling command reached');\n")
        root.resolve("base.json").writeText(File("javascript/tsconfig/base.json").readText())
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"commandBoundary\"")
        root.resolve("package.json").writeText("""{"name":"fixture-root","private":true}""")
        root.resolve("pnpm-workspace.yaml").writeText("packages: ['../web', 'library']\n")
        root.resolve("library/package.json").apply {
            parentFile.mkdirs()
            writeText("""{"name":"fixture-library","private":true}""")
        }
        root.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.model.FileSet
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val web = javascript("web", "../web")
                web.tests(FileSet(listOf("check.test.mjs")), web.installation)
            }
            tasks.withType<dev.shibasis.dependeasy.web.WebContractTask>().configureEach {
                baseConfiguration.set(layout.projectDirectory.file("base.json"))
            }
        """.trimIndent())
        runner("pnpmLock", root = root).build()
        assertEquals(TaskOutcome.SUCCESS, runner("webCheck", root = root).build().task(":webCheck")?.outcome)
        val lock = root.resolve("pnpm-lock.yaml").readText()
        manifest.writeText("""{"name":"fixture-web","private":true,"dependencies":{"fixture-library":"workspace:*"}}""")
        val refused = runner("webCheck", "-x", "pnpmInstall", root = root).buildAndFail()
        assertContains(refused.output, "ERR_PNPM_VERIFY_DEPS_BEFORE_RUN")
        assertFalse(refused.output.contains("sibling command reached"), refused.output)
        assertEquals(lock, root.resolve("pnpm-lock.yaml").readText())
    }

    @Test fun `a public build can configure a check for the separately installed dependeasy runtime`() {
        directory.resolve(".git").mkdir()
        val root = directory.resolve("reaktor").apply { mkdir() }
        val runtime = directory.resolve("dependeasy/javascript").apply { mkdirs() }
        runtime.parentFile.resolve("settings.gradle.kts").writeText("rootProject.name = \"dependeasy\"\n")
        runtime.resolve("package.json").writeText("""{"name":"fixture-runtime","private":true}""")
        runtime.resolve("check.test.mjs").writeText("console.log('runtime command reached');\n")
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"publicBuild\"\nincludeBuild(\"../dependeasy\")\n")
        root.resolve("package.json").writeText("""{"name":"fixture-reaktor","private":true}""")
        root.resolve("base.json").writeText(File("javascript/tsconfig/base.json").readText())
        root.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.model.FileSet
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val tooling = javascript("tooling", "../dependeasy/javascript")
                tooling.tests(FileSet(listOf("check.test.mjs")), tooling.installation)
            }
            tasks.withType<dev.shibasis.dependeasy.web.WebContractTask>().configureEach {
                baseConfiguration.set(layout.projectDirectory.file("base.json"))
            }
        """.trimIndent())
        val result = runner("toolingCheck", "--dry-run", root = root).build()
        assertContains(result.output, ":toolingCheck SKIPPED")
    }
}
