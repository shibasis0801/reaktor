package dev.shibasis.dependeasy.cloudflare

import dev.shibasis.dependeasy.components.componentRole
import dev.shibasis.dependeasy.configuration.option
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.BuildOption
import dev.shibasis.dependeasy.model.WorkerContract
import dev.shibasis.dependeasy.model.WorkerContractTests
import dev.shibasis.dependeasy.model.specs.Delivery
import dev.shibasis.dependeasy.model.testing.Coverage
import dev.shibasis.dependeasy.model.testing.Domain
import dev.shibasis.dependeasy.model.workers.FleetWorker
import dev.shibasis.dependeasy.model.workers.WorkerDeployment
import dev.shibasis.dependeasy.model.workers.WorkerFleetKernel
import dev.shibasis.dependeasy.model.workers.WorkerObservability
import dev.shibasis.dependeasy.model.workers.WorkerServiceBinding
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.verification.karateSuite
import dev.shibasis.dependeasy.web.JavaScriptComponent
import dev.shibasis.dependeasy.web.pnpm.PackageCommand
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import dev.shibasis.dependeasy.workspace.WorkspaceNodeTask
import dev.shibasis.dependeasy.workspace.declarationSite
import dev.shibasis.dependeasy.workspace.hasBuildDirectory
import dev.shibasis.dependeasy.workspace.hasBuildFile
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register
import java.io.File

