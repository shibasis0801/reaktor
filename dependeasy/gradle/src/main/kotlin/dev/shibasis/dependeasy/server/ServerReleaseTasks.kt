package dev.shibasis.dependeasy.server

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.deploy.BuiltServerImage
import dev.shibasis.dependeasy.model.deploy.InfrastructureShip
import dev.shibasis.dependeasy.model.deploy.PublishedServerImage
import dev.shibasis.dependeasy.model.deploy.ServerImageKernel
import dev.shibasis.dependeasy.model.deploy.ServerImageSpec
import dev.shibasis.dependeasy.model.deploy.ServerPublicationPlan
import dev.shibasis.dependeasy.model.deploy.ServerRolloutKernel
import dev.shibasis.dependeasy.model.deploy.ServerRolloutPlan
import dev.shibasis.dependeasy.model.deploy.ServerRolloutSpec
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.model.workspace.GradleRequest
import dev.shibasis.dependeasy.process.KernelSpecOwner
import dev.shibasis.dependeasy.process.ProcessTask
import kotlinx.serialization.encodeToString
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@DisableCachingByDefault(because = "Image content lives in the declared execution host's Docker engine")
abstract class BuildServerImage : DefaultTask(), KernelSpecOwner {
    @get:Input abstract val declaration: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val archive: RegularFileProperty
    @get:OutputFile abstract val descriptor: RegularFileProperty
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:Input @get:Optional abstract val protocolRequest: Property<String>
    @get:Internal val imageSpec: ServerImageSpec get() = BuildModelReader.json.decodeFromString<ServerImageSpec>(declaration.get())
        .copy(jar = archive.get().asFile.absolutePath)
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.ServerImageBuild(imageSpec)
    @get:Internal override val kernelHost get() = HostRequirement(HostPlatform.Portable, ExecutionHost.Worker)

    init {
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        protocolRequest.convention(project.providers.gradleProperty(GradleProtocol.DeployRequestOption))
        onlyIf { imagePreparationRequired(protocolAction.orNull, protocolRequest.orNull) }
    }

    @TaskAction fun build() {
        val image = ServerImageKernel.build(imageSpec)
        descriptor.get().asFile.apply { parentFile.mkdirs(); writeText(BuildModelReader.json.encodeToString(image) + "\n") }
    }
}

@DisableCachingByDefault(because = "Pushing publishes an immutable registry image")
abstract class PushServerImage : ProcessTask() {
    @get:Input abstract val declaration: Property<String>
    @get:Input abstract val buildName: Property<String>
    @get:Input abstract val environmentName: Property<String>
    @get:Input abstract val serviceName: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val archive: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val built: RegularFileProperty
    @get:OutputFile abstract val descriptor: RegularFileProperty
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:Input @get:Optional abstract val protocolRequest: Property<String>
    @get:Internal val imageSpec: ServerImageSpec get() = BuildModelReader.json.decodeFromString<ServerImageSpec>(declaration.get())
        .copy(jar = archive.get().asFile.absolutePath)
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.ServerImagePush(imageSpec, built.get().asFile.absolutePath,
        Environment(environmentName.get()), ServiceRef(serviceName.get()))
    @get:Internal override val kernelHost get() = HostRequirement(HostPlatform.Portable, ExecutionHost.Worker)

    init {
        buildName.convention(project.rootProject.name)
        environmentName.convention("prod")
        serviceName.convention("server")
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        protocolRequest.convention(project.providers.gradleProperty(GradleProtocol.DeployRequestOption))
        executionEffect.set(Effect.Deploy)
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val root = workingDirectory.get().asFile
        val request = canonicalShipRequest(protocolRequest.orNull)
        val node = NodeId.task(buildName.get(), path)
        val environment = Environment(environmentName.get())
        val service = ServiceRef(serviceName.get())
        val staged = BuildModelReader.json.decodeFromString<BuiltServerImage>(built.get().asFile.readText())
        if (protocolAction.orNull == "plan") {
            require(request.shipOption(node, "deploy-action", "apply") == "apply") { "Image publication only supports apply" }
            ServerImageKernel.verifyBuilt(imageSpec, staged)
            InfrastructureShip.store(root, ServerPublicationPlan(node, environment, service, staged, revision(root), runner()))
            logger.lifecycle("Publication plan {}: immutable image config {}", node, staged.configDigest)
        } else {
            require(request.expectedContextDigest != null) { "Image publication needs a reviewed execution request" }
            val plan = request.publications.single { it.node == node }
            require(plan.environment == environment && plan.service == service && plan.image == staged) {
                "Image publication changed after review"
            }
            InfrastructureShip.record(root, node, environment, service, UUID.randomUUID().toString(), "apply",
                plan.gitSha, plan.runner, BuildModelReader.json.encodeToString(plan), staged.jarDigest) {
                val published = ServerImageKernel.push(imageSpec, staged)
                descriptor.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText(BuildModelReader.json.encodeToString(published) + "\n")
                }
                published.image
            }
        }
    }
}

private fun imagePreparationRequired(action: String?, request: String?): Boolean {
    if (action == "plan") return false
    val invocation = canonicalShipRequest(request)
    return invocation.publications.isEmpty() && invocation.serverDeployments.isEmpty()
}

internal fun canonicalShipRequest(path: String?): GradleRequest =
    BuildModelReader.readRequest(File(requireNotNull(path) { "Shipping requires a canonical Gradle request" }))

