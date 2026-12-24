package dev.shibasis.dependeasy.model.deploy

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.DeployReceipt
import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.ReceiptStatus
import dev.shibasis.dependeasy.model.ServiceRef
import dev.shibasis.dependeasy.model.WorkerDeployKernel
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@Serializable
enum class InfrastructureKind { BootstrapK3s, Observability }

@Serializable
data class InfrastructureSpec(val node: NodeId, val environment: Environment, val service: ServiceRef,
    val kind: InfrastructureKind, val program: String, val kubeconfig: String, val exporter: String? = null)

@Serializable
data class BootstrapResource(val kind: String, val name: String, val state: String, val planned: String, val identity: String? = null)

@Serializable
data class BootstrapInventory(val project: String, val zone: String, val apiSourceRanges: List<String>,
    val resources: List<BootstrapResource>, val inputsDigest: String, val blockers: List<String> = emptyList())

@Serializable
data class ChartRevision(val release: String, val version: String, val revision: Int?,
    val chartDigest: String, val previousManifestDigest: String?, val renderedDigest: String,
    val changed: Boolean, val rollbackRevision: Int? = null)

@Serializable
data class ObservabilityInventory(val namespace: String, val alertMode: String, val bundleDigest: String?,
    val charts: List<ChartRevision>, val liveIdentity: String, val changes: List<String>,
    val rollbackFrom: String? = null, val rollbackLimitations: List<String> = emptyList())

@Serializable
data class InfrastructurePlan(val spec: InfrastructureSpec, val action: String, val gitSha: String, val runner: String,
    val programDigest: String,
    val bootstrap: BootstrapInventory? = null, val observability: ObservabilityInventory? = null) {
    init {
        require(if (spec.kind == InfrastructureKind.BootstrapK3s) bootstrap != null && observability == null
            else observability != null && bootstrap == null)
        require(action in setOf("apply", "verify", "rollback"))
    }
}

@Serializable
data class ServerPublicationPlan(val node: NodeId, val environment: Environment, val service: ServiceRef,
    val image: BuiltServerImage, val gitSha: String, val runner: String)

object InfrastructureShip {
    fun store(root: File, plan: InfrastructurePlan) = WorkerDeployKernel.write(
        WorkerDeployKernel.planFile(root, plan.spec.node, plan.spec.environment), BuildModelReader.json.encodeToString(plan))

    fun retained(root: File, node: NodeId, environment: Environment): InfrastructurePlan =
        BuildModelReader.json.decodeFromString<InfrastructurePlan>(WorkerDeployKernel.planFile(root, node, environment).readText())
            .also { require(it.spec.node == node && it.spec.environment == environment) }

    fun store(root: File, plan: ServerPublicationPlan) = WorkerDeployKernel.write(
        WorkerDeployKernel.planFile(root, plan.node, plan.environment), BuildModelReader.json.encodeToString(plan))

    fun publication(root: File, node: NodeId, environment: Environment): ServerPublicationPlan =
        BuildModelReader.json.decodeFromString<ServerPublicationPlan>(WorkerDeployKernel.planFile(root, node, environment).readText())
            .also { require(it.node == node && it.environment == environment) }

    fun plan(root: File, state: File, spec: InfrastructureSpec, action: String, gitSha: String, runner: String): InfrastructurePlan {
        val provider = provider(root, spec)
        val digest = BuildModelReader.digest(provider)
        val result = invoke(root, state, spec, provider, "plan", buildJsonObject { put("action", action) })
        require(BuildModelReader.digest(provider) == digest) { "Declared provider changed during planning" }
        return when (spec.kind) {
            InfrastructureKind.BootstrapK3s -> InfrastructurePlan(spec, action, gitSha, runner, digest,
                bootstrap = BuildModelReader.json.decodeFromJsonElement<BootstrapInventory>(result))
            InfrastructureKind.Observability -> InfrastructurePlan(spec, action, gitSha, runner, digest,
                observability = BuildModelReader.json.decodeFromJsonElement<ObservabilityInventory>(result))
        }
    }

