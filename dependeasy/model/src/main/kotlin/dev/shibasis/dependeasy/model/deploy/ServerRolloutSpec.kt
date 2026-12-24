package dev.shibasis.dependeasy.model.deploy

import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.ProcessExecution
import dev.shibasis.dependeasy.model.ServiceRef
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
data class ServerRolloutSpec(val node: NodeId, val environment: Environment, val service: ServiceRef,
    val execution: ProcessExecution, val kubeconfig: String, val namespace: String, val deployment: String,
    val container: String, val repository: String, val manifest: JsonObject? = null,
    val ownership: ServerOtelFields = ServerOtelFields()) {
    init {
        require(listOf(namespace, deployment, container).all { it.matches(Regex("[a-z0-9][a-z0-9.-]{0,252}")) })
        require(repository.matches(Regex("[a-z0-9][a-z0-9./_-]+")))
        require(execution.arguments.isEmpty()) { "Kubernetes arguments belong to Kubectl" }
    }
    fun digest(image: String): String = image.also {
        require(it.matches(Regex(Regex.escape(repository) + "@sha256:[0-9a-f]{64}"))) { "Expected this server's immutable registry digest" }
    }
}

@Serializable
data class ServerOtelFields(val annotations: Set<String> = emptySet(), val environment: Set<String> = emptySet(),
    val agent: String? = null, val startupProbe: Boolean = false)

@Serializable
data class ServerPodState(val annotations: Map<String, JsonElement?> = emptyMap(),
    val environment: Map<String, JsonObject?> = emptyMap(), val initContainer: JsonObject? = null,
    val volume: JsonObject? = null, val mount: JsonObject? = null, val startupProbe: JsonObject? = null)

@Serializable
data class ServerReleaseEvidence(val uid: String, val before: ServerPodState, val after: ServerPodState)

@Serializable
enum class ServerRolloutMode {
    InPlaceSingleReplica,
    GreenDeployment,
    WeightedCanary,
}

@Serializable
data class MemoryHeadroomCheck(
    val requiredMiB: Int,
    val availableMiB: Int,
    val reserveMiB: Int = 512,
) {
    val sufficient: Boolean get() = availableMiB - reserveMiB >= requiredMiB
}

@Serializable
data class TraefikCanaryPlan(
    val serviceName: String,
    val namespace: String,
    val stableService: String,
    val greenService: String,
    val stableWeight: Int,
    val canaryWeight: Int,
    val image: String,
) {
    init {
        require(serviceName.isNotBlank() && namespace.isNotBlank() && stableService.isNotBlank() && greenService.isNotBlank())
        require(stableWeight in 0..100 && canaryWeight in 0..100 && stableWeight + canaryWeight == 100) {
            "Traefik canary weights must sum to 100"
        }
    }
}

@Serializable
data class ServerRolloutPlan(val spec: ServerRolloutSpec, val image: String, val previousDigest: String,
    val previousImage: String, val uid: String, val resourceVersion: String, val containerIndex: Int,
    val gitSha: String, val runner: String, val action: String = "apply", val otelOnly: Boolean = false,
    val before: ServerPodState = ServerPodState(), val after: ServerPodState = ServerPodState(),
    val predecessor: String? = null, val publication: PublishedServerImage? = null,
    val mode: ServerRolloutMode = ServerRolloutMode.InPlaceSingleReplica,
    val headroom: MemoryHeadroomCheck? = null,
    val canary: TraefikCanaryPlan? = null)
