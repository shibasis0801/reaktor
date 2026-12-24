package dev.shibasis.reaktor.cluster

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class AdmissionConfig(
    val localSlots: Int = 1,
    val workerSlots: Int = 2,
    val workerHost: String = "m1-worker",
    val localReserveCores: Int = 4,
    val localReserveBytes: Long = 12L * 1_073_741_824,
    val slotMemoryBytes: Long = 8L * 1_073_741_824,
    val minimumDiskBytes: Long = 20L * 1_073_741_824,
    val observationMaxAgeMillis: Long = 30_000,
    val headlessOnWorker: Boolean = false,
) {
    init {
        require(localSlots in 1..4 && workerSlots in 1..3)
        require(workerHost != "local" && workerHost.matches(Regex("[A-Za-z0-9_.-]+")))
        require(localReserveCores >= 0 && localReserveBytes >= 0 && slotMemoryBytes > 0 && minimumDiskBytes >= 0 && observationMaxAgeMillis > 0)
    }
    val localWorkers: Int get() = if (localSlots == 1) 6 else 5
    fun workerParallelism(index: Int, occupied: Boolean): Int = if (index == 0 && !occupied) 10 else if (workerSlots == 3) 4 else 6
}

enum class AdmissionHost { Any, Local, Worker, Device, Headless }

data class AdmissionRequest(
    val id: String,
    val project: String,
    val tasks: List<String>,
    val host: AdmissionHost = AdmissionHost.Any,
    val requester: Requester = Requester(),
    val queuedAt: Long,
    val preferWorker: Boolean = false,
    val leaseMillis: Long = 60 * 60 * 1_000,
    val storageBytes: Long = 0,
) {
    init {
        require(leaseMillis in 1..43_200_000 && storageBytes >= 0)
        require(id.matches(Regex("[A-Za-z0-9_.-]{1,128}")))
        require(project.isNotBlank() && project.length <= 128 && tasks.isNotEmpty())
        require(tasks.all { it.matches(Regex(":?[A-Za-z_][A-Za-z0-9_.-]*(?::[A-Za-z_][A-Za-z0-9_.-]*)*")) })
    }
}

@Serializable
data class AdmissionRecord(
    val id: String, val project: String, val tasks: List<String>, val host: String, val slot: Int,
    val workers: Int, val requester: Requester, val queuedAt: Long, val admittedAt: Long, val lease: String,
    val expiresAt: Long? = null,
)

sealed interface AdmissionDecision {
    data class Waiting(val reasons: List<String>) : AdmissionDecision
    class Admitted(val record: AdmissionRecord, private val release: suspend () -> Unit) : AdmissionDecision {
        private val closing = Mutex()
        private var closed = false

        suspend fun finish() = closing.withLock {
            if (!closed) {
                release()
                closed = true
            }
        }
    }
}

fun interface ClusterAdmission {
    suspend fun admit(request: AdmissionRequest, status: ClusterStatus): AdmissionDecision
}

fun requesterIdentity(planItem: String? = null, environment: (String) -> String? = System::getenv, pid: Long = ProcessHandle.current().pid()): Requester {
    fun identity(name: String): String? = environment(name)?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,160}")) }
    val codex = identity("CODEX_THREAD_ID") ?: identity("CODEX_SESSION_ID")
    val claude = if (codex == null) identity("CLAUDE_CODE_SESSION_ID") ?: identity("CLAUDE_SESSION_ID") else null
    return Requester(if (codex != null) "Codex" else if (claude != null) "ClaudeCode" else null,
        planItem?.also { require(it.matches(Regex("[A-Za-z0-9_.:-]{1,160}"))) }, pid, codex ?: claude)
}
