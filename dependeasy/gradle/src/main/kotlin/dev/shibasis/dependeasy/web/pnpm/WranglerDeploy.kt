package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.workers.FleetWorker
import dev.shibasis.dependeasy.model.workers.WorkerDeployment
import dev.shibasis.dependeasy.model.workspace.ArtifactRetention
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.process.ProcessTask
import kotlinx.serialization.encodeToString
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@DisableCachingByDefault(because = "Deployment observes and changes a remote service")
abstract class WranglerDeploy : ProcessTask() {
    @get:Input abstract val configuration: Property<String>
    @get:Input @get:Optional abstract val deploymentEnvironment: Property<String>
    @get:Input @get:Optional abstract val requestedEnvironment: Property<String>
    @get:Input abstract val allowedEnvironments: ListProperty<String>
    @get:Input abstract val declaration: Property<String>
    @get:Input abstract val environmentName: Property<String>
    @get:Input abstract val bindings: ListProperty<String>
    @get:Internal abstract val rootDirectory: DirectoryProperty
    @get:Input abstract val action: Property<String>
    @get:Input abstract val standaloneEntry: Property<Boolean>
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:Input @get:Optional abstract val protocolRequest: Property<String>

    @Option(option = "deploy-action", description = "plan, verify, apply, publish from one checked build, or rollback the declared Worker")
    fun deployAction(value: String) { require(value in listOf("plan", "verify", "apply", "publish", "rollback")); action.set(value) }

    @get:Internal val worker: FleetWorker get() = BuildModelReader.json.decodeFromString(declaration.get())
    @get:Internal val deployment: WorkerDeployment get() = worker.deployments.single { it.environment.name == environmentName.get() }
    @get:Internal val deploySpec: WorkerDeploySpec get() = WorkerDeploySpec(worker.node, deployment.environment,
        deployment.service, executionSpec(emptyList()), configuration.get(), deploymentEnvironment.orNull, deployment.health,
        standaloneEntry.get())
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.WranglerDeploy(deploySpec)
    @get:Internal override val kernelHost: HostRequirement get() = HostRequirement(executionPlatform.get(), ExecutionHost.Local)

    init {
        allowedEnvironments.convention(emptyList())
        rootDirectory.convention(project.rootProject.layout.projectDirectory)
        action.convention("apply")
        standaloneEntry.convention(false)
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        protocolRequest.convention(project.providers.gradleProperty(GradleProtocol.DeployRequestOption))
        executionEffect.set(Effect.Deploy)
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        requestedEnvironment.orNull?.let { require(it in allowedEnvironments.get()) { "Worker deployment has no environment '$it'" } }
        require(arguments.get().isEmpty()) { "Worker deploy arguments belong to Wrangler" }
        val spec = deploySpec
        val root = rootDirectory.get().asFile
        val run = UUID.randomUUID().toString()
        val execute: (ProcessExecution) -> String = { command ->
            val output = ByteArrayOutputStream()
            execOperations.exec {
                workingDir = File(command.directory); executable = command.executable; args(command.arguments)
                environment(executionEnvironment()); standardOutput = output; errorOutput = ByteArrayOutputStream()
            }.assertNormalExitValue()
            output.toString(Charsets.UTF_8)
        }
        val record: (DeployReceipt) -> Unit = { WorkerDeployKernel.record(root, it) }
        val requestedAction = protocolAction.orNull ?: action.get()
        when (requestedAction) {
            "plan", "publish" -> {
                val revision = ByteArrayOutputStream()
                execOperations.exec { workingDir = root; executable = "git"; args("rev-parse", "HEAD"); standardOutput = revision }.assertNormalExitValue()
                if (requestedAction == "publish") WorkerDeployKernel.publish(spec, root, run, revision.toString().trim(),
                    java.net.InetAddress.getLocalHost().hostName, execute, record)
                else {
                    val shipped = protocolRequest.orNull?.let { BuildModelReader.readRequest(File(it)).shipOption(spec.node, "deploy-action", "apply") }
                    val host = java.net.InetAddress.getLocalHost().hostName
                    val plan = if (shipped == "rollback") WorkerDeployKernel.rollbackPlan(spec, WorkerDeployKernel.receipts(root, spec.node),
                        revision.toString().trim(), host, execute)
                    else WorkerDeployKernel.plan(spec, root.resolve("${GradleProtocol.PlanDirectory}/deploy/bundles/$run"),
                        revision.toString().trim(), host, execute)
                    WorkerDeployKernel.store(root, plan)
                    WorkerDeployKernel.observe(plan, run, record)
                    if (plan.action == "rollback") logger.lifecycle("Worker rollback plan {}: {} -> {}", spec.node, plan.previousVersion, plan.rollbackTarget)
                    else logger.lifecycle("Worker plan {}: {} differences; unobserved settings {}", spec.node, plan.differences.size, plan.unobservedSettings)
                }
                runCatching { ArtifactRetention.bundles(root) }.onFailure { logger.warn("Worker bundle retention skipped: {}", it.message) }
            }
            "apply", "rollback", "verify" -> {
                val plan = protocolRequest.orNull?.let { request ->
                    BuildModelReader.readRequest(File(request)).deployments.single { it.spec.node == spec.node }
                } ?: WorkerDeployKernel.retained(root, spec.node, spec.environment)
                require(plan.spec == spec) { "Deployment declaration changed after planning" }
                if (requestedAction == "rollback") {
                    val (latest, previous) = WorkerDeployKernel.predecessor(spec, WorkerDeployKernel.receipts(root, spec.node), plan.previousVersion)
                    WorkerDeployKernel.rollback(plan, latest, previous, run, execute, record)
                } else if (requestedAction == "verify") WorkerDeployKernel.verify(plan, run, execute, record)
                else WorkerDeployKernel.apply(plan, run, execute, record)
            }
            else -> error("Unsupported deployment action")
        }
    }
}
