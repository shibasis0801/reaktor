package dev.shibasis.dependeasy.plugins.style

import dev.shibasis.dependeasy.model.style.StyleDebt
import dev.shibasis.dependeasy.plugins.ReaktorStyleExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.work.DisableCachingByDefault
import java.io.File

internal fun Project.styleRatchet(extension: ReaktorStyleExtension) = tasks.register<VerifyStyleRatchet>(
    "verifyStyleRatchet",
) {
    group = "verification"
    description = "Reject new baseline entries and broad suppressions against the selected Git revision."
    moduleDirectory.set(layout.projectDirectory)
    revision.set(providers.gradleProperty("dependeasy.styleBase").orElse("HEAD"))
    baseline.set(extension.baselineFile)
    structure.set(extension.structureBaselineFile)
}

/** Git state is read on each invocation so a moved reference cannot reuse a previous pass. */
@DisableCachingByDefault(because = "Compares the working tree with a Git revision")
abstract class VerifyStyleRatchet : DefaultTask() {
    @get:Input abstract val revision: Property<String>

    @get:Internal abstract val moduleDirectory: DirectoryProperty

    @get:Internal abstract val baseline: RegularFileProperty

    @get:Internal abstract val structure: RegularFileProperty

    private val directory get() = moduleDirectory.get().asFile

    @TaskAction
    fun verify() {
        val base = git("rev-parse", "--verify", "--end-of-options", "${revision.get()}^{commit}").trim()
        val tracked = git("ls-tree", "-r", "-z", "--name-only", base, "--", ".").paths()
        fun original(path: String) = if (path in tracked) git("show", "$base:./$path") else null
        fun compare(file: File, entries: (String?) -> Set<String>): Set<String> {
            val path = file.relativeTo(directory).invariantSeparatorsPath
            require(!path.startsWith("../")) { "Style baseline must be inside the module" }
            val before = entries(original(path))
            val after = entries(file.takeIf(File::isFile)?.readText())
            StyleDebt.checkGrowth(path, before, after)
            logger.lifecycle("$path: ${before.size} -> ${after.size}, 0 added")
            return after
        }
        compare(baseline.get().asFile, StyleDebt::detekt)
        val exceptions = compare(structure.get().asFile, StyleDebt::structure)
        val changed = git("diff", "--relative", "--name-only", "-z", "--no-renames", base, "--", "src").paths()
        val added = git("ls-files", "--others", "--exclude-standard", "-z", "--", "src").paths()
        val changes = (changed + added).filter { it.endsWith(".kt") }.map { path ->
            val before = original(path).orEmpty()
            val after = directory.resolve(path).takeIf(File::isFile)?.readText().orEmpty()
            StyleDebt.checkGrowth(path, StyleDebt.broadSuppressions(before), StyleDebt.broadSuppressions(after))
            before to after
        }
        StyleDebt.checkPackages(exceptions, changes)
    }

    private fun String.paths() = split('\u0000').filter(String::isNotEmpty).toSet()

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments)
            .directory(directory)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        val content = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Cannot compare style debt against ${revision.get()} in ${directory.name}" }
        return content
    }
}
