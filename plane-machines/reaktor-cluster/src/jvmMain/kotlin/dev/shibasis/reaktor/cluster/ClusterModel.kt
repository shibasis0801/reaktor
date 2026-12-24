package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.graph.core.GraphShape
import kotlinx.serialization.Serializable

@Serializable
data class Capacity(
    val cores: Int? = null,
    val memoryBytes: Long? = null,
    val cpuIdlePercent: Double? = null,
    val memoryFreePercent: Double? = null,
    val pressure: Int? = null,
    val compressedBytes: Long? = null,
    val swapBytes: Long? = null,
    val diskFreeBytes: Long? = null,
    val load: Double? = null,
)

@Serializable
data class ThermalSensor(
    val name: String,
    val celsius: Double,
)

@Serializable
data class HostVitals(
    val chip: String? = null,
    val osVersion: String? = null,
    val uptimeSeconds: Long? = null,
    val loadAvg1: Double? = null,
    val loadAvg5: Double? = null,
    val loadAvg15: Double? = null,
    val cpuTempC: Double? = null,
    val socPeakTempC: Double? = null,
    val nandTempC: Double? = null,
    val batteryTempC: Double? = null,
    val thermalState: String? = null,
    val gpuUtilizationPercent: Double? = null,
    val systemPowerWatts: Double? = null,
    val batteryPercent: Int? = null,
    val batteryState: String? = null,
    val batteryHealthPercent: Int? = null,
    val batteryCycles: Int? = null,
    val diskTotalBytes: Long? = null,
    val sensors: List<ThermalSensor> = emptyList(),
)

@Serializable
data class HostTransport(
    val kind: String,
    val sshTarget: String? = null,
    val configuredTarget: String? = null,
    val degraded: Boolean = false,
    val rttMillis: Double? = null,
    val interfaceName: String? = null,
    val address: String? = null,
    val fallbackReason: String? = null,
)

@Serializable
data class Host(
    val id: String,
    val ssh: String? = null,
    val roles: List<String>,
    val state: String,
    val capacity: Capacity? = null,
    val observedAt: Long,
    val truth: String,
    val problem: String? = null,
    val processes: HostProcesses? = null,
    val vitals: HostVitals? = null,
    val transport: HostTransport? = null,
)

@Serializable
data class HostProcess(val pid: Long, val name: String, val cpuPercent: Double? = null, val memoryBytes: Long? = null, val role: String? = null)

val HostProcess.roleLabel: String? get() = role?.let(::componentName)

fun componentName(role: String): String = when (role) {
    "hangar-host" -> "Hangar host"
    "hangar-window" -> "Hangar window"
    "mcp-relay" -> "MCP relay"
    "kotlin-daemon" -> "Kotlin daemon"
    "gradle-daemon" -> "Gradle daemon"
    "gradle-client" -> "Gradle client"
    "idb-companion" -> "iPhone forwarder"
    "typescript-indexer" -> "TypeScript indexer"
    "tooling:remote-dev" -> "Build router"
    "tooling:dev-storage" -> "Storage agent"
    else -> role.removePrefix("tooling:")
}

@Serializable
data class HostProcesses(val observedAt: Long, val processes: List<HostProcess>, val truth: String, val problem: String? = null)

@Serializable
data class Lease(val path: String, val state: String, val pid: Long? = null, val truth: String = "Live")

@Serializable
data class Slot(val host: String, val index: Int, val workers: Int, val tree: String, val lease: Lease, val job: String? = null)

@Serializable
data class Requester(val seat: String? = null, val planItem: String? = null, val pid: Long? = null, val session: String? = null)

@Serializable
data class Job(val id: String, val project: String, val tasks: List<String>, val state: String,
    val host: String, val slot: Int? = null, val requester: Requester, val queuedAt: Long? = null, val startedAt: Long? = null,
    val finishedAt: Long? = null, val waitSeconds: Double? = null, val exitCode: Int? = null, val receipt: String,
    val log: String? = null, val copyBack: String, val truth: String = "Source",
    val phase: String = "Unknown", val executionHost: String? = null, val phaseHost: String? = null,
    val blocker: JobBlocker? = null)

@Serializable
data class JobBlocker(val kind: String, val reason: String, val host: String? = null, val jobId: String? = null)

@Serializable
data class Waiter(val id: String, val pid: Long? = null, val queuedAt: Long? = null, val reason: String, val truth: String,
    val project: String? = null, val tasks: List<String> = emptyList(), val who: String? = null,
    val command: String? = null, val folder: String? = null, val runId: String? = null, val admission: String = "foreground")

data class GradleBuildHold(val id: String, val host: String?, val slot: Int?, val pid: Long)

@Serializable
data class GradleHolder(val pid: Long, val who: String?, val command: String?, val folder: String?, val since: Long,
    val runId: String? = null, val admission: String = "foreground")

@Serializable
data class GradleSlot(val index: Int, val lease: Lease, val holder: GradleHolder? = null)

@Serializable
data class GradleLeaseStatus(val observedAt: Long, val slots: List<GradleSlot>, val waiters: List<Waiter>,
    val problems: List<String> = emptyList())

@Serializable
data class StorageBudget(val name: String, val limitBytes: Long? = null, val bytes: Long? = null, val withinLimit: Boolean? = null,
    val truth: String = "Source")

@Serializable
data class Storage(val budgets: List<StorageBudget>, val freeBytes: Long? = null, val minimumFreeBytes: Long? = null,
    val observedAt: Long? = null, val truth: String)

@Serializable
data class ClusterStatus(val observedAt: Long, val hosts: List<Host>, val slots: List<Slot>,
    val queue: List<Waiter>, val storage: Storage, val truth: String, val problems: List<String> = emptyList())

@Serializable
data class ClusterJobs(val observedAt: Long, val jobs: List<Job>, val truth: String, val problems: List<String> = emptyList())

@Serializable
data class ClusterTask(
    val id: String, val title: String, val provider: String, val state: String,
    val host: String? = null, val startedAt: Long, val updatedAt: Long,
    val workingDirectory: String? = null, val truth: String = "Source",
    val pendingCount: Int = 0, val lastTool: String? = null, val failure: String? = null,
    val revision: Long = 0, val recovery: String? = null,
    @Serializable(with = ClusterWorkflowCodec::class)
    val workflow: GraphShape? = null,
    val workspaceRoot: String? = null, val workspaceKey: String? = null,
    val ownerIncarnation: String? = null,
)

@Serializable
data class ClusterTasks(
    val observedAt: Long, val tasks: List<ClusterTask>, val truth: String,
    val problems: List<String> = emptyList(),
)
