package dev.shibasis.dependeasy

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StylePluginTest {
    @TempDir
    lateinit var projectDir: File

    @Test
    fun formattingIsRepeatableAndRegenerationCannotHideFreshDebt() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"legacy\"")
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins { id("dev.shibasis.dependeasy.style") }
            repositories { mavenCentral() }
            """.trimIndent(),
        )
        val file = projectDir.resolve("src/main/kotlin/example/Board.kt")
        file.parentFile.mkdirs()
        file.writeText("package example\n\nclass Board\n\n")
        fun runner(task: String) = gradleRunner().withProjectDir(projectDir).withPluginClasspath()
            .withArguments(task, "--configuration-cache")

        runner("formatStyle").build()
        val formatted = file.readText()
        assertEquals("package example\n\nclass Board\n", formatted)
        runner("formatStyle").build()
        assertEquals(formatted, file.readText())
        runner("verifyStyle").build()
        assertEquals(TaskOutcome.UP_TO_DATE, runner("verifyStyle").build().task(":verifyStyle")?.outcome)
        projectDir.resolve(".editorconfig").writeText("root = true\n\n[*.kt]\nindent_size = 4\n")
        assertEquals(TaskOutcome.SUCCESS, runner("verifyStyle").build().task(":verifyStyle")?.outcome)
        file.appendText("\nclass TaskHelper\n")
        runner("generateStyleBaseline").build()
        val baseline = projectDir.resolve("detekt-baseline.xml")
        val original = baseline.readText()
        assertTrue("EnterpriseNoiseName" in original)
        file.appendText("\nclass AnotherHelper\n")
        val failure = runner("generateStyleBaseline").buildAndFail()
        assertTrue("contains new debt" in failure.output)
        assertEquals(original, baseline.readText())
        assertTrue("EnterpriseNoiseName" in runner("verifyStyle").buildAndFail().output)
    }

    @Test
    fun verifyStylePassesOnCleanCodeAndFailsOnCustomReaktorViolations() {
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "sample-style"
            """.trimIndent(),
        )
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("dev.shibasis.dependeasy.style")
            }
            repositories {
                mavenCentral()
            }
            reaktorStyle {
                strict.set(true)
            }
            """.trimIndent(),
        )

        val srcDir = projectDir.resolve("src/main/kotlin/dev/example/sample").apply { mkdirs() }
        val cleanFile = srcDir.resolve("SampleBoard.kt")
        cleanFile.writeText(
            """
            package dev.example.sample

            sealed interface SamplePhase {
                data object Idle : SamplePhase
                data object Active : SamplePhase
            }

            class SampleBoard(
                val phase: SamplePhase = SamplePhase.Idle,
            )
            """.trimIndent() + "\n",
        )

        val passResult = gradleRunner()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("verifyStyle")
            .build()
        assertEquals(TaskOutcome.SUCCESS, passResult.task(":verifyStyle")?.outcome)

        val badFile = srcDir.resolve("BadHelper.kt")
        badFile.writeText(
            """
            package dev.example.sample

            data class BadState(
                val a: Boolean = false,
                val b: Boolean = false,
                val c: Boolean = false,
                val d: Boolean = false,
                val e: Boolean = false,
            )

            class TaskHelper {
                fun packed() { val x = 1; val y = 2 }
            }
            """.trimIndent() + "\n",
        )

        val failResult = gradleRunner()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("verifyStyle")
            .buildAndFail()
        assertTrue(failResult.output.contains("TooManyStateFlags"))
        assertTrue(failResult.output.contains("EnterpriseNoiseName"))
        assertTrue(failResult.output.contains("MultiStatementLine"))

        val baselineRefused = gradleRunner()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("generateStyleBaseline")
            .buildAndFail()
        assertTrue(baselineRefused.output.contains("strict style canary module"))
    }
}
