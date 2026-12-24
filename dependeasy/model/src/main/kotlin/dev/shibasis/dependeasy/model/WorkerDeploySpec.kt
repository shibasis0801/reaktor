@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.deploy.ServerReleaseEvidence
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

@Serializable
data class HealthProbe(val url: String, val status: Int = 200) {
    init { require(java.net.URI(url).let { it.scheme == "https" && it.host != null && it.userInfo == null }); require(status in 100..599) }
}

@Serializable
data class WorkerDeploySpec(val node: NodeId, val environment: Environment, val service: ServiceRef,
    val execution: ProcessExecution, val configuration: String, val wranglerEnvironment: String? = null,
    val health: HealthProbe? = null, val standaloneEntry: Boolean = false)

@Serializable
data class ConfigDifference(val setting: String, val desiredDigest: String?, val observedDigest: String?)

@Serializable
data class VersionAllocation(val versionId: String, val percentage: Double) {
    init {
        require(versionId.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid Cloudflare version identity" }
        require(percentage in 0.0..100.0) { "Version percentage must be between 0 and 100" }
    }
}

@Serializable
data class DeploymentSplit(val allocations: List<VersionAllocation>) {
    init {
        require(allocations.isNotEmpty()) { "Deployment split requires at least one version" }
        require(allocations.map { it.versionId }.distinct().size == allocations.size) { "Duplicate version in deployment split" }
        val total = allocations.sumOf { it.percentage }
        require(kotlin.math.abs(total - 100.0) <= 0.01) { "Deployment split percentages must sum to 100, got $total" }
    }

    val singleFullVersion: String? get() = allocations.singleOrNull()?.takeIf { it.percentage == 100.0 }?.versionId
}

@Serializable
data class WorkerDeployPlan(val spec: WorkerDeploySpec, val configurationDigest: String, val artifactDigest: String,
    val bundle: String?, val entry: String?, val previousVersion: String, val differences: List<ConfigDifference>,
    val unobservedSettings: List<String>, val gitSha: String, val runner: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val action: String = "apply",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rollbackTarget: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val predecessor: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val previousSplit: DeploymentSplit? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val targetSplit: DeploymentSplit? = null)

@Serializable
data class DeployReceipt(val node: NodeId, val environment: Environment, val service: ServiceRef, val run: String,
    val action: String, val gitSha: String, val runner: String, val planDigest: String, val artifactDigest: String,
    val remoteVersion: String?, val rollbackTarget: String?, val result: ReceiptStatus, val phase: String,
    val startedAtEpochMillis: Long, val finishedAtEpochMillis: Long, val healthStatus: Int? = null,
    val failure: String? = null, val server: ServerReleaseEvidence? = null)
