package dev.shibasis.dependeasy.web

import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Vitest
import dev.shibasis.dependeasy.model.WebAsset
import dev.shibasis.dependeasy.model.web.Pnpm
import dev.shibasis.dependeasy.model.web.WebContract
import dev.shibasis.dependeasy.model.workspace.VerificationKernel
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.tasks.registeredTask
import dev.shibasis.dependeasy.toolchain.ToolchainVersions
import dev.shibasis.dependeasy.web.pnpm.CacheablePackageCommand
import dev.shibasis.dependeasy.web.pnpm.KarakumBindings
import dev.shibasis.dependeasy.web.pnpm.PackageCommand
import dev.shibasis.dependeasy.web.pnpm.PnpmWorkspace
import dev.shibasis.dependeasy.web.pnpm.WorkerTypes
import dev.shibasis.dependeasy.web.pnpm.WranglerDeploy
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.register

/** Common commands are declarative; arbitrary package commands keep the same input/output contract. */
class JavaScriptComponent internal constructor(private val project: Project, private val name: String, directory: Any) {
    private val directory = project.file(directory)
    private val workspace = PnpmWorkspace.get(project)
    private val runtime = JavaScriptRuntime(project)
    internal val contractLocation = project.layout.buildDirectory.file("dependeasy/web/$name.json")
    val contract = project.tasks.register<WebContractTask>("${name}WebContract") {
        group = "code generation"
        component.set(this@JavaScriptComponent.name)
        this.directory.set(this@JavaScriptComponent.directory)
        baseConfiguration.set(runtime.file("tsconfig/base.json"))
        packageManifests.from(this@JavaScriptComponent.directory.resolve("package.json"))
        mustRunAfter(project.rootProject.tasks.withType(dev.shibasis.dependeasy.workspace.PackageScriptsTask::class.java))
        contract.set(contractLocation)
        typeScriptConfiguration.set(project.layout.buildDirectory.file("dependeasy/web/${this@JavaScriptComponent.name}.tsconfig.json"))
    }
    init {
        val model = BuildWorkspace.get(project)
        model.reference(project, contract, OutputKind.GeneratedContract)
        runtime.output?.let { model.consume(project.node(contract), it) }
    }
    private val buildScriptTasks = mutableSetOf<String>()
    internal val sourceInputs = mutableListOf<Any>()
    internal val generatedOutputs = linkedSetOf<String>()
    private val commandKernel = JavaScriptCommandKernel(project, name, this.directory, this)
    val install = workspace.install
    val installation get() = project.rootProject.node(install)
    internal val prerequisites = mutableListOf<Any>(contract)
    internal val kotlinOutputs = mutableListOf<OutputHandle>()
    internal val consumedOutputs = mutableListOf<OutputHandle>()
    internal val commands = mutableListOf<NodeHandle>()
    fun packages(vararg outputs: OutputHandle, directory: String = ".") {
        require(outputs.all { it.kind in setOf(OutputKind.JavaScriptPackage, OutputKind.BrowserBundle) }) { "Declare JavaScript package sources or compiled outputs" }
        outputs.forEach { output ->
            if (output.kind == OutputKind.BrowserBundle) {
                if (consumedOutputs.any { it.nodeId == output.nodeId }) return@forEach
                consumedOutputs.add(output)
                val files = project.outputFiles(output)
                sourceInputs.add(files)
                prerequisites.add(files)
                commands.forEach { BuildWorkspace.get(project).consume(it, output) }
                return@forEach
            }
            BuildWorkspace.get(project).packageSources(project, this.directory.resolve(directory), output)
            if (consumedOutputs.any { it.nodeId == output.nodeId }) return@forEach
            consumedOutputs.add(output)
            val files = project.outputFiles(output)
            sourceInputs.add(files.asFileTree.matching {
                exclude("**/build/**", "**/node_modules/**", "**/dist/**", "**/.git/**", "**/.gradle/**", "**/.kotlin/**")
            })
            val manifests = project.providers.provider {
                files.files.filter { it.isDirectory }.map { it.resolve("package.json") }
            }
            contract.configure {
                packageContracts.from(files.filter { it.extension == "json" })
                packageManifests.from(manifests)
            }
            val model = BuildWorkspace.get(project)
            model.consume(project.node(contract), output)
            commands.forEach { model.consume(it, output) }
            workspace.packages(output, project)
        }
    }
    fun sources(vararg files: Any) { sourceInputs.addAll(files) }
    fun typeScriptPaths(vararg paths: Pair<String, List<String>>) { contract.configure { typeScriptPaths.putAll(paths.toMap()) } }
    fun assets(vararg paths: Pair<String, Any>) {
        val root = directory
        contract.configure { assets.putAll(paths.associate { it.first to project.file(it.second).relativeTo(root).invariantSeparatorsPath }) }
    }

