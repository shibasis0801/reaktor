package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.configuration.BuildOptionSource
import dev.shibasis.dependeasy.configuration.ResolvedOption
import dev.shibasis.dependeasy.model.BuildOption
import dev.shibasis.dependeasy.model.OptionSource
import dev.shibasis.dependeasy.toolchain.BuildLibraries
import dev.shibasis.dependeasy.toolchain.GradlePlugins
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToolchainTest {
    @Test
    fun buildOptionSourceResolvesRootPropertiesAndRedactsSensitiveValues() {
        val project = ProjectBuilder.builder().build()
        val rootDir = project.projectDir
        rootDir.resolve("gradle.properties").writeText("sample.secret=super-secret-value\nsample.count=42\n")

        val countOption = BuildOption.integer(
            name = "sample.count",
            default = 7,
        ).copy(resolutionOrder = listOf(OptionSource.RootGradleProperties, OptionSource.Default))
        val secretOption = BuildOption.string(
            name = "sample.secret",
            default = "",
            sensitive = true,
        ).copy(resolutionOrder = listOf(OptionSource.RootGradleProperties, OptionSource.Default))

        val resolvedCount = project.providers.of(BuildOptionSource::class.java) {
            parameters.option.set(countOption)
            parameters.root.set(rootDir)
            parameters.userHome.set(project.gradle.gradleUserHomeDir)
            parameters.commandLine.set(emptyMap())
        }.get() as ResolvedOption<*>

        val resolvedSecret = project.providers.of(BuildOptionSource::class.java) {
            parameters.option.set(secretOption)
            parameters.root.set(rootDir)
            parameters.userHome.set(project.gradle.gradleUserHomeDir)
            parameters.commandLine.set(emptyMap())
        }.get() as ResolvedOption<*>

        assertEquals(42, resolvedCount.value)
        assertEquals(OptionSource.RootGradleProperties, resolvedCount.evidence.source)
        assertEquals("super-secret-value", resolvedSecret.value)
        assertEquals("<redacted>", resolvedSecret.evidence.value)
        assertTrue(resolvedSecret.evidence.sensitive)
    }

    @Test
    fun toolchainVersionCatalogConstantsAreNonBlank() {
        assertTrue(GradlePlugins.Kotlin.isNotBlank())
        assertTrue(GradlePlugins.Agp.isNotBlank())
        assertTrue(BuildLibraries.Serialization.isNotBlank())
    }
}
