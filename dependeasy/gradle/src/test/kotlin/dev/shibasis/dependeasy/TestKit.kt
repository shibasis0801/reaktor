package dev.shibasis.dependeasy

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import java.io.Writer
import java.net.URI

internal fun gradleRunner(): GradleRunner = UnwatchedRunner(GradleRunner.create())

private class UnwatchedRunner(private val runner: GradleRunner) : GradleRunner() {
    init { runner.withArguments(NoWatch) }

    override fun withGradleVersion(versionNumber: String) = apply { runner.withGradleVersion(versionNumber) }
    override fun withGradleInstallation(installation: File) = apply { runner.withGradleInstallation(installation) }
    override fun withGradleDistribution(distribution: URI) = apply { runner.withGradleDistribution(distribution) }
    override fun withTestKitDir(testKitDir: File) = apply { runner.withTestKitDir(testKitDir) }
    override fun getProjectDir(): File? = runner.projectDir
    override fun withProjectDir(projectDir: File) = apply { runner.withProjectDir(projectDir) }
    override fun getArguments(): List<String> = runner.arguments
    override fun withArguments(arguments: List<String>) = apply { runner.withArguments(if (NoWatch in arguments) arguments else arguments + NoWatch) }
    override fun withArguments(vararg arguments: String) = withArguments(arguments.toList())
    override fun getPluginClasspath(): List<File> = runner.pluginClasspath
    override fun withPluginClasspath() = apply { runner.withPluginClasspath() }
    override fun withPluginClasspath(classpath: Iterable<File>) = apply { runner.withPluginClasspath(classpath) }
    override fun isDebug(): Boolean = runner.isDebug
    override fun withDebug(flag: Boolean) = apply { runner.withDebug(flag) }
    override fun getEnvironment(): Map<String, String>? = runner.environment
    override fun withEnvironment(environmentVariables: Map<String, String>?) = apply { runner.withEnvironment(environmentVariables) }
    override fun forwardStdOutput(writer: Writer) = apply { runner.forwardStdOutput(writer) }
    override fun forwardStdError(writer: Writer) = apply { runner.forwardStdError(writer) }
    override fun forwardOutput() = apply { runner.forwardOutput() }
    override fun build(): BuildResult = runner.build()
    override fun buildAndFail(): BuildResult = runner.buildAndFail()
    override fun run(): BuildResult = runner.run()

    private companion object {
        const val NoWatch = "--no-watch-fs"
    }
}

/** Test generated contracts against the consuming build identities without exporting those identities. */
internal val consumerNames: Regex by lazy {
    val workspace = File("../build.gradle.kts")
        .takeIf { File("../.dependeasy-ownership.json").isFile }
        ?.readText().orEmpty()
    val handles = Regex("""\bBuildHandle\(\s*"([^"]+)"\s*,\s*"([^"]+)"""")
    val names = handles.findAll(workspace).flatMap { match ->
        val (name, group) = match.destructured
        if (group.substringAfterLast('.') == name.lowercase() && group.count { it == '.' } == 1) {
            listOf(name, group)
        } else {
            listOf(group)
        }
    }
    val forbidden = names.toList() + listOf("example.consumer", "internal-example")
    Regex(forbidden.joinToString("|", transform = Regex::escape), RegexOption.IGNORE_CASE)
}
