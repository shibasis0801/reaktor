package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.workspace.GradlePlan
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.model.workspace.GradleRequest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

internal data class PreparedGradleBuild(
    val argv: List<String>, val seal: ProcessDefinitionSeal, val plan: GradlePlan,
    val artifacts: List<ArtifactExpectation>, val facts: List<String>,
)

internal class GradleBuildPlanner {
    fun prepare(root: File, wrapper: String, node: Node, arguments: List<String>,
                seal: ProcessDefinitionSeal, redactions: Set<String>, environment: Map<String, String>,
                sensitiveEnvironmentKeys: Set<String>, reviewedPlan: GradlePlan? = null): PreparedGradleBuild {
        val properties = arguments.filter { it.startsWith("-P") }
        val admissionCommand = GradleAdmissionAssets.resolve(root, environment)
        val adapter = admissionCommand.adapter
        val routingFiles = listOf("gradle-lease", "remote-dev", "remote_build.py", "cluster_locations.py",
            "remote_retention.py", "workspace_storage.py", "build_control.py", "hosts_contract.py")
            .map { adapter.parentFile.resolve(it) }.filter(File::isFile)
        val admission = ArtifactExpectation("gradle-admission")
        val composite = ExternalFolders(root).compositeRoot() == root.canonicalFile
        fun launch(tasks: List<String>): List<String> = admissionCommand.launch(root, listOf(wrapper), composite, tasks)
        val previous = if (reviewedPlan == null) BuildModelReader.readAllowingStale(root) else BuildModelReader.read(root)
        fun gradle(tasks: List<String>, definitions: ProcessDefinitionSeal, failure: String) = runBlocking {
            SupervisedProcessExecutor().use { executor ->
                val prepared = AdHocProcessPlan.create(launch(tasks.filterNot { it.startsWith("-") }) + tasks + properties + "--console=plain", root, TaskId(node.id.toString()),
                    SafetyPolicy(SafetyClass.LocalArtifactWrite), redactions = redactions,
                    definitionSeal = ProcessDefinitionSeal.capture(definitions.files + routingFiles, definitions.directories),
                    artifacts = listOf(admission), environment = environment, sensitiveEnvironmentKeys = sensitiveEnvironmentKeys)
                val handle = executor.start(prepared)
                val tail = StringBuilder()
                val collector = launch { handle.events.collect { event ->
                    if (event is RunEvent.Output) {
                        tail.append(event.text).append('\n')
                        if (tail.length > 8192) tail.delete(0, tail.length - 8192)
                    }
                } }
                val completed = handle.await(); collector.join()
                check(completed.status == RunStatus.Succeeded) { "$failure: " +
                    (completed.failure?.message.orEmpty() + "\n" + tail.toString()).takeLast(8192) }
            }
        }
        fun write(value: GradleRequest): File {
            val text = BuildModelReader.json.encodeToString(value) + "\n"
            val path = root.resolve(GradleProtocol.RequestDirectory).toPath()
            require(path.toFile().canonicalFile.toPath() == path.toAbsolutePath().normalize()) { "Gradle request path escapes its owner" }
            Files.createDirectories(path)
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            val file = path.resolve(BuildModelReader.digest(text) + ".json")
            if (!Files.exists(file)) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                Files.writeString(file, text)
            }
            require(Files.readString(file) == text && !Files.isSymbolicLink(file)) { "Gradle request content changed" }
            return file.toFile()
        }
        // PlanTask already depends on model export and validates its digest before selecting tasks.
        // A stale catalog or explicit context still needs the separate refresh handshake.
        val localEnvironment = environment.all { (name, value) ->
            name in setOf("PATH", "REMOTE_DEV_STATE") || name == "REAKTOR_ENVIRONMENT" && value == "local"
        }
        val changedEnvironment = previous.declarations.any { declaration ->
            val option = declaration.option ?: return@any false
            val name = option.environment ?: option.name
            val value = environment[name] ?: System.getenv(name)
            if (option.source == OptionSource.Environment) option.sensitive || value != option.value
            else value != null && value != option.value
        }
        val refresh = reviewedPlan == null && (properties.isNotEmpty() || !localEnvironment || changedEnvironment ||
            sensitiveEnvironmentKeys.isNotEmpty() || BuildModelReader.changedDeclarations(root, previous).isNotEmpty())
        if (refresh) {
            val routing = write(GradleRequest(node = node.id, declaredAt = node.declaredAt,
                modelDigest = BuildModelReader.digest(BuildModelReader.encode(previous)), arguments = arguments))
            gradle(listOf(GradleProtocol.ExportTask, "-P${GradleProtocol.RequestOption}=${routing.absolutePath}"),
                ProcessDefinitionSeal.capture(seal.files + routing, seal.directories),
                "Exporting the build model for the requested context failed")
        }
        val model = if (reviewedPlan == null) BuildModelReader.readAllowingStale(root) else previous
        val current = requireNotNull(model.nodes.singleOrNull { it.id == node.id }) {
            "${node.id} is no longer declared in the build; refresh the catalog"
        }
        val context = properties.singleOrNull { it.startsWith("-P${GradleProtocol.EnvironmentOption}=") }?.substringAfter('=')
        val sourceInputs = previous.declarations.filterNot { it.kind == DeclarationInputKind.Option }
        val contextOnly = context != null && node.environments.any { it.name == context } &&
            previous.nodes.singleOrNull { it.id == node.id } == node && sourceInputs.isNotEmpty() &&
            sourceInputs == model.declarations.filterNot { it.kind == DeclarationInputKind.Option } &&
            current.copy(kernel = current.kernel?.copy(spec = node.kernel?.spec), bindings = node.bindings) == node
        require(current == node || contextOnly) {
            "The declaration of ${node.id} changed" + (current.declaredAt?.let { " at ${it.build}/${it.file}:${it.line}" } ?: "") +
                " since the catalog was read; refresh the catalog"
        }
        val request = GradleRequest(node = node.id, declaredAt = node.declaredAt,
            modelDigest = BuildModelReader.digest(BuildModelReader.encode(model)), arguments = arguments)
        val contract = write(request)
        require(reviewedPlan == null || reviewedPlan.node == node.id && reviewedPlan.modelDigest == request.modelDigest &&
            reviewedPlan.requestDigest == BuildModelReader.digest(contract)) { "Reviewed Gradle node, model or options changed; run build.plan again" }
        if (reviewedPlan == null) gradle(listOf(GradleProtocol.PlanTask, "-P${GradleProtocol.RequestOption}=${contract.absolutePath}"),
            ProcessDefinitionSeal.capture(seal.files + contract, seal.directories), "Gradle planning failed")
        val planFile = root.resolve("${GradleProtocol.PlanDirectory}/${contract.name}")
        require(planFile.isFile) { "Gradle plan is no longer retained; run build.plan again" }
        val plan = BuildModelReader.readPlan(planFile)
        require(reviewedPlan == null || reviewedPlan == plan) { "Retained Gradle plan changed after review; run build.plan again" }
        require(plan.node == node.id && plan.modelDigest == request.modelDigest && plan.requestDigest == BuildModelReader.digest(contract))
        val executable = write(request.copy(expectedContextDigest = plan.contextDigest, deployments = plan.deployments,
            serverDeployments = plan.serverDeployments, secrets = plan.secrets, migrations = plan.migrations,
            publications = plan.publications, infrastructure = plan.infrastructure))
        val argv = launch(listOf(node.id.toString())) + listOf(GradleProtocol.RunTask, "-P${GradleProtocol.RequestOption}=${executable.absolutePath}", "--console=plain") + properties
        return PreparedGradleBuild(argv, ProcessDefinitionSeal.capture(seal.files + executable + planFile + routingFiles, seal.directories),
            plan, listOf(admission, ArtifactExpectation("gradle-result", "${GradleProtocol.ResultDirectory}/${executable.name}", true)),
            listOf("gradle-plan", BuildModelReader.digest(planFile), "configuration-ms=${plan.configuredMillis}"))
    }
}
