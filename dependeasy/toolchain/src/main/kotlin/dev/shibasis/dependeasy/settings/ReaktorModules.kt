package dev.shibasis.dependeasy.settings

import dev.shibasis.dependeasy.planes.ModuleGraph
import dev.shibasis.dependeasy.planes.ModuleProfile
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.initialization.Settings
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.work.DisableCachingByDefault

/**
 * Includes the local Reaktor build at [path] and substitutes both `dev.shibasis:*` and legacy
 * `dev.shibasis.reaktor:*` coordinates for every module declared in [ReaktorPlanes].
 */
fun Settings.includeReaktorBuild(path: String) {
    includeBuild(path) {
        dependencySubstitution {
            ReaktorPlanes.modules.forEach { placement ->
                val moduleName = placement.module
                substitute(module("dev.shibasis:$moduleName")).using(project(":$moduleName"))
                substitute(module("dev.shibasis.reaktor:$moduleName")).using(project(":$moduleName"))
            }
            substitute(module("dev.shibasis:reaktor")).using(project(":"))
        }
    }
}

/** Reject absent descriptors before Gradle can create empty projects or misleading accessors. */
fun Settings.includeReaktorModules(profile: ModuleProfile) {
    val problems = ReaktorPlanes.problems()
    check(problems.isEmpty()) { problems.joinToString("\n") }
    val selected = profile.select(ReaktorPlanes)
    if (profile == ModuleProfile.Core) check(selected.size <= 36) { "Core exceeds 36 modules" }
    selected.forEach { placement ->
        val module = placement.module
        val folder = ReaktorPlanes.placedDirectory(settingsDir, module)
        checkNotNull(folder) { "$module has no build script in ${placement.plane?.folder}/$module" }
        include(":$module")
        project(":$module").projectDir = folder
    }
    gradle.rootProject {
        val root = layout.projectDirectory
        val inventory = tasks.register<ModuleInventory>("moduleInventory") {
            group = "verification"
            description = "Verify the selected module closure and write its declared dependencies."
            selectedProfile.set(profile)
            if (profile == ModuleProfile.All) {
                val scripts = root.asFileTree.matching {
                    include("plane-*/*/build.gradle", "plane-*/*/build.gradle.kts")
                }
                val folders = scripts.elements.map { files ->
                    files.map { it.asFile.parentFile.relativeTo(root.asFile).invariantSeparatorsPath }.sorted()
                }
                directories.set(folders)
            }
            report.set(layout.buildDirectory.file("reports/modules/${profile.name.lowercase()}.tsv"))
        }
        tasks.register<VerifyPublicModules>("verifyPublicModules") {
            group = "verification"
            description = "Check every public module for a transitive dependency on private source."
            dependsOn(inventory)
            selectedProfile.set(profile)
            edges.set(inventory.flatMap { it.edges })
        }
    }
}

abstract class ModuleGraphTask : DefaultTask() {
    @get:Input abstract val edges: MapProperty<String, List<String>>

    @get:Input abstract val selectedProfile: Property<ModuleProfile>

    protected fun graph() = ModuleGraph(selectedProfile.get().select(ReaktorPlanes), edges.get())
}

@CacheableTask
abstract class ModuleInventory : ModuleGraphTask() {
    @get:OutputFile abstract val report: RegularFileProperty

    @get:Input abstract val directories: ListProperty<String>

    @TaskAction
    fun generate() {
        val target = report.get().asFile
        target.delete()
        if (selectedProfile.get() == ModuleProfile.All) {
            ModuleProfile.All.checkDirectories(ReaktorPlanes, directories.get())
        }
        val content = graph().inventory()
        target.parentFile.mkdirs()
        target.writeText(content)
        logger.lifecycle("Verified ${edges.get().size} modules in ${selectedProfile.get()}")
    }
}

@DisableCachingByDefault(because = "Checks the selected dependency graph without producing an artifact")
abstract class VerifyPublicModules : ModuleGraphTask() {
    @TaskAction
    fun verify() {
        check(selectedProfile.get() == ModuleProfile.All) { "Verify public exports with -Preaktor.modules=all" }
        val paths = graph().privatePaths()
        check(paths.isEmpty()) {
            paths.joinToString("\n", "Public modules require private source:\n") { it.joinToString(" -> ") }
        }
    }
}