class WorkerFleet internal constructor(
    private val project: Project,
    private val delivery: Delivery,
    private val prerequisites: List<OutputHandle>,
    private val contracts: WorkerContractTests?,
    private val packageAliases: Boolean,
) {
    private data class Declaration(val worker: FleetWorker, val directory: File, val prerequisites: List<OutputHandle>, val typescript: List<String>,
        val secretSources: Map<Environment, List<String>>, val site: SourceSite?, val standaloneEntry: Boolean)
    private val workers = linkedMapOf<String, Declaration>()
    private var observation: WorkerObservability? = null
    private val secretSources = linkedMapOf<Environment, List<String>>()
    private data class Migrations(val binding: String, val environments: List<Environment>, val site: SourceSite?)
    private val migrations = linkedMapOf<WorkerRef, Migrations>()
    fun migrations(worker: WorkerRef, binding: String, environments: List<Environment>) {
        require(environments.isNotEmpty() && environments.distinct().size == environments.size)
        require(binding.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
        require(migrations.putIfAbsent(worker, Migrations(binding, environments.toList(), project.declarationSite())) == null)
    }
    fun secrets(environment: Environment, vararg configFiles: String) {
        require(environment in environments) { "Secret environment is absent from the delivery declaration" }
        require(secretSources.putIfAbsent(environment, configFiles.toList()) == null) { "Secret sources are already declared" }
    }
    fun observability(resources: String, exporter: String, externalServices: List<ServiceRef> = emptyList()) {
        check(observation == null) { "Worker observability is already declared" }
        observation = WorkerObservability(resources, exporter, externalServices)
    }
    private val environments get() = delivery.environments
    private val environmentOption = BuildOption.string(GradleProtocol.EnvironmentOption)
    fun worker(ref: WorkerRef, deployments: List<WorkerDeployment>, vararg prerequisites: OutputHandle,
        typescript: List<String> = emptyList(), secretSources: Map<Environment, List<String>> = emptyMap(),
        configurationDirectory: String = ".", builtEntry: String? = null, standaloneEntry: Boolean = false) {
        require(!File(ref.directory).isAbsolute) { "Worker directories must be relative" }
        require(secretSources.keys.all { environment -> deployments.any { it.environment == environment } }) { "Secret sources need a declared Worker deployment" }
        require(!standaloneEntry || builtEntry == null) { "A standalone entry cannot use additional built modules" }
        require(workers.put(ref.name, Declaration(FleetWorker(ref, NodeId(project.rootProject.name, project.path, "deploy${ref.name.replaceFirstChar(Char::uppercaseChar)}"), deployments.toList(), configurationDirectory, builtEntry), project.rootProject.file(ref.directory), prerequisites.toList(), typescript.toList(), secretSources.mapValues { it.value.toList() }, project.declarationSite(), standaloneEntry)) == null) { "Duplicate worker: ${ref.name}" }
    }

    internal fun register(workspace: BuildWorkspace): NodeHandle {
        val fleetSpec = KernelSpec.WorkerFleet(delivery, workers.values.map { it.worker },
            FileSet(listOf(project.rootProject.relativePath(project.rootProject.layout.buildDirectory.file("dependeasy/contracts/cloudflare/fleet.json").get().asFile))), observation)
        val fleet = WorkerFleetKernel.plan(fleetSpec, ExternalFolders(project.rootDir))
        val records = fleet.workers
        migrations.forEach { (ref, migration) ->
            require(workers[ref.name]?.worker?.ref == ref) { "D1 migrations need a declared worker" }
            require(migration.environments.all { environment -> workers.getValue(ref.name).worker.deployments.any { it.environment == environment } })
        }
        val requestedEnvironment = project.option(environmentOption.copy(resolutionOrder = environmentOption.resolutionOrder - OptionSource.Default))
        val selectedName = requestedEnvironment.orElse(delivery.defaultEnvironment.name).get()
        val selectedEnvironment = environments.singleOrNull { it.name == selectedName } ?: delivery.defaultEnvironment
        val generate = project.tasks.register<WorkerFleetTask>("generateWorkerFleet") {
            group = "code generation"
            root.set(project.rootProject.layout.projectDirectory)
            declaration.set(BuildModelReader.json.encodeToString(fleetSpec))
            configurations.from(WorkerFleetKernel.configurationSources(fleetSpec).map(project.rootProject::file))
            finalConfigurations.from(WorkerFleetKernel.configurationOutputs(fleetSpec, fleet).map(project.rootProject::file))
            finalConfigurations.from(project.rootProject.file(WorkerFleetKernel.accountConfiguration(fleetSpec)))
            finalConfigurations.from(WorkerFleetKernel.observabilityOutputs(fleetSpec).map(project.rootProject::file))
            contract.set(project.rootProject.layout.buildDirectory.file("dependeasy/contracts/cloudflare/fleet.json"))
        }
        val generatedContract = KernelArtifact(generate.flatMap { it.contract }, project.node(generate, OutputKind.GeneratedContract))
        project.rootProject.plugins.withType(org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin::class.java) {
            val metadata = dev.shibasis.dependeasy.web.pnpm.PnpmWorkspace.get(project.rootProject).kotlinMetadata
            metadata.configure { workerFleet.set(generate.flatMap { it.contract }) }
            project.rootProject.node(metadata).consumes(generatedContract)
        }
        project.publishOutput(OutputKind.GeneratedContract, generate.flatMap { it.contract }, Contract.WorkerFleet, producer = generate)
        project.publishOutput(OutputKind.GeneratedContract, generate.map { it.finalConfigurations }, Contract.WorkerConfigurations, producer = generate)
        val nodes = linkedMapOf<String, NodeHandle>()
        val typechecks = mutableListOf<NodeHandle>()
        records.forEach { worker ->
            val name = worker.name
            val declaration = workers.getValue(name)
            val directory = declaration.directory
            val configurations = worker.configurations
            val paths = configurations.mapValues { project.rootProject.file(it.value).relativeTo(directory).invariantSeparatorsPath }
            val selected = if (selectedName in configurations) selectedEnvironment else delivery.defaultEnvironment
            val component = JavaScriptComponent(project, "${name}Worker", directory)
            val command = component.deploy(worker.node, producers = arrayOf(generate))
            command.configure {
                configuration.set(paths.getValue(selected.name))
                this.requestedEnvironment.set(requestedEnvironment)
                allowedEnvironments.set(configurations.keys.toList())
                sourceFiles.from(generate.map { it.finalConfigurations })
                this.declaration.set(BuildModelReader.json.encodeToString(declaration.worker))
                standaloneEntry.set(declaration.standaloneEntry)
                environmentName.set(selected.name)
                this.bindings.set(WorkerFleetKernel.bindings(fleetSpec, declaration.worker, selected).map { it.second.name })
                declaration.site?.let { extensions.add(SourceSite::class.java, "declarationSite", it) }
            }
            val logs = component.wrangler(PackageCommand::class.java, "logs", null, "tail")
            logs.configure {
                arguments.addAll("--config", paths.getValue(selected.name))
                dependsOn(generate)
                outputs.upToDateWhen { false }
            }
            val secretDeployment = declaration.worker.deployments.single { it.environment == selected }
            if (secretDeployment.secrets.isNotEmpty() || secretDeployment.retiredSecrets.isNotEmpty()) {
                val secrets = component.secrets(worker.node.copy(name = "${name}Secrets"))
                secrets.configure {
                    receiptFile.unset()
                    this.declaration.set(BuildModelReader.json.encodeToString(declaration.worker))
                    environmentName.set(selected.name)
                    configuration.set(paths.getValue(selected.name))
                    sourcePaths.set(secretSources[selected].orEmpty() + declaration.secretSources[selected].orEmpty())
                    sourceFiles.from(generate.map { it.finalConfigurations })
                    dependsOn(generate)
                    declaration.site?.let { extensions.add(SourceSite::class.java, "declarationSite", it) }
                }
                project.node(secrets).consumes(generatedContract)
            }
            val deployNode = project.node(command)
            migrations[declaration.worker.ref]?.let { database ->
                val environment = database.environments.firstOrNull { it.name == selectedName } ?: database.environments.first()
                val migration = component.migrations(worker.node.copy(name = "${name}Migrations"))
                migration.configure {
                    receiptFile.unset()
                    this.declaration.set(BuildModelReader.json.encodeToString(declaration.worker))
                    binding.set(database.binding)
                    environmentName.set(environment.name)
                    environments.set(database.environments.map { it.name })
                    configuration.set(paths.getValue(environment.name))
                    sourceFiles.from(generate.map { it.finalConfigurations }, project.fileTree(directory.resolve("migrations")) { include("*.sql") })
                    dependsOn(generate)
                    database.site?.let { extensions.add(SourceSite::class.java, "declarationSite", it) }
                }
                val node = project.node(migration).consumes(generatedContract)
                if (selectedName in database.environments.map { it.name }) deployNode.after(node)
                workspace.alias(directory, "migrations", node)
            }
            val outputs = prerequisites + declaration.prerequisites
            if (declaration.typescript.isNotEmpty()) {
                val types = component.types(*declaration.typescript.toTypedArray())
                types.configure {
                    sourceFiles.from(outputs.map(project::outputFiles))
                    declaration.site?.let { extensions.add(SourceSite::class.java, "declarationSite", it) }
                }
                val check = project.node(types)
                outputs.forEach { workspace.consume(check, it) }
                typechecks.add(check)
            }
            outputs.forEach { workspace.consume(deployNode, it) }
            nodes[name] = deployNode
            val tail = project.node(logs)
            if (packageAliases) {
                workspace.alias(directory, "deploy", deployNode)
                workspace.alias(directory, "logs", tail)
                workspace.alias(project.rootDir, "logs${name.replaceFirstChar(Char::uppercaseChar)}", tail)
                workspace.alias(project.rootDir, "deploy${name.replaceFirstChar(Char::uppercaseChar)}", deployNode)
            }
        }
        val typeChecks = typechecks.takeIf { it.isNotEmpty() }?.let {
            workspace.aggregate(project, "checkWorkerTypes", NodeKind.Verification, it)
        }
        var verification = typeChecks
        contracts?.let { contracts ->
            val contractEnvironment = contracts.target?.environment ?: selectedEnvironment
            require(contractEnvironment in environments) { "Unknown worker contract environment ${contractEnvironment.name}" }
            if (contracts.target == null) require(environments.any { it.name == selectedName }) { "Unknown worker environment $selectedName" }
            val groups = linkedMapOf<WorkerContract, MutableList<NodeHandle>>()
            records.filter { contractEnvironment.name in it.configurations }.forEach { worker ->
                val target = project.rootProject.file(worker.directory).name
                val directory = "${contracts.testsDirectory}/$target/karate"
                if (!project.rootProject.hasBuildDirectory(project.rootProject.file(directory))) return@forEach
                val modes = linkedMapOf(WorkerContract.Auth to emptyList<String>(), WorkerContract.Smoke to listOf("@smoke"))
                if (project.rootProject.hasBuildFile(project.rootProject.file("$directory/behaviour.feature"))) modes[WorkerContract.Behaviour] = listOf("@behaviour")
                if (project.rootProject.hasBuildFile(project.rootProject.file("$directory/public.feature"))) modes[WorkerContract.Public] = emptyList()
                modes.forEach { (mode, tags) ->
                    val name = "karate" + target.replaceFirstChar(Char::uppercaseChar) + mode.name
                    val suite = project.karateSuite(name, if (mode == WorkerContract.Public) "$directory/public.feature" else directory, contracts.configuration, tags,
                        listOfNotNull(contracts.environmentFiles[contractEnvironment]), contracts.optionalEnvironmentFiles,
                        environment = contracts.environment[contractEnvironment].orEmpty(), target = contracts.target)
                        .consumes(generatedContract).covers(Coverage(Domain.Worker, system = target))
                    val alias = if (mode == WorkerContract.Smoke) "karate:$target:auth:smoke" else "karate:$target:${mode.name.lowercase()}"
                    workspace.alias(project.rootDir, alias, suite)
                    groups.getOrPut(mode) { mutableListOf() }.add(suite)
                }
            }
            groups.forEach { (mode, suites) ->
                val suite = workspace.aggregate(project, "workerKarate" + mode.name, NodeKind.Verification,
                    if (mode == WorkerContract.Behaviour) suites + listOfNotNull(typeChecks) else suites)
                if (mode == WorkerContract.Behaviour) verification = suite
                val suffix = if (mode == WorkerContract.Auth) "" else ":${mode.name.lowercase()}"
                workspace.alias(project.rootDir, "test:workers:karate$suffix", suite)
                project.publishOutput(OutputKind.VerificationResults, requireNotNull(suite.task).flatMap { (it as WorkspaceNodeTask).completionManifest }, mode, producer = suite.task)
            }
        }
        verification?.let { checks ->
            project.componentRole(Workspace.Verify, checks)
            project.tasks.named(org.gradle.language.base.plugins.LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(requireNotNull(checks.task)) }
        }
        workers.forEach { (name, declaration) ->
            val bindings = (declaration.worker.deployments.singleOrNull { it.environment == selectedEnvironment }
                ?: declaration.worker.deployments.single { it.environment == delivery.defaultEnvironment }).bindings
            workspace.order(nodes.getValue(name), bindings.filterIsInstance<WorkerServiceBinding.Worker>()
                .map { it.target.name }.filter { it != name }.map(nodes::getValue))
        }
        project.tasks.named(org.gradle.language.base.plugins.LifecycleBasePlugin.ASSEMBLE_TASK_NAME) { dependsOn(generate) }
        return workspace.aggregate(project, "deployWorkers", NodeKind.Deploy,
            records.filter { selectedEnvironment.name in it.configurations }.map { nodes.getValue(it.name) }).also {
            project.componentRole(Workspace.Deploy, it)
            if (packageAliases) workspace.alias(project.rootDir, "deployWorkers", it)
        }
    }
}