    fun run(root: File, state: File, plan: InfrastructurePlan, run: String): DeployReceipt {
        val spec = plan.spec
        require(spec.kind != InfrastructureKind.BootstrapK3s || plan.action == "verify") {
            "Bootstrap provisioning requires a sealed approval from distinct authenticated principals"
        }
        val artifact = plan.bootstrap?.inputsDigest ?: plan.observability?.bundleDigest ?: plan.observability?.liveIdentity.orEmpty()
        return record(root, spec.node, spec.environment, spec.service, run, plan.action, plan.gitSha, plan.runner,
            BuildModelReader.json.encodeToString(plan), artifact) {
            val target = plan.bootstrap?.let { "bootstrap" to BuildModelReader.json.encodeToJsonElement(it) }
                ?: ("observability" to BuildModelReader.json.encodeToJsonElement(requireNotNull(plan.observability)))
            val provider = provider(root, spec)
            require(BuildModelReader.digest(provider) == plan.programDigest) { "Declared provider changed after planning" }
            val result = invoke(root, state, spec, provider, plan.action, buildJsonObject { put(target.first, target.second) })
            result["version"]?.jsonPrimitive?.content
        }
    }

    fun record(root: File, node: NodeId, environment: Environment, service: ServiceRef, run: String, action: String,
        gitSha: String, runner: String, plan: String, artifact: String, perform: () -> String?): DeployReceipt {
        val started = System.currentTimeMillis()
        val outcome = runCatching(perform)
        val receipt = DeployReceipt(node, environment, service, run, action, gitSha, runner, BuildModelReader.digest(plan),
            artifact, outcome.getOrNull(), null, if (outcome.isSuccess) ReceiptStatus.Succeeded else ReceiptStatus.Failed,
            if (outcome.isSuccess) "complete" else action, started, System.currentTimeMillis(),
            failure = outcome.exceptionOrNull()?.javaClass?.simpleName)
        WorkerDeployKernel.record(root, receipt)
        outcome.getOrThrow()
        return receipt
    }

    private fun provider(root: File, spec: InfrastructureSpec): File {
        val workspace = generateSequence(root.canonicalFile) { it.parentFile }.firstOrNull { it.resolve(".git").exists() } ?: root.canonicalFile
        val path = root.resolve(spec.program).absoluteFile.toPath().normalize().toFile()
        val program = path.canonicalFile
        require(program == path && program.isFile && program.toPath().startsWith(workspace.toPath())) {
            "Declared provider must be a regular file inside its workspace"
        }
        return program
    }

    private fun invoke(root: File, state: File, spec: InfrastructureSpec, program: File, action: String, request: JsonObject): JsonObject {
        val launcher = if (program.extension == "py") listOf("python3", "-B", program.absolutePath) else listOf(program.absolutePath)
        val arguments = (launcher + listOf(action, state.absolutePath, root.resolve(spec.kubeconfig).absolutePath)).toMutableList()
        spec.exporter?.let { arguments.add(root.resolve(it).absolutePath) }
        val process = ProcessBuilder(arguments).directory(root).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        var output = ByteArray(0)
        val reader = thread(isDaemon = true, name = "dependeasy-provider-output") {
            output = runCatching { process.inputStream.use { it.readNBytes(262_145) } }.getOrDefault(ByteArray(0))
            if (output.size > 262_144) process.destroyForcibly()
        }
        try {
            process.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
            require(process.waitFor(900, TimeUnit.SECONDS)) { "Declared provider timed out" }
            reader.join(2_000)
            require(!reader.isAlive && output.size in 1..262_144) { "Declared provider returned no bounded evidence" }
            val result = BuildModelReader.json.parseToJsonElement(output.toString(Charsets.UTF_8)).jsonObject
            require(process.exitValue() == 0 && result["error"] == null) {
                val code = result["error"]?.jsonPrimitive?.content?.takeIf { it.matches(Regex("[a-z0-9-]{1,80}")) }
                "Declared provider did not complete (${code ?: "provider-error"})"
            }
            return result
        } finally {
            process.descendants().forEach { it.destroyForcibly() }
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
        }
    }
}
