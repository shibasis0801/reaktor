package dev.shibasis.dependeasy.model.deploy

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.DeployReceipt
import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.ReceiptStatus
import dev.shibasis.dependeasy.model.WorkerDeployKernel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File

object ServerRolloutKernel {
    private val json get() = BuildModelReader.json

    fun store(root: File, plan: ServerRolloutPlan) {
        WorkerDeployKernel.write(WorkerDeployKernel.planFile(root, plan.spec.node, plan.spec.environment), json.encodeToString(plan))
    }

    fun retained(root: File, node: NodeId, environment: Environment): ServerRolloutPlan =
        json.decodeFromString<ServerRolloutPlan>(WorkerDeployKernel.planFile(root, node, environment).readText()).also {
            require(it.spec.node == node && it.spec.environment == environment) { "Retained server plan has a different identity" }
        }

    fun manifest(spec: ServerRolloutSpec, image: String): JsonObject {
        spec.digest(image)
        val manifest = requireNotNull(spec.manifest) { "No declared server manifest" }
        require(manifest.getValue("apiVersion").jsonPrimitive.content == "apps/v1" &&
            manifest.getValue("kind").jsonPrimitive.content == "Deployment")
        val metadata = manifest.getValue("metadata").jsonObject
        require(metadata.getValue("name").jsonPrimitive.content == spec.deployment &&
            metadata.getValue("namespace").jsonPrimitive.content == spec.namespace) { "Manifest has a different deployment identity" }
        val desired = manifest.getValue("spec").jsonObject
        val rolling = desired.getValue("strategy").jsonObject
        val capacity = rolling.getValue("rollingUpdate").jsonObject
        require(desired.getValue("replicas").jsonPrimitive.int == 1 && rolling.getValue("type").jsonPrimitive.content == "RollingUpdate" &&
            capacity.getValue("maxSurge").jsonPrimitive.int == 0 && capacity.getValue("maxUnavailable").jsonPrimitive.int == 1)
        val template = desired.getValue("template").jsonObject
        val pod = template.getValue("spec").jsonObject
        val containers = pod.getValue("containers").jsonArray
        val selected = containerIndex(containers, spec.container)
        val rendered = JsonArray(containers.mapIndexed { index, container ->
            if (index == selected) JsonObject(container.jsonObject + ("image" to JsonPrimitive(image))) else container
        })
        return JsonObject(manifest + ("spec" to JsonObject(desired +
            ("template" to JsonObject(template + ("spec" to JsonObject(pod + ("containers" to rendered))))))))
    }

    fun plan(spec: ServerRolloutSpec, image: String?, gitSha: String, runner: String, action: String = "apply",
        otelOnly: Boolean = false, predecessor: DeployReceipt? = null, publication: PublishedServerImage? = null): ServerRolloutPlan {
        val current = deployment(spec)
        val previous = attested(spec, current)
        require('@' !in current.image || current.image == previous) { "Deployment and ready pod image digest differ" }
        val before = current.template.state(spec.ownership)
        val wanted = when (action) {
            "verify" -> previous
            "rollback" -> {
                val receipt = requireNotNull(predecessor) { "No successful server release to roll back" }
                val evidence = requireNotNull(receipt.server)
                require(receipt.result == ReceiptStatus.Succeeded && receipt.action in setOf("apply", "rollback") &&
                    receipt.node == spec.node && receipt.service == spec.service && receipt.environment == spec.environment &&
                    receipt.remoteVersion == previous && evidence.uid == current.uid && evidence.after == before) {
                    "Live image or owned fields no longer match the last successful release"
                }
                requireNotNull(receipt.rollbackTarget)
            }
            "apply" -> if (otelOnly) previous else requireNotNull(image)
            else -> error("Unsupported server action")
        }
        spec.digest(wanted)
        val after = when (action) {
            "verify" -> before
            "rollback" -> requireNotNull(predecessor?.server).before
            else -> if (spec.manifest == null) before else {
                val desired = manifest(spec, wanted).getValue("spec").jsonObject.getValue("template").jsonObject
                val containers = desired.getValue("spec").jsonObject.getValue("containers").jsonArray
                val state = ServerPodTemplate(desired, containerIndex(containers, spec.container))
                    .state(spec.ownership, declared = true)
                if (otelOnly) {
                    val agents = state.javaAgentPaths()
                    require(spec.ownership.agent == null || state.initContainer != null || agents.isEmpty() ||
                        (before.initContainer == null && before.javaAgentPaths() == agents)) {
                        "Changing to an embedded Java agent requires a server image release"
                    }
                    state.copy(startupProbe = before.startupProbe)
                } else state
            }
        }
        return ServerRolloutPlan(spec, wanted, previous, current.image, current.uid, current.version,
            current.index, gitSha, runner, action, otelOnly, before, after, predecessor?.run, publication)
    }

    private fun ServerPodState.javaAgentPaths(): List<String> =
        environment["JAVA_TOOL_OPTIONS"]?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
            .split(Regex("\\s+")).filter { it.startsWith("-javaagent:") }
            .map { it.substringAfter(':').substringBefore('=') }