    internal fun dependencyAssets(from: OutputHandle, paths: List<WebAsset>): org.gradle.api.provider.Provider<Map<String, java.io.File>> {
        require(from.kind in setOf(OutputKind.KotlinJsLibrary, OutputKind.WebResources, OutputKind.JavaScriptPackage)) { "Dependency assets need a library, source package or web resource output" }
        require(paths.all { !java.io.File(it.source).isAbsolute && ".." !in it.source.split('/') }) {
            "An asset path must stay within its published output"
        }
        val files = project.outputFiles(from)
        val kotlinLibrary = from.kind == OutputKind.KotlinJsLibrary
        val sourcePackage = from.kind == OutputKind.JavaScriptPackage
        val root = directory
        val locations = project.providers.provider {
            val published = files.files.let { candidates ->
                if (sourcePackage) candidates.single { it.isDirectory } else candidates.single()
            }
            val dependencies = if (kotlinLibrary) published.parentFile.resolve("node_modules") else published
            paths.associate { it.destination to dependencies.resolve(it.source) }
        }
        contract.configure {
            dependsOn(files)
            assets.putAll(locations.map { assets -> assets.mapValues { it.value.relativeTo(root).invariantSeparatorsPath } })
        }
        return locations
    }

    fun build(target: String, vararg projects: String,
              bundle: TaskProvider<out ProcessTask> = vite(),
              typecheck: TaskProvider<out org.gradle.api.Task> = types(*projects),
              checks: List<TaskProvider<out org.gradle.api.Task>> = emptyList(),
              generators: List<TaskProvider<out org.gradle.api.Task>> = emptyList()): NodeHandle {
        bundle.configure { dependsOn(generators); sourceFiles.from(generators) }
        val prerequisites = checks.map { project.node(it) }
        val types = project.node(typecheck).after(*prerequisites.toTypedArray())
        val result = BuildWorkspace.get(project).aggregate(project, target, NodeKind.ArtifactSet,
            listOf(project.node(bundle).after(types, *generators.map { project.node(it) }.toTypedArray())))
        val build = dev.shibasis.dependeasy.workspace.BuildWorkspace.get(project)
        if (project == project.rootProject) build.alias(project.rootDir, target, result)
        if (bundle.name !in buildScriptTasks) build.alias(directory, "build", result)
        return project.node(requireNotNull(result.task), OutputKind.BrowserBundle)
    }

    fun kotlinLibraries(vararg outputs: OutputHandle) {
        require(outputs.all { it.kind == OutputKind.KotlinJsLibrary })
        val producers = outputs.map(project::outputFiles)
        outputs.forEach { output ->
            val metadata = OutputHandle(output.dependency, output.build, output.projectPath, OutputKind.KotlinJsPackageMetadata, emptyList())
            workspace.packages(metadata, project)
            BuildWorkspace.get(project).packageSources(project, directory, metadata)
        }
        kotlinOutputs.addAll(outputs)
        sourceInputs.addAll(producers)
        prerequisites.addAll(producers)
        contract.configure { dependsOn(producers) }
        val manifests = project.providers.provider { producers.map { files -> files.files.map { it.resolve("package.json") } } }
        contract.configure { this.manifests.from(manifests) }
    }

