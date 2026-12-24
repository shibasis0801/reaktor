package dev.shibasis.dependeasy.workspace

import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.deploy.InfrastructureKind
import dev.shibasis.dependeasy.model.deploy.InfrastructureShip
import dev.shibasis.dependeasy.model.deploy.InfrastructureSpec
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.server.canonicalShipRequest
import dev.shibasis.dependeasy.server.revision
import dev.shibasis.dependeasy.server.runner
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault
import java.util.UUID

@DisableCachingByDefault(because = "Infrastructure actions observe a live provider")
abstract class InfrastructureDeployment : ProcessTask() {
    @get:Input abstract val declaration: Property<String>
    @get:Input abstract val action: Property<String>
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:Input @get:Optional abstract val protocolRequest: Property<String>
    @get:Internal abstract val stateDirectory: DirectoryProperty
    @get:Internal abstract val exporter: RegularFileProperty

    @get:Internal val spec: InfrastructureSpec get() = BuildModelReader.json.decodeFromString<InfrastructureSpec>(declaration.get())
        .copy(exporter = exporter.orNull?.asFile?.absolutePath)
    @get:Internal override val kernelSpec get() = KernelSpec.Infrastructure(spec)
    @get:Internal override val kernelHost get() = HostRequirement(executionPlatform.get(), ExecutionHost.Local)

    @Option(option = "deploy-action", description = "Apply, verify or roll back the declared infrastructure")
    fun deployAction(value: String) { require(value in setOf("apply", "verify", "rollback")); action.set(value) }

    init {
        action.convention("apply")
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        protocolRequest.convention(project.providers.gradleProperty(GradleProtocol.DeployRequestOption))
        executionEffect.set(Effect.Deploy)
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val root = workingDirectory.get().asFile
        val spec = spec
        val request = canonicalShipRequest(protocolRequest.orNull)
        val requested = request.shipOption(spec.node, "deploy-action", "apply")
        val state = stateDirectory.get().asFile
        if (protocolAction.orNull == "plan") {
            val plan = InfrastructureShip.plan(root, state, spec, requested, revision(root), runner())
            InfrastructureShip.store(root, plan)
            logger.lifecycle("Infrastructure plan {} {}: {} changes, {} blockers", spec.node, requested,
                plan.observability?.changes?.size ?: plan.bootstrap?.resources?.size, plan.bootstrap?.blockers?.size ?: 0)
        } else {
            require(request.expectedContextDigest != null) { "Infrastructure action needs a reviewed execution request" }
            val plan = request.infrastructure.single { it.spec.node == spec.node }
            require(plan.spec == spec && plan.action == action.get() && plan.action == requested) {
                "Infrastructure declaration or action changed after planning"
            }
            InfrastructureShip.run(root, state, plan, UUID.randomUUID().toString())
        }
    }
}

internal fun Project.infrastructureDelivery(name: String, kind: InfrastructureKind, program: String,
    kubeconfig: String, environment: Environment, sources: FileSet, run: Run,
    generated: OutputHandle? = null, generatedFile: String? = null): NodeHandle {
    val site = declarationSite()
    val resolvedProgram = file(program)
    val spec = InfrastructureSpec(NodeId(rootProject.name, path, name), environment, ServiceRef(name),
        kind, resolvedProgram.absolutePath, file(kubeconfig).absolutePath)
    val output = generated?.let { outputFiles(it).filter { file -> file.name == generatedFile } }
    val task = tasks.register(name, InfrastructureDeployment::class.java) {
        group = "delivery"
        workingDirectory.set(layout.projectDirectory)
        executable.set(if (resolvedProgram.extension == "py") "python3" else resolvedProgram.absolutePath)
        toolVersion.set("host-provided (unversioned)")
        executionPlatform.set(run.host.platform)
        sourceFiles.from(resolvedProgram, sources.paths.map(project::file))
        declaration.set(BuildModelReader.json.encodeToString(spec))
        stateDirectory.set(layout.buildDirectory.dir("dependeasy/ship/$name"))
        output?.let { files -> exporter.set(layout.file(providers.provider { files.singleFile })) }
        site?.let { declaration -> extensions.add(SourceSite::class.java, "dependeasyDeclaration", declaration) }
    }
    val node = node(task)
    if (generated != null) BuildWorkspace.get(this).consume(node, generated)
    return node
}
