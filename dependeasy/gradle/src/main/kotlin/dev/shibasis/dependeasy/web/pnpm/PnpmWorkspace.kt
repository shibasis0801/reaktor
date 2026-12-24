package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.handles.node
import dev.shibasis.dependeasy.handles.outputFiles
import dev.shibasis.dependeasy.handles.publishOutput
import dev.shibasis.dependeasy.model.ExecutionHost
import dev.shibasis.dependeasy.model.HostRequirement
import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.toolchain.JavaScriptTools
import dev.shibasis.dependeasy.toolchain.ToolchainVersions
import dev.shibasis.dependeasy.web.JavaScriptRuntime
import dev.shibasis.dependeasy.workspace.dependeasyDirectoryOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.TaskProvider
import java.io.File

internal abstract class PnpmPackageInventory : ValueSource<Map<File, String?>, PnpmPackageInventory.Parameters>, org.gradle.api.Describable {
    override fun getDisplayName(): String = "Pnpm linked package inventory"
    interface Parameters : ValueSourceParameters {
        val manifests: ConfigurableFileCollection
    }
    override fun obtain(): Map<File, String?> = linkedPackageInputs(parameters.manifests.files).associateWith { file ->
        if (file.isFile && file.name == "package.json")
            Json.parseToJsonElement(file.readText()).jsonObject["name"]?.jsonPrimitive?.content else null
    }
}

/** A repository owns one lockfile and installation, including its Kotlin-generated packages. */
class PnpmWorkspace private constructor(private val project: Project) {
    val directory: File = project.rootDir
    internal val runtimeDirectory: File = if (project.gradle.includedBuilds.any { it.name == dev.shibasis.dependeasy.handles.Reaktor.build.name })
        project.outputFiles(dev.shibasis.dependeasy.handles.output(dev.shibasis.dependeasy.handles.Reaktor.build, OutputKind.JavaScriptRuntime)).singleFile
        else project.dependeasyDirectoryOrNull()?.resolve("javascript") ?: directory.resolve("dependeasy/javascript")
    val tools = JavaScriptTools.get(project)
    internal val kotlinMetadata: TaskProvider<KotlinWorkspaceMetadata> by lazy {
        project.tasks.register("syncKotlinPnpmMetadata", KotlinWorkspaceMetadata::class.java)
    }
    val manifests = workspaceManifests(project)
    private val packageInputs = project.providers.of(PnpmPackageInventory::class.java) { parameters.manifests.from(manifests) }
    internal fun localPackages(): Map<String, File> =
        packageInputs.get().entries.sortedBy { it.key.invariantSeparatorsPath.contains("/build/") }
            .mapNotNull { (file, name) -> name?.let { it to file.parentFile } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.first() }
    private fun <T : ProcessTask> command(name: String, detail: String, type: Class<T>, root: File, sources: List<Any>, vararg args: String): TaskProvider<T> =
        project.tasks.register(name, type) {
            group = "dependeasy"
            description = detail
            dependsOn(tools.nodeSetup, tools.pnpmSetup)
            workingDirectory.set(root)
            executable.set(tools.pnpm.map { it.asFile.absolutePath })
            environment.putAll(tools.environment)
            arguments.set(args.toList())
            toolVersion.set("pnpm ${ToolchainVersions.Pnpm} / node ${ToolchainVersions.Node}")
            sourceFiles.from(sources)
            sourceFiles.from(root.resolve("pnpm-lock.yaml"), root.resolve("pnpm-workspace.yaml"), root.resolve(".npmrc"))
        }
    private val workspaceSources: List<Any> = listOf(manifests, packageInputs.map { inputs -> inputs.keys.filterNot {
        it.invariantSeparatorsPath.contains("/${KotlinPackageExport.RelativeDirectory}/")
    } })
    val install = command("pnpmInstall", "Install the repository workspace from its frozen pnpm lockfile",
        PnpmInstallTask::class.java, directory, workspaceSources, "install", "--frozen-lockfile").also {
        it.configure {
            packageManifests.from(manifests)
            outputFiles.from(directory.resolve("node_modules/.modules.yaml"))
            val modules = directory.resolve("node_modules")
            outputs.upToDateWhen { modules.isDirectory }
        }
    }
    val updateLockfile = command("pnpmLock", "Explicitly update the workspace lockfile after Kotlin package metadata",
        PnpmLock::class.java, directory, workspaceSources, "install", "--lockfile-only", "--ignore-scripts").also {
        it.configure {
            outputFiles.from(directory.resolve("pnpm-lock.yaml"))
            outputs.upToDateWhen { false }
        }
    }
    private val runtimeManifest = runtimeDirectory.resolve("package.json")
    private val runtimeInstall = if (project.name == dev.shibasis.dependeasy.handles.Reaktor.build.name)
        command("pnpmInstallRuntime", "Install dependeasy's JavaScript runtime from its own frozen pnpm lockfile",
            PnpmInstallTask::class.java, runtimeDirectory, listOf(runtimeManifest), "install", "--frozen-lockfile", "--ignore-workspace").also {
            it.configure {
                packageManifests.from(runtimeManifest)
                outputFiles.from(runtimeDirectory.resolve("node_modules/.modules.yaml"))
                val modules = runtimeDirectory.resolve("node_modules")
                outputs.upToDateWhen { modules.isDirectory }
            }
        } else null
    private val runtimeLockfile = if (project.name == dev.shibasis.dependeasy.handles.Reaktor.build.name)
        command("pnpmLockRuntime", "Explicitly update dependeasy's JavaScript runtime lockfile, on this machine",
            PnpmLock::class.java, runtimeDirectory, listOf(runtimeManifest), "install", "--lockfile-only", "--ignore-scripts", "--ignore-workspace").also {
            it.configure {
                outputFiles.from(runtimeDirectory.resolve("pnpm-lock.yaml"))
                outputs.upToDateWhen { false }
            }
        } else null