    fun kotlinRuntime(output: OutputHandle) {
        kotlinLibraries(output)
        val files = project.outputFiles(output)
        val manifest = project.layout.file(project.providers.provider { files.singleFile.resolve("package.json") })
        contract.configure { runtimeManifest.set(manifest) }
    }

    internal fun script(script: String, output: String): TaskProvider<PackageCommand> = command(script, output, "run", script)
    internal fun generator(alias: PackageScript, script: String, output: String?, arguments: List<String> = emptyList()): TaskProvider<NodeGenerator> =
        commandKernel.register(NodeGenerator::class.java, alias.name, output, *arguments.toTypedArray()).also {
            it.configure {
                this.script.set(directory.resolve(script))
                executable.set(workspace.tools.node.map { it.asFile.absolutePath })
                toolVersion.set("node ${ToolchainVersions.Node}")
            }
        }
    fun tests(files: FileSet, after: NodeHandle): NodeHandle = project.node(check(files)).after(after)
    fun vite(output: String = "dist", excludedAssets: List<String> = emptyList()): TaskProvider<ViteBundle> {
        val ownership = ExternalFolders(project.rootDir)
        val target = directory.resolve(output).absoluteFile.normalize()
        val validated = ownership.resolve(ownership.identity(target, "Vite output"), "Vite output")
        require(!java.io.File(output).isAbsolute && validated == target && target != directory.canonicalFile) {
            "Vite output must be a declared directory"
        }
        return commandKernel.register(ViteBundle::class.java, "bundle", output, "exec", "vite", "build").also {
            it.configure { this.excludedAssets.set(excludedAssets) }
        }
    }
    fun types(vararg projects: String, generators: List<TaskProvider<out org.gradle.api.Task>> = emptyList()): TaskProvider<TypeScriptCheck> =
        commandKernel.register(TypeScriptCheck::class.java, "types", null, "exec", "node", "cli/typecheck.ts",
            "--projects", *(projects.toList().ifEmpty { listOf("tsconfig.json") }).toTypedArray()).also {
            it.configure { adapter.set(runtime.file("cli/typecheck.ts")); this.projects.set(projects.toList().ifEmpty { listOf("tsconfig.json") }); dependsOn(generators); sourceFiles.from(generators) }
            BuildWorkspace.get(project).connect(project.node(it), generators.map { generator -> project.node(generator) })
        }
    fun workerTypes(config: String = "wrangler.json", output: String = "worker-configuration.d.ts"): TaskProvider<WorkerTypes> =
        commandKernel.register(WorkerTypes::class.java, "workerTypes", null, "exec", "wrangler", "types", output, "--config", config, fileOutput = output)
            .also { it.configure { configuration.set(config); declarations.set(directory.resolve(output)); outputFiles.setFrom(emptyList<Any>()) } }
    fun check(policy: Vitest): TaskProvider<PackageCommand> {
        contract.configure { testPolicy.set(BuildModelReader.json.encodeToString(policy)) }
        return cacheableCommand("check", null, *Pnpm.vitest().toTypedArray()).also { it.configure { executionEffect.set(Effect.Verify) } }
    }
    internal fun check(files: FileSet, name: String = "check"): TaskProvider<PackageCommand> {
        require(files.paths.isNotEmpty()) { "Node tests need declared test paths" }
        return cacheableCommand(name, null, *Pnpm.tests(files.paths).toTypedArray()).also { it.configure { executionEffect.set(Effect.Verify) } }
    }
    fun bindings(config: String, output: String): TaskProvider<KarakumBindings> {
        project.pluginManager.apply("io.github.turansky.seskar")
        return commandKernel.register(KarakumBindings::class.java, "bindings", output, "exec", "karakum", "--config", config).also {
            it.configure { configuration.set(config) }
        }
    }

    internal fun migrations(node: NodeId): TaskProvider<dev.shibasis.dependeasy.cloudflare.D1Migration> =
        wrangler(dev.shibasis.dependeasy.cloudflare.D1Migration::class.java, "migrations", node).also {
            it.configure { sourceFiles.setFrom(project.fileTree(directory.resolve("migrations"))) }
        }