    fun observe(plan: ServerRolloutPlan, run: String, record: (DeployReceipt) -> Unit) {
        val time = System.currentTimeMillis()
        record(DeployReceipt(plan.spec.node, plan.spec.environment, plan.spec.service, run, "observe", plan.gitSha, plan.runner,
            BuildModelReader.digest(json.encodeToString(plan)), plan.image.substringAfter('@'), plan.previousDigest, null,
            ReceiptStatus.Succeeded, "observed", time, time))
    }

    fun apply(plan: ServerRolloutPlan, run: String, record: (DeployReceipt) -> Unit): DeployReceipt {
        require(plan.action == "apply") { "Server apply requires an apply plan" }
        return rollout(plan, run, record)
    }

    fun rollback(plan: ServerRolloutPlan, latest: DeployReceipt, run: String,
        record: (DeployReceipt) -> Unit): DeployReceipt {
        val evidence = requireNotNull(latest.server)
        require(plan.action == "rollback" && plan.predecessor == latest.run &&
            latest.node == plan.spec.node && latest.service == plan.spec.service && latest.environment == plan.spec.environment &&
            latest.result == ReceiptStatus.Succeeded && latest.action in setOf("apply", "rollback") &&
            latest.remoteVersion == plan.previousDigest && latest.rollbackTarget == plan.image &&
            evidence.uid == plan.uid && evidence.after == plan.before && evidence.before == plan.after) {
            "Rollback requires this server's latest attested release"
        }
        return rollout(plan, run, record)
    }

    private fun rollout(plan: ServerRolloutPlan, run: String, record: (DeployReceipt) -> Unit) =
        change(plan, run, plan.action, record) {
            val spec = plan.spec
            val current = deployment(spec)
            require(current.uid == plan.uid && current.image == plan.previousImage && current.index == plan.containerIndex &&
                current.version == plan.resourceVersion && current.template.state(spec.ownership) == plan.before &&
                attested(spec, current) == plan.previousDigest) { "Deployment changed after planning" }
            if (plan.image != current.image || plan.before != plan.after) {
                replace(spec, current, plan.image, plan.after)
                try { verifyReady(spec, plan.image, plan.image, plan.uid, plan.after) }
                catch (failed: Exception) {
                    val latest = deployment(spec)
                    require(latest.uid == plan.uid && latest.image == plan.image && latest.template.state(spec.ownership) == plan.after) {
                        "Rollout was superseded; restore withheld"
                    }
                    replace(spec, latest, plan.previousDigest, plan.before)
                    verifyReady(spec, plan.previousDigest, plan.previousDigest, plan.uid, plan.before)
                    throw IllegalStateException("Release readiness failed; prior digest and owned fields restored", failed)
                }
            } else verifyReady(spec, plan.image, plan.image, plan.uid, plan.after)
            plan.image
        }

    fun verify(plan: ServerRolloutPlan, run: String, record: (DeployReceipt) -> Unit): DeployReceipt {
        require(plan.action == "verify") { "Server verification requires a verify plan" }
        return change(plan, run, "verify", record) {
            verifyReady(plan.spec, plan.image, plan.previousImage, plan.uid, plan.before)
            plan.image
        }
    }

    fun planGreen(
        spec: ServerRolloutSpec,
        image: String,
        headroom: MemoryHeadroomCheck,
        gitSha: String,
        runner: String,
    ): ServerRolloutPlan {
        spec.digest(image)
        require(headroom.sufficient) {
            "Insufficient k3s memory headroom for green deployment: need ${headroom.requiredMiB} MiB + ${headroom.reserveMiB} MiB reserve, available ${headroom.availableMiB} MiB"
        }
        val base = plan(spec, image, gitSha, runner, action = "apply")
        return base.copy(
            action = "green-deploy",
            mode = ServerRolloutMode.GreenDeployment,
            headroom = headroom,
        )
    }

    fun planCanaryWeight(
        spec: ServerRolloutSpec,
        image: String,
        traefikService: String,
        canaryPercent: Int,
        gitSha: String,
        runner: String,
    ): ServerRolloutPlan {
        spec.digest(image)
        require(canaryPercent in 0..100) { "Canary percentage must be 0..100" }
        val base = plan(spec, image, gitSha, runner, action = "apply")
        return base.copy(
            action = if (canaryPercent == 0) "canary-halt" else "canary-weight",
            mode = ServerRolloutMode.WeightedCanary,
            canary = TraefikCanaryPlan(
                serviceName = traefikService,
                namespace = spec.namespace,
                stableService = spec.deployment,
                greenService = "${spec.deployment}-green",
                stableWeight = 100 - canaryPercent,
                canaryWeight = canaryPercent,
                image = image,
            ),
        )
    }

