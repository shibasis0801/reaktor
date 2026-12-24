package dev.shibasis.dependeasy.verification

import dev.shibasis.dependeasy.model.codegen.ApiDumpKernel
import dev.shibasis.dependeasy.model.workspace.ModuleEdge
import dev.shibasis.dependeasy.model.workspace.PlacementKernel
import dev.shibasis.dependeasy.native.nativeConfigurationOrNull
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.ProjectDirectoryInputs
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.settings.ModuleInventory
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.register
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

@DisableCachingByDefault(because = "Verification has no output artifact to cache")
abstract class PlacementCheck : DefaultTask() {
    @get:Input abstract val module: Property<String>
    @get:Input abstract val edges: ListProperty<String>
    @get:Input abstract val privateGroups: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val apiFiles: ConfigurableFileCollection
    @get:OutputFile abstract val resultFile: RegularFileProperty

    init {
        resultFile.convention(project.layout.buildDirectory.file("dependeasy/checks/$name.txt"))
    }

    @TaskAction
    fun verify() {
        val table = with(ReaktorPlanes) {
            PlaneTable(
                build = build,
                group = group,
                modules = modules,
                baseline = baseline,
                exempt = exempt,
                moduleExemptions = moduleExemptions,
                privateGroups = this@PlacementCheck.privateGroups.get().toSet(),
            )
        }
        PlacementKernel.verify(table, module.get(), edges.get().map(ModuleEdge::parse),
            !apiFiles.isEmpty, resultFile.get().asFile, { logger.lifecycle(it) }, { logger.warn(it) })
    }
}

@DisableCachingByDefault(because = "Verification has no output artifact to cache")
abstract class ApiAdditionsCheck : DefaultTask() {
    @get:Input abstract val module: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val reference: ConfigurableFileCollection
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val actual: ConfigurableFileCollection
    @get:OutputFile abstract val resultFile: RegularFileProperty

    init {
        resultFile.convention(project.layout.buildDirectory.file("dependeasy/checks/$name.txt"))
    }

    @TaskAction fun verify() = ApiDumpKernel.verify(module.get(), reference.texts(), actual.texts(), resultFile.get().asFile) {
        logger.lifecycle(it)
    }
}

private object KotlinAbiDump {
    const val Task = "internalDumpKotlinAbi"
    const val Directory = "kotlin/abi"
}

private fun FileCollection.texts(): Map<String, String> = buildMap {
    asFileTree.visit { if (!isDirectory) put(relativePath.pathString, file.readText()) }
}

internal fun Project.modulePlacement() {
    if (rootProject.name != ReaktorPlanes.build) return
    val placement = ReaktorPlanes.placement(name) ?: return
    val dependencies = provider { inventoryEdges() }
    rootProject.tasks.withType(ModuleInventory::class.java).configureEach {
        edges.put(placement.module, dependencies)
    }
    val check = tasks.register<PlacementCheck>("verifyPlacement") {
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        description = "Checks this module's dependencies against the plane rule, visibility and stage of PLANES.md."
        module.set(placement.module)
        privateGroups.set(workspaceGroups())
        edges.set(provider { declaredEdges() })
    }
    tasks.matching { it.name == LifecycleBasePlugin.CHECK_TASK_NAME }.configureEach { dependsOn(check) }
    if (placement.stage == Stage.Experimental) return
    listOf("org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.jvm").forEach { plugin ->
        pluginManager.withPlugin(plugin) { apiValidation(placement, check) }
    }
}

/** Keep consumer identities in the owning workspace. Standalone builds may supply additional groups. */
private fun Project.workspaceGroups(): Provider<List<String>> {
    val owner = rootProject.layout.projectDirectory.dir("..")
    val script = if (owner.file(".dependeasy-ownership.json").asFile.isFile) {
        providers.fileContents(owner.file("build.gradle.kts")).asText
    } else {
        providers.provider { "" }
    }
    return providers.gradleProperty("dependeasy.privateGroups").orElse("").zip(script) { configured, workspace ->
        val handles = Regex("""\bBuildHandle\(\s*"[^"]+"\s*,\s*"([^"]+)"""")
        val groups = handles.findAll(workspace).map { it.groupValues[1] }.toList()
        (configured.split(',') + groups).map(String::trim).filter(String::isNotEmpty).distinct().sorted()
    }
}

private fun Project.inventoryEdges(): List<String> {
    val tooling = configurations.names.filter { it.startsWith("ksp") || it.endsWith("CompilerPluginClasspath") }
    val declared = (dependencyBuckets() + tooling).mapNotNull(configurations::findByName).flatMap { configuration ->
        configuration.dependencies.mapNotNull { dependency ->
            when {
                dependency is ProjectDependency -> dependency.path.removePrefix(":")
                dependency.group != ReaktorPlanes.group -> null
                dependency.name.startsWith("reaktor-") || ReaktorPlanes.placement(dependency.name) != null ->
                    dependency.name
                else -> null
            }
        }
    }
    val native = nativeConfigurationOrNull?.resolvedModules.orEmpty().map { it.name }
    val directories = ProjectDirectoryInputs.modules(buildFile.readText())
    return (declared + native + directories).filterNot { it == name }.distinct().sorted()
}

private fun Project.declaredEdges(): List<String> = dependencyBuckets().mapNotNull(configurations::findByName).flatMap { configuration ->
    configuration.dependencies.mapNotNull { dependency ->
        when (dependency) {
            is ProjectDependency -> dependency.path.substringAfterLast(':')
            is ExternalModuleDependency -> "${dependency.group}:${dependency.name}"
            else -> null
        }?.let { ModuleEdge(it, configuration.name).toString() }
    }
}.distinct().sorted()

private fun Project.dependencyBuckets(): Set<String> = buildSet {
    extensions.findByType(KotlinProjectExtension::class.java)?.sourceSets?.forEach {
        addAll(listOf(it.apiConfigurationName, it.implementationConfigurationName, it.compileOnlyConfigurationName, it.runtimeOnlyConfigurationName))
    }
    extensions.findByType(SourceSetContainer::class.java)?.forEach {
        addAll(listOf(it.apiConfigurationName, it.implementationConfigurationName, it.compileOnlyConfigurationName,
            it.compileOnlyApiConfigurationName, it.runtimeOnlyConfigurationName))
    }
}

@OptIn(ExperimentalAbiValidation::class)
private fun Project.apiValidation(placement: Placement, check: TaskProvider<PlacementCheck>) {
    val abi = extensions.getByType(KotlinProjectExtension::class.java).abiValidation
    check.configure { apiFiles.from(abi.referenceDumpDir.asFileTree.matching { include("**/*.api") }) }
    val verification = if (placement.stage == Stage.Stable) provider { abi.checkTaskProvider.get() }
    else tasks.register<ApiAdditionsCheck>("verifyApiAdditions") {
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        description = "Checks that this beta module's API only grows against its api folder."
        module.set(placement.module)
        reference.from(abi.referenceDumpDir)
        actual.from(layout.buildDirectory.dir(KotlinAbiDump.Directory))
        dependsOn(KotlinAbiDump.Task)
    }
    tasks.matching { it.name == LifecycleBasePlugin.CHECK_TASK_NAME }.configureEach { dependsOn(verification) }
}