    internal fun secrets(node: NodeId): TaskProvider<dev.shibasis.dependeasy.cloudflare.WorkerSecrets> =
        wrangler(dev.shibasis.dependeasy.cloudflare.WorkerSecrets::class.java, "secrets", node)

    internal fun deploy(node: NodeId, vararg producers: Any): TaskProvider<WranglerDeploy> =
        wrangler(WranglerDeploy::class.java, "deploy", node).also {
            it.configure {
                val tasks = producers.map { if (it is NodeHandle) checkNotNull(it.task) else it }
                dependsOn(tasks)
                sourceFiles.from(tasks)
                outputs.upToDateWhen { false }
            }
        }

    internal fun <T : ProcessTask> wrangler(type: Class<T>, suffix: String, node: NodeId?, vararg arguments: String): TaskProvider<T> =
        commandKernel.register(type, suffix, null, *arguments, taskName = node?.name).also {
            it.configure {
                executable.set(Wrangler.Command)
                toolVersion.set("kernel sidecar")
            }
            BuildWorkspace.get(project).reference(project, it, null, HostRequirement(execution = ExecutionHost.Local))
        }

    /** A typecheck and optional checks form one Gradle verification entrypoint. */
    fun verify(target: String, vararg projects: String, checks: List<TaskProvider<out org.gradle.api.Task>> = emptyList(),
               generators: List<TaskProvider<out org.gradle.api.Task>> = emptyList()): NodeHandle {
        val types = types(*projects, generators = generators)
        val typecheck = project.node(types)
        val leaves = checks.map { project.node(it).after(typecheck) }.ifEmpty { listOf(typecheck) }
        val result = BuildWorkspace.get(project).aggregate(project, target, NodeKind.Verification, leaves)
        return result.also {
            verificationConsumer(checkNotNull(it.task))
        }
    }

    private fun verificationConsumer(task: TaskProvider<out org.gradle.api.Task>) {
        val completed = project.registeredTask(dev.shibasis.dependeasy.workspace.WorkspaceNodeTask::class.java, "typeScriptVerification") {
            val aggregate = project.tasks.register<dev.shibasis.dependeasy.workspace.WorkspaceNodeTask>("completeTypeScriptChecks") { bind(VerificationKernel) }
            project.publishOutput(OutputKind.VerificationResults, aggregate.flatMap { it.completionManifest },
                Verification.TypeScript, producer = aggregate)
            aggregate
        }
        completed.configure { dependsOn(task) }
        project.tasks.matching { it.name == org.gradle.language.base.plugins.LifecycleBasePlugin.CHECK_TASK_NAME }.configureEach { dependsOn(task) }
    }

    internal fun command(name: String, output: String?, vararg arguments: String): TaskProvider<PackageCommand> =
        commandKernel.register(PackageCommand::class.java, name, output, *arguments).also {
            if (arguments.take(2) == listOf("run", "build")) buildScriptTasks.add(it.name)
        }

    @Suppress("UNCHECKED_CAST")
    private fun cacheableCommand(name: String, output: String?, vararg arguments: String): TaskProvider<PackageCommand> =
        commandKernel.register(CacheablePackageCommand::class.java, name, output, *arguments) as TaskProvider<PackageCommand>

    /** Emit a package and make it available to this module's Kotlin/JS compilations. */
    fun library(target: String, config: String, output: String, kotlin: Boolean = false): Pair<NodeHandle, TaskProvider<TypeScriptCheck>> {
        val compile = commandKernel.register(TypeScriptCheck::class.java, "compile", output, "exec", "node", "cli/typecheck.ts",
            "--project", config).also { it.configure { adapter.set(runtime.file("cli/typecheck.ts")); emit.set(true); projects.set(listOf(config)) } }
        val result = BuildWorkspace.get(project).aggregate(project, target, NodeKind.Verification, listOf(project.node(compile)))
        return project.node(requireNotNull(result.task), OutputKind.BrowserBundle).also {
            if (kotlin) project.javascriptLibraryConsumer(checkNotNull(it.task))
            verificationConsumer(checkNotNull(it.task))
        } to compile
    }
}