    init {
        install.configure { mustRunAfter(updateLockfile); lockTask.set(taskPath(updateLockfile)) }
        val model = dev.shibasis.dependeasy.workspace.BuildWorkspace.get(project)
        model.reference(project, install, OutputKind.JavaScriptInstallation)
        model.reference(project, updateLockfile, OutputKind.GeneratedContract)
        model.reference(project, tools.nodeSetup, null)
        model.reference(project, tools.pnpmSetup, null)
        project.publishOutput(OutputKind.JavaScriptInstallation,
            directory.resolve("node_modules/.modules.yaml"), producer = install)
        if (project.gradle.includedBuilds.any { it.name == dev.shibasis.dependeasy.handles.Reaktor.build.name }) {
            packages(dev.shibasis.dependeasy.handles.output(dev.shibasis.dependeasy.handles.Reaktor.build, OutputKind.JavaScriptPackage))
        }
        if (runtimeInstall != null && runtimeLockfile != null) {
            runtimeInstall.configure { mustRunAfter(runtimeLockfile); lockTask.set(taskPath(runtimeLockfile)) }
            install.configure { dependsOn(runtimeInstall) }
            model.reference(project, runtimeInstall, null)
            model.reference(project, runtimeLockfile, OutputKind.GeneratedContract, HostRequirement(execution = ExecutionHost.Local))
            project.publishOutput(OutputKind.JavaScriptRuntime, runtimeDirectory, producer = runtimeInstall)
        }
    }

    private fun taskPath(task: TaskProvider<*>) = "${project.gradle.buildPath.trimEnd(':')}:${task.name}"

    internal fun packages(output: dev.shibasis.dependeasy.handles.OutputHandle, owner: Project = project) {
        val model = dev.shibasis.dependeasy.workspace.BuildWorkspace.get(project)
        model.packageSources(owner, directory, output)
        model.consume(project.node(install), output)
        model.consume(project.node(updateLockfile), output)
    }

    companion object {
        fun get(project: Project): PnpmWorkspace = project.rootProject.run {
            extensions.findByType(PnpmWorkspace::class.java) ?: PnpmWorkspace(this).also { extensions.add("dependeasyPnpmWorkspace", it) }
        }
    }
}