    private fun verifyReady(spec: ServerRolloutSpec, digest: String, desiredImage: String, uid: String, fields: ServerPodState) {
        spec.digest(digest)
        Kubectl.ready(spec)
        val current = deployment(spec)
        val status = current.value.getValue("status").jsonObject
        val generation = current.value.getValue("metadata").jsonObject.getValue("generation").jsonPrimitive.long
        require(current.uid == uid && current.image == desiredImage && current.template.state(spec.ownership) == fields &&
            (status["observedGeneration"]?.jsonPrimitive?.long ?: 0) >= generation &&
            listOf("updatedReplicas", "readyReplicas", "availableReplicas").all { status[it]?.jsonPrimitive?.int == 1 }) {
            "Deployment readiness does not attest the reviewed release"
        }
        require(attested(spec, current) == digest) { "Ready pod does not attest the reviewed digest" }
    }

    private data class Deployment(val value: JsonObject, val index: Int, val uid: String, val image: String) {
        val version = value.getValue("metadata").jsonObject.getValue("resourceVersion").jsonPrimitive.content
        val template = ServerPodTemplate(value.getValue("spec").jsonObject.getValue("template").jsonObject, index)
    }

    private fun containerIndex(containers: JsonArray, name: String): Int {
        require(containers.size in 1..16)
        return containers.indices.single { containers[it].jsonObject.getValue("name").jsonPrimitive.content == name }
    }

    private fun deployment(spec: ServerRolloutSpec): Deployment {
        val value = Kubectl.deployment(spec)
        val metadata = value.getValue("metadata").jsonObject
        require(metadata.getValue("name").jsonPrimitive.content == spec.deployment &&
            metadata.getValue("namespace").jsonPrimitive.content == spec.namespace)
        val desired = value.getValue("spec").jsonObject
        val strategy = desired.getValue("strategy").jsonObject
        val rolling = strategy.getValue("rollingUpdate").jsonObject
        require(desired.getValue("replicas").jsonPrimitive.int == 1 &&
            strategy.getValue("type").jsonPrimitive.content == "RollingUpdate" &&
            rolling.getValue("maxSurge").jsonPrimitive.int == 0 && rolling.getValue("maxUnavailable").jsonPrimitive.int == 1) {
            "Review changed capacity or rollout strategy before deploying"
        }
        val containers = desired.getValue("template").jsonObject.getValue("spec").jsonObject.getValue("containers").jsonArray
        val index = containerIndex(containers, spec.container)
        return Deployment(value, index, metadata.getValue("uid").jsonPrimitive.content,
            containers[index].jsonObject.getValue("image").jsonPrimitive.content)
    }

    private fun attested(spec: ServerRolloutSpec, current: Deployment): String {
        val selector = current.value.getValue("spec").jsonObject.getValue("selector").jsonObject
        require(selector["matchExpressions"]?.jsonArray.isNullOrEmpty()) { "Server selector must have exact labels" }
        val labels = selector.getValue("matchLabels").jsonObject
        require(labels.isNotEmpty() && labels.size <= 16)
        val selected = labels.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value.jsonPrimitive.content}" }
        val active = Kubectl.pods(spec, selected).filter { it.jsonObject.getValue("metadata").jsonObject["deletionTimestamp"].let { timestamp -> timestamp == null || timestamp == JsonNull } }
        require(active.size == 1) { "Ready pod count does not match deployment" }
        val pod = active.single().jsonObject
        require(pod.getValue("metadata").jsonObject.getValue("namespace").jsonPrimitive.content == spec.namespace)
        val status = pod.getValue("status").jsonObject.getValue("containerStatuses").jsonArray.single {
            it.jsonObject.getValue("name").jsonPrimitive.content == spec.container
        }.jsonObject
        require(status.getValue("ready").jsonPrimitive.boolean) { "Prior image has no ready pod attestation" }
        return spec.digest(status.getValue("imageID").jsonPrimitive.content.removePrefix("docker-pullable://"))
    }

    private fun replace(spec: ServerRolloutSpec, current: Deployment, image: String, fields: ServerPodState) {
        val patch = current.template.patch(fields, spec.ownership, spec.digest(image), current.image, current.uid, current.version)
        Kubectl.patch(spec, patch)
    }

    private fun change(plan: ServerRolloutPlan, run: String, action: String, record: (DeployReceipt) -> Unit,
        mutate: () -> String): DeployReceipt {
        require(run.matches(Regex("[A-Za-z0-9_-]{8,128}")))
        plan.spec.digest(plan.image); plan.spec.digest(plan.previousDigest)
        val started = System.currentTimeMillis()
        var result: String? = null
        var failure: Exception? = null
        try { result = mutate() } catch (error: Exception) { failure = error }
        val receipt = DeployReceipt(plan.spec.node, plan.spec.environment, plan.spec.service, run, action, plan.gitSha, plan.runner,
            BuildModelReader.digest(json.encodeToString(plan)), plan.image.substringAfter('@'), result, plan.previousDigest,
            if (failure == null) ReceiptStatus.Succeeded else ReceiptStatus.Failed, if (failure == null) "complete" else action,
            started, System.currentTimeMillis(), failure = failure?.javaClass?.simpleName,
            server = if (failure == null && action in setOf("apply", "rollback") &&
                (plan.previousImage != plan.image || plan.before != plan.after))
                ServerReleaseEvidence(plan.uid, plan.before, plan.after) else null)
        record(receipt)
        failure?.let { throw it }
        return receipt
    }
}
