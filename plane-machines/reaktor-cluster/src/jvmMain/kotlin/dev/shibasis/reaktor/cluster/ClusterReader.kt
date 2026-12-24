package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.cluster.maintenance.NativeLease
import dev.shibasis.reaktor.cluster.maintenance.configuredSlotRoots
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class ClusterReader(
    internal val state: Path = ClusterLocations.state(),
    private val probe: HostProbe = HostProbe(),
    private val now: () -> Long = System::currentTimeMillis,
    private val alive: (Long) -> Boolean = { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) },
    private val processStart: (Long) -> String? = { pid -> ProcessHandle.of(pid).flatMap { it.info().startInstant() }.orElse(null)?.let {
        DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault()).format(it)
    } },
    private val inspect: (Path) -> Lease = NativeLease::inspect,
    private val truthOverride: String? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private class CachedStatus(val value: ClusterStatus, val completed: TimeSource.Monotonic.ValueTimeMark)

    private val statusLock = Any()
    private var recent: CachedStatus? = null
    private var pending: Deferred<ClusterStatus>? = null
    private val lastGood = ConcurrentHashMap<Pair<String, String?>, Host>()

    val routerDirectory: Path get() = state

    fun admissionConfig(): AdmissionConfig {
        val settings = ClusterSettings(state).read()
        val source = requireNotNull(readObject(state.resolve("config.json"), mutableListOf())) { "Build router configuration is unavailable" }
        return AdmissionConfig(settings.localSlots, settings.workerSlots, source.string("host") ?: "m1-worker",
            headlessOnWorker = (source["headless_on_worker"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    fun status(): ClusterStatus = runBlocking { observeStatus(reuse = false) }

    fun gradleBuildHolds(): List<GradleBuildHold> {
        val problems = mutableListOf<String>()
        val local = (0..3).mapNotNull { index ->
            val name = if (index == 0) "local-gradle.lock" else "local-slot-$index.lock"
            if (!Files.isRegularFile(state.resolve("$name.holder.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@mapNotNull null
            val slot = gradleSlot(index, problems)
            val owner = slot.holder ?: return@mapNotNull null
            GradleBuildHold(owner.runId ?: "gradle-lease-${owner.pid}-$index", "local", index, owner.pid)
        }
        val routed = files(state.resolve("logs"), problems, ".json").mapNotNull { path ->
            val receipt = readObject(path, problems) ?: return@mapNotNull null
            if (receipt.string("finished") != null || receipt.long("exit_code") != null ||
                receipt.string("phase") in setOf("Queued", "Publishing", "Finished") || receipt.containsKey("pending_publications") ||
                (receipt["pending_xcode"] as? JsonPrimitive)?.booleanOrNull == true) return@mapNotNull null
            val owner = receipt["owner"] as? JsonObject ?: return@mapNotNull null
            val pid = owner.long("pid")?.takeIf { it > 0 && alive(it) } ?: return@mapNotNull null
            val started = owner.string("started") ?: return@mapNotNull null
            if (processStart(pid) != started) return@mapNotNull null
            val host = receipt.string("worker")?.takeUnless { it == "Unknown" }
            GradleBuildHold(receipt.string("run_id") ?: path.fileName.toString().removeSuffix(".json"), host,
                host?.let { receipt.long(if (it == "local") "local_slot" else "worker_slot")?.toInt() ?: 0 }, pid)
        }
        return (local + routed).distinctBy { it.id to it.host }
    }

    fun gradleLease(): GradleLeaseStatus {
        val problems = mutableListOf<String>()
        val slots = (0..3).map { gradleSlot(it, problems) }
        return GradleLeaseStatus(now(), slots, queue(problems), problems)
    }

    private fun gradleSlot(index: Int, problems: MutableList<String>): GradleSlot {
        val name = if (index == 0) "local-gradle.lock" else "local-slot-$index.lock"
        val path = state.resolve(name)
        val metadata = state.resolve("$name.holder.json")
        val lease = inspect(path)
        val details = if (lease.state == "Held" && Files.isRegularFile(metadata, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            readObject(metadata, problems) else null
        val holder = details?.let {
            val pid = it.long("pid")?.takeIf { value -> value > 0 && alive(value) }
            val since = it.long("since")
            if (pid != null && since != null && inspect(path).state == "Held")
                GradleHolder(pid, it.label("who"), it.label("command"), it.label("folder"), since, it.label("runId"),
                    if (it.string("admission") == "background") "background" else "foreground")
            else null
        }
        return GradleSlot(index, lease, holder)
    }

    internal suspend fun observeStatus(reuse: Boolean = true): ClusterStatus {
        val reading = synchronized(statusLock) {
            recent?.takeIf { reuse && it.completed.elapsedNow() < StatusReuse }?.let { return it.value }
            pending ?: StatusScope.async(start = CoroutineStart.LAZY) {
                var result: ClusterStatus? = null
                try {
                    (withTimeoutOrNull(RefreshBudget) { refreshStatus() } ?: timedOutStatus()).also { result = it }
                } finally {
                    synchronized(statusLock) {
                        result?.let { recent = CachedStatus(it, TimeSource.Monotonic.markNow()) }
                        pending = null
                    }
                }
            }.also { pending = it }
        }
        return withTimeoutOrNull(StatusBudget) { reading.await() } ?: timedOutStatus()
    }

    private suspend fun refreshStatus(): ClusterStatus = coroutineScope {
        val at = now()
        val problems = mutableListOf<String>()
        val config = runInterruptible {
            readObject(state.resolve("config.json"), problems).also {
                runCatching { configuredSlotRoots(state, it ?: JsonObject(emptyMap())) }
                    .onFailure { problems += "Configured slot root is invalid or contains a symlink" }
            }
        }
        val remote = config?.string("host") ?: "m1-worker"
        val remoteEndpoints = runCatching { ClusterTransport.endpoints(config, remote) }
            .getOrElse { listOf(TransportEndpoint(remote, ClusterTransport.inferKind(remote, isPrimary = true), 1, 3)) }
        val localReading = async { readHost("local", emptyList()) }
        val remoteReading = async { readHost(remote, remoteEndpoints) }
        val jobs = runInterruptible { jobs(limit = 500) }
        problems += jobs.problems
        val slots = runInterruptible {
            slots(config).map { slot -> slot.copy(job = if (slot.lease.state == "Held") jobs.jobs.firstOrNull {
                it.host == slot.host && (it.slot ?: 0) == slot.index && it.state == "Running" && it.phase != "Publishing"
            }?.id else null) }
        }
        val queue = runInterruptible { queue(problems) }
        val storage = runInterruptible { storage(problems) }
        val hosts = listOf(localReading.await(), remoteReading.await()).map { host ->
            host.problem?.let { problems += "${host.id}: $it" }
            host.copy(truth = truthOverride ?: host.truth,
                processes = host.processes?.let { it.copy(truth = truthOverride ?: it.truth) })
        }
        ClusterStatus(at, hosts, slots, queue, storage,
            truthOverride ?: if (problems.isEmpty() && jobs.truth != "Partial" && storage.truth == "Source") "Live" else "Partial", problems.distinct())
    }

    private suspend fun readHost(id: String, endpoints: List<TransportEndpoint>): Host {
        val primarySsh = endpoints.firstOrNull()?.ssh
        val key = id to primarySsh
        val reading = withTimeoutOrNull(ProbeBudget) { runInterruptible { probe.read(id, endpoints) } }
            ?: probe.unavailable(id, primarySsh, "Capacity probe timed out")
        if (reading.state == "Reachable") {
            lastGood[key] = reading
            return reading
        }
        return lastGood[key]?.stale(reading.problem ?: "Capacity probe unavailable") ?: reading
    }

    private fun timedOutStatus(): ClusterStatus {
        val problem = "Cluster status refresh timed out"
        val hosts = synchronized(statusLock) { recent?.value?.hosts }.orEmpty().map { it.stale(problem) }
        return ClusterStatus(now(), hosts, emptyList(), emptyList(),
            Storage(emptyList(), null, null, null, "Unknown"), if (hosts.isEmpty()) "Unknown" else "Partial", listOf(problem))
    }

    private fun Host.stale(reason: String) =
        copy(truth = "Stale", problem = reason, processes = processes?.copy(truth = "Stale", problem = reason))

    private fun requestedTasks(arguments: List<String>): List<String> {
        val tasks = mutableListOf<String>()
        val taskPath = Regex(":?[A-Za-z_][A-Za-z0-9_.-]*(?::[A-Za-z_][A-Za-z0-9_.-]*)*")
        val valuedOptions = setOf("--tests", "-x", "--exclude-task")
        var optionValue = false
        for (argument in arguments) {
            when {
                optionValue -> optionValue = false
                argument in valuedOptions -> optionValue = true
                argument.matches(taskPath) -> tasks += argument
            }
        }
        return tasks
    }

    fun jobs(limit: Int = 100, since: Long = now() - 86_400_000): ClusterJobs {
        require(limit in 1..500)
        val problems = mutableListOf<String>()
        val paths = files(state.resolve("logs"), problems, ".json")
        val ordered = paths.sortedByDescending { it.fileName.toString() }
        val records = ordered.mapNotNull { path ->
            val record = readObject(path, problems) ?: return@mapNotNull null
            val started = timestamp(record.string("started"))
            val finished = timestamp(record.string("finished"))
            val owner = record["owner"] as? JsonObject
            val pid = owner?.long("pid")
            val ownerStart = owner?.string("started")
            val exit = record.long("exit_code")?.toInt()
            val recordedPhase = record.string("phase")?.takeIf { it in setOf("Queued", "Synchronizing", "Executing", "Collecting", "Publishing", "Finished") }
            val publishing = record.containsKey("pending_publications") ||
                (record["pending_xcode"] as? JsonPrimitive)?.booleanOrNull == true || recordedPhase == "Publishing"
            val status = when {
                finished != null -> if ((record["cancelled"] as? JsonPrimitive)?.booleanOrNull == true) "Cancelled" else "Finished"
                pid != null && !alive(pid) -> "Abandoned"
                publishing -> if (pid == null || ownerStart != null && processStart(pid)?.let { it != ownerStart } == true) "Abandoned" else "Publishing"
                exit != null -> "Finished"
                pid != null && ownerStart != null -> processStart(pid)?.let { if (it == ownerStart) "Running" else "Abandoned" } ?: "Unknown"
                else -> "Unknown"
            }
            val phase = when (status) {
                "Finished", "Cancelled" -> "Finished"
                "Abandoned" -> "Abandoned"
                "Publishing" -> "Publishing"
                else -> recordedPhase ?: if (status == "Running") "Running" else "Unknown"
            }
            val executionHost = record.string("worker")?.takeUnless { it == "Unknown" }
            val phaseHost = if (phase in setOf("Finished", "Abandoned", "Unknown", "Running")) null else {
                record.string("phase_host")?.takeIf { it == "local" || it == executionHost }
                    ?: when (phase) { "Publishing" -> "local"; "Executing" -> executionHost; else -> null }
            }
            if ((finished ?: started)?.let { it < since } == true && status !in setOf("Running", "Publishing")) return@mapNotNull null
            val tasks = runCatching { record["tasks"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.let(::requestedTasks) }.getOrNull().orEmpty()
            val log = path.resolveSibling(path.fileName.toString().removeSuffix(".json") + ".log")
            Job(record.string("run_id") ?: path.fileName.toString().removeSuffix(".json"),
                record.string("project") ?: "Unknown", tasks, status, record.string("worker") ?: "Unknown",
                record.long(if (executionHost == "local") "local_slot" else "worker_slot")?.toInt(),
                Requester(owner?.string("seat"), owner?.string("plan_item"), pid, owner?.string("session")),
                record.double("queue_seconds")?.let { wait -> started?.minus((wait * 1000).toLong()) }, started, finished,
                record.double("queue_seconds"), exit, path.toString(), log.takeIf(Files::isRegularFile)?.toString(),
                when { record.string("copy_error") != null -> "Failed"; finished == null -> "Pending"; else -> "Complete" },
                truthOverride ?: if (status == "Unknown") "Partial" else "Source", phase, executionHost, phaseHost)
        }
        val waiting = queue(problems).map { waiter ->
            Job(waiter.id, waiter.project ?: "Unknown", waiter.tasks, "Queued",
                "Unknown", null, Requester(pid = waiter.pid), waiter.queuedAt, null, null,
                waiter.queuedAt?.let { (now() - it).coerceAtLeast(0) / 1000.0 }, null,
                state.resolve("local-gradle.line").resolve(waiter.id).toString(), null, "Pending",
                truthOverride ?: if (waiter.project == null) "Partial" else "Source",
                phase = "Queued", blocker = JobBlocker(
                    if (waiter.reason.startsWith("Waiting for available host capacity")) "Capacity" else "LocalLease",
                    waiter.reason, host = if (waiter.reason.startsWith("Waiting for available host capacity")) null else "local"))
        }
        val page = waiting + records
        if (page.size > limit) problems += "Job page truncated to $limit of ${page.size} records"
        return ClusterJobs(now(), page.take(limit), truthOverride ?: if (problems.isEmpty() && page.none { it.truth == "Partial" }) "Source" else "Partial", problems)
    }

    private fun slots(config: JsonObject?): List<Slot> {
        val remote = config?.string("host") ?: "m1-worker"
        val root = config?.string("remote_root") ?: "Unknown"
        val count = config?.long("worker_slots")?.toInt()?.coerceIn(1, 3) ?: 2
        val workers = config?.long("worker_slot_max_workers")?.toInt()?.coerceIn(1, 64) ?: 6
        fun slot(host: String, index: Int, parallelism: Int, tree: String, file: String): Slot = Slot(host, index,
            parallelism, tree, inspect(state.resolve(file)).let { it.copy(truth = truthOverride ?: it.truth) })
        val localWorkers = config?.long("local_max_workers")?.toInt()?.coerceIn(1, 64) ?: 6
        val localSlotWorkers = config?.long("local_slot_max_workers")?.toInt()?.coerceIn(1, 64) ?: minOf(localWorkers, 4)
        val localCount = config?.long("local_slots")?.toInt()?.coerceIn(1, 4) ?: 1
        val localRoot = config?.string("local_slots_root") ?: state.resolve("slots").toString()
        val local = listOf(
            slot("local", 0, localWorkers, ClusterLocations.workspace(state).toString(), "local-gradle.lock"),
            slot("local", 1, localSlotWorkers, "$localRoot/local-1", "local-slot-1.lock"),
            slot("local", 2, localSlotWorkers, "$localRoot/local-2", "local-slot-2.lock"),
            slot("local", 3, localSlotWorkers, "$localRoot/local-3", "local-slot-3.lock"),
        ).filter { it.index < localCount || it.lease.state == "Held" }
        return local +
            (0..2).map { index -> slot(remote, index, if (index == 0) 10 else workers,
                if (index == 0) root else "$root/.remote-dev/slots/job-$index",
                if (index == 0) "worker-gradle.lock" else "worker-slot-$index.lock") }
                .filter { it.index < count || it.lease.state == "Held" }
    }

    private fun queue(problems: MutableList<String>): List<Waiter> = files(state.resolve("local-gradle.line"), problems).mapNotNull { path ->
        val name = path.fileName.toString()
        val match = Regex("~?(\\d+)-(\\d+)-[A-Za-z0-9]+$").matchEntire(name) ?: return@mapNotNull null
        val pid = match.groupValues[2].toLongOrNull()
        if (pid == null || !alive(pid)) return@mapNotNull null
        val held = inspect(path)
        if (held.state != "Held") return@mapNotNull null
        val text = runCatching {
            require(Files.size(path) <= 32768)
            Files.readString(path).trim()
        }.getOrDefault("")
        val details = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val project = details?.string("project")?.takeIf { it.isNotBlank() && it.length <= 256 }
        val tasks = runCatching { details?.get("tasks")?.jsonArray?.take(128)?.mapNotNull {
            (it as? JsonPrimitive)?.content?.takeIf { task -> task.isNotBlank() && task.length <= 1024 }
        } }.getOrNull().orEmpty()
        val aside = text == "aside" || (details?.get("aside") as? JsonPrimitive)?.booleanOrNull == true
        Waiter(name, pid, match.groupValues[1].toLongOrNull()?.div(1_000_000),
            if (aside) "Waiting for available host capacity" else "Waiting for the local Gradle lease",
            truthOverride ?: "Live", project, tasks, details?.label("who"), details?.label("command"),
            details?.label("folder"), details?.label("runId"), if (name.startsWith('~')) "background" else "foreground")
    }.sortedBy { it.id }

    private fun storage(problems: MutableList<String>): Storage {
        val value = readObject(state.resolve("storage-budget.json"), problems)
            ?: return Storage(emptyList(), null, null, null, truthOverride ?: "Unknown")
        val observed = value.double("finished_epoch")?.times(1000)?.toLong()
        val truth = truthOverride ?: if (observed == null || now() - observed > 600_000) "Stale" else "Source"
        val budgets = listOf("remote", "tmp").map { name ->
            val budget = value[name] as? JsonObject
            StorageBudget(name, budget?.long("limit_bytes"), budget?.long("bytes_after"),
                (budget?.get("within_limit") as? JsonPrimitive)?.booleanOrNull, truth)
        }
        return Storage(budgets, value.long("free_bytes_after"), value.long("minimum_free_bytes"), observed, truth)
    }

    private fun files(directory: Path, problems: MutableList<String>, suffix: String? = null): List<Path> {
        if (!Files.exists(directory)) return emptyList()
        return try {
            Files.list(directory).use { stream ->
                val paths = stream.filter { (suffix == null || it.fileName.toString().endsWith(suffix)) &&
                    Files.isRegularFile(it) && !Files.isSymbolicLink(it) }.limit(20_001).toList()
                if (paths.size > 20_000) problems += "Directory enumeration exceeded 20000 entries; global recency is unknown: ${directory.fileName}"
                if (paths.size > 2000) problems += "Source page limited to the newest 2000 enumerated entries: ${directory.fileName}"
                paths.take(20_000).sortedByDescending { it.fileName.toString() }.take(2000)
            }
        } catch (_: Exception) { problems += "Directory unavailable: ${directory.fileName}"; emptyList() }
    }

    private fun readObject(path: Path, problems: MutableList<String>): JsonObject? {
        if (!Files.exists(path)) { problems += "Source unavailable: ${path.fileName}"; return null }
        return try {
            require(!Files.isSymbolicLink(path) && Files.size(path) <= 1_048_576)
            json.parseToJsonElement(Files.readString(path)) as JsonObject
        } catch (_: Exception) { problems += "Source unreadable: ${path.fileName}"; null }
    }

    private fun timestamp(value: String?): Long? = value?.let {
        runCatching { Instant.parse(it).toEpochMilli() }.getOrElse { _ ->
            runCatching { LocalDateTime.parse(it).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()
        }
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeUnless { it.content == "null" }?.content
    private fun JsonObject.label(key: String): String? = string(key)?.takeIf {
        it.isNotBlank() && it.length <= 4096 && it.none(Char::isISOControl)
    }
    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.double(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull

    companion object {
        private val StatusReuse = 3.seconds
        private val ProbeBudget = 8.seconds
        private val RefreshBudget = 12.seconds
        private val StatusBudget = 15.seconds
        private val StatusScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val Readers = ConcurrentHashMap<Path, ClusterReader>()

        fun shared(state: Path): ClusterReader =
            Readers.computeIfAbsent(state.toAbsolutePath().normalize()) { ClusterReader(it) }
    }
}