internal fun ProcessTask.revision(root: File): String {
    val output = ByteArrayOutputStream()
    execOperations.exec {
        workingDir = root
        executable = "git"
        args("rev-parse", "HEAD")
        standardOutput = output
    }.assertNormalExitValue()
    return output.toString(Charsets.UTF_8).trim()
}

internal fun runner(): String = java.net.InetAddress.getLocalHost().hostName

@DisableCachingByDefault(because = "Rollout observes and changes a remote deployment")
abstract class RolloutServer : ProcessTask() {
    @get:Input abstract val declaration: Property<String>
    @get:Internal abstract val archive: RegularFileProperty
    @get:Internal abstract val published: RegularFileProperty
    @get:OutputFile abstract val generatedManifest: RegularFileProperty
    @get:Input abstract val action: Property<String>
    @get:Input abstract val releaseMode: Property<String>
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:Input @get:Optional abstract val protocolRequest: Property<String>
    @get:Internal val deploySpec: ServerRolloutSpec get() = BuildModelReader.json.decodeFromString<ServerRolloutSpec>(declaration.get())
        .copy(execution = executionSpec(emptyList()))
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.ServerRollout(deploySpec, published.get().asFile.absolutePath)
    @get:Internal override val kernelHost get() = HostRequirement(executionPlatform.get(), ExecutionHost.Local)

    @Option(option = "deploy-action", description = "Apply, verify or roll back the declared server")
    fun deployAction(value: String) { require(value in setOf("apply", "verify", "rollback")); action.set(value) }

    @Option(option = "release-mode", description = "image (default) or otel-only; applies only to an apply plan")
    fun releaseMode(value: String) { require(value in setOf("image", "otel-only")); releaseMode.set(value) }

    init {
        action.convention("apply")
        releaseMode.convention("image")
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        protocolRequest.convention(project.providers.gradleProperty(GradleProtocol.DeployRequestOption))
        executionEffect.set(Effect.Deploy)
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val spec = deploySpec
        val root = workingDirectory.get().asFile
        val request = canonicalShipRequest(protocolRequest.orNull)
        val requested = request.shipOption(spec.node, "deploy-action", "apply")
        val mode = request.shipOption(spec.node, "release-mode", "image")
        require(mode in setOf("image", "otel-only") && (requested == "apply" || mode == "image")) { "Unsupported server release mode" }
        val record: (DeployReceipt) -> Unit = { WorkerDeployKernel.record(root, it) }
        val run = UUID.randomUUID().toString()
        fun latestRelease() = WorkerDeployKernel.receipts(root, spec.node).firstOrNull {
            it.environment == spec.environment && it.result == ReceiptStatus.Succeeded && it.server != null
        }
        if (protocolAction.orNull == "plan") {
            val publication = if (requested == "apply" && mode == "image") publishedImage(spec) else null
            val plan = ServerRolloutKernel.plan(spec, publication?.image, revision(root), runner(), requested,
                mode == "otel-only", if (requested == "rollback") latestRelease() else null, publication)
            ServerRolloutKernel.store(root, plan)
            ServerRolloutKernel.observe(plan, run, record)
            if (requested == "apply") generatedManifest.get().asFile.apply {
                parentFile.mkdirs()
                writeText(ServerRolloutKernel.manifest(spec, plan.image).toString() + "\n")
            }
            logger.lifecycle("Server plan {} {}: attested {} -> {}; owned fields changed: {}", spec.node, requested,
                plan.previousDigest, plan.image, plan.changedFields().joinToString(", ").ifEmpty { "none" })
        } else {
            require(request.expectedContextDigest != null) { "Server action needs a reviewed execution request" }
            val plan = request.serverDeployments.single { it.spec.node == spec.node }
            require(plan.spec == spec && plan.action == action.get() && plan.action == requested && plan.otelOnly == (mode == "otel-only")) {
                "Server declaration or action changed after planning"
            }
            when (requested) {
                "apply" -> {
                    if (!plan.otelOnly) require(publishedImage(spec) == plan.publication) { "Review the changed server publication" }
                    ServerRolloutKernel.apply(plan, run, record)
                }
                "verify" -> ServerRolloutKernel.verify(plan, run, record)
                "rollback" -> ServerRolloutKernel.rollback(plan, requireNotNull(latestRelease()), run, record)
                else -> error("Unsupported server action")
            }
        }
    }

    private fun publishedImage(spec: ServerRolloutSpec): PublishedServerImage {
        val file = published.get().asFile
        require(file.isFile) { "Review and publish the built image before planning this release" }
        val image = BuildModelReader.json.decodeFromString<PublishedServerImage>(file.readText())
        spec.digest(image.image)
        require(BuildModelReader.digest(archive.get().asFile) == image.jarDigest) { "Published image belongs to a different server archive" }
        return image
    }

    private fun ServerRolloutPlan.changedFields(): List<String> = buildList {
        (before.annotations.keys + after.annotations.keys).sorted().filter { before.annotations[it] != after.annotations[it] }
            .forEach { add("annotation/$it") }
        (before.environment.keys + after.environment.keys).sorted().filter { before.environment[it] != after.environment[it] }
            .forEach { add("env/$it") }
        if (before.initContainer != after.initContainer) add("initContainer")
        if (before.volume != after.volume) add("volume")
        if (before.mount != after.mount) add("volumeMount")
    }
}
