package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

@Serializable
data class HostedWorkspace(val root: String, val plus: Boolean = false, val connector: Boolean = false)

@Serializable
data class HostedState(val root: String, val thread: String, val serving: Boolean, val failure: String? = null)

@Serializable
data class HostProcessStatus(
    val processId: Long,
    val activeLabel: String,
    val workspaces: List<HostedState>,
    val backends: Map<Int, Int>,
)

@Serializable
internal data class HostRequest(
    val action: String,
    val root: String? = null,
    val force: Boolean = false,
    val drainTimeoutMillis: Long? = null,
)

@Serializable
internal data class HostReply(
    val ok: Boolean, val failure: String? = null, val workspaces: List<HostedState> = emptyList(), val processId: Long = 0,
    val backends: Map<Int, Int> = emptyMap(),
)

object AgentServiceHost {
    const val Label = "build.reaktor.kernel"
    internal const val AlternateLabel = "$Label.next"
    private const val OpenMillis = 5 * 60 * 1000L
    private const val DrainMillis = 15 * 60 * 1000L
    private const val BootMillis = 2 * 60 * 1000L
    private const val StopMillis = 75_000L
    private const val RetireGraceMillis = 25_000L
    private const val DetachMillis = 3 * 60 * 1000L
    internal const val SweepMillis = 60_000L
    internal const val PostUpgradeKeepImages = 2
    private val workspaceListLock = Any()

    fun directory(home: File = File(System.getProperty("user.home"))): Path = home.toPath().resolve(".reaktor").resolve("kernel")

    fun pruneRuntime(keepDays: Int, keepImages: Int, apply: Boolean = false): KernelRuntimePruneResult =
        pruneServiceImages(directory(), keepDays, keepImages, apply,
            listOf(Label, AlternateLabel).map { launchAgents().resolve("$it.plist") })

    fun hosted(directory: Path = directory()): List<HostedWorkspace> = directory.resolve("workspaces.json").let { file ->
        if (!Files.isRegularFile(file)) emptyList()
        else ConductorJson.decodeFromString(ListSerializer(HostedWorkspace.serializer()), Files.readString(file))
    }

    internal fun vanished(workspace: HostedWorkspace): Boolean {
        val path = Path.of(workspace.root)
        return Files.notExists(path) || Files.exists(path) && !Files.isDirectory(path)
    }

    internal fun canonicalRoot(root: String): String =
        runCatching { Path.of(root).toRealPath().toString() }.getOrElse { File(root).canonicalPath }

    internal fun deduplicateWorkspaces(workspaces: List<HostedWorkspace>): List<HostedWorkspace> {
        if (workspaces.size <= 1) return workspaces
        val byCanonical = LinkedHashMap<String, HostedWorkspace>(workspaces.size)
        for (workspace in workspaces) {
            val key = canonicalRoot(workspace.root)
            // Keep the most recent entry at its latest position so primary selection reflects latest admit().
            byCanonical.remove(key)
            byCanonical[key] = workspace
        }
        return byCanonical.values.toList()
    }

    internal fun selectPrimary(workspaces: List<HostedWorkspace>, preferredRoot: String?): HostedWorkspace? {
        if (workspaces.isEmpty()) return null
        val preferred = preferredRoot?.takeIf(String::isNotBlank)?.let(::canonicalRoot)
        if (preferred != null) {
            workspaces.firstOrNull { canonicalRoot(it.root) == preferred }?.let { return it }
        }
        return workspaces.last()
    }

    internal fun availableWorkspaces(directory: Path, report: (String) -> Unit = System.err::println): List<HostedWorkspace> {
        val current = hosted(directory)
        val hasVanished = current.any(::vanished)
        val deduplicated = if (hasVanished) null else deduplicateWorkspaces(current)
        if (!hasVanished && deduplicated == current) return current
        val removed = mutableListOf<HostedWorkspace>()
        val available = edit(directory) { workspaces ->
            val (missing, present) = workspaces.partition(::vanished)
            removed += missing
            deduplicateWorkspaces(present)
        }
        removed.distinctBy(HostedWorkspace::root).forEach {
            report("The kernel dropped a vanished workspace: ${it.root.replace('\n', ' ').replace('\r', ' ')}")
        }
        return available
    }

    fun hosts(root: File, directory: Path = directory()): Boolean = hosted(directory).any { it.root == root.canonicalPath }

    fun states(directory: Path = directory()): List<HostedState>? = runCatching { ask(HostRequest("list"), directory).workspaces }.getOrNull()

    fun status(directory: Path = directory()): HostProcessStatus? = runCatching {
        val reply = ask(HostRequest("list"), directory)
        if (!reply.ok || reply.processId <= 0L) null
        else HostProcessStatus(reply.processId, activeLabel(directory), reply.workspaces, reply.backends)
    }.getOrNull()

    @Synchronized fun connect(root: File, command: List<String>, plus: Boolean = false, directory: Path = directory()): AgentWorkspaceConnection {
        AgentWorkspaceRoots.refusal(root)?.let { throw IllegalArgumentException(it) }
        val workspace = HostedWorkspace(root.canonicalPath, plus)
        if (!plus || workspace in hosted(directory)) runCatching { AgentWorkspaceConnection.open(root, allowStart = false) }.getOrNull()?.let { return it }
        admit(workspace, directory)
        start(command, directory)
        ask(HostRequest("open", workspace.root), directory, OpenMillis).failure?.let { error("The kernel could not open ${root.path}: $it") }
        return AgentWorkspaceConnection.open(root, allowStart = false)
    }

    /** Starts the resident host and triggers workspace opening asynchronously once its control socket responds. */
    @Synchronized fun startHost(
        root: File,
        command: List<String>,
        plus: Boolean = false,
        directory: Path = directory(),
    ) {
        AgentWorkspaceRoots.refusal(root)?.let { throw IllegalArgumentException(it) }
        val workspace = HostedWorkspace(root.canonicalPath, plus)
        admit(workspace, directory)
        start(command, directory)
        runCatching { ask(HostRequest("ensure", workspace.root), directory, patienceMillis = 2_000L) }
    }

    suspend fun move(root: File, command: List<String>, directory: Path = directory()): AgentWorkspaceConnection {
        AgentWorkspaceRoots.refusal(root)?.let { throw IllegalArgumentException(it) }
        val legacy = launchAgents().resolve("${AgentBackgroundService.label(root)}.plist")
        runCatching { AgentWorkspaceConnection.open(root, allowStart = false) }.getOrNull()?.let { owner ->
            val processId = try { requireNotNull(owner.info().service) { "The workspace owner did not report its process" }.processId }
                catch (failure: Exception) { owner.close(); throw failure }
            if (processId == hostProcessId(directory)) { retire(root); return owner }
            try {
                drain(listOf(owner))
                try {
                    AgentBackgroundService.stop(root)
                    withTimeout(30000) { while (alive(processId)) delay(100) }
                } catch (failure: Exception) {
                    runCatching { activeRuns(owner, drain = false) }
                    throw failure
                }
            } finally { owner.close() }
        }
        val connection = try { connect(root, command, directory = directory) } catch (failure: Exception) {
            if (Files.exists(legacy)) AgentBackgroundService.run(listOf("/bin/launchctl", "bootstrap", domain(), legacy.toString()))
            throw failure
        }
        retire(root)
        return connection
    }

    suspend fun upgrade(
        command: List<String>,
        directory: Path = directory(),
        preferredRoot: String? = null,
        force: Boolean = false,
        drainTimeoutMillis: Long? = null,
    ): List<String> = upgrade(command, directory, launchd(), preferredRoot, force, drainTimeoutMillis)

    internal suspend fun upgrade(
        command: List<String>,
        directory: Path,
        jobs: LaunchAgents,
        preferredRoot: String? = null,
        force: Boolean = false,
        drainTimeoutMillis: Long? = null,
    ): List<String> {
        privateDirectory(directory)
        FileChannel.open(directory.resolve("upgrade.lock"), CREATE, WRITE).use { channel -> channel.lock().use {
            val old = ask(HostRequest("list"), directory)
            check(old.ok && old.processId > 0) { "The current kernel host did not identify itself" }
            val workspaces = availableWorkspaces(directory)
            val owners = workspaces.mapNotNull { runCatching { AgentWorkspaceConnection.open(File(it.root), allowStart = false) }.getOrNull() }
            try {
                if (force) {
                    val graceMillis = minOf(drainTimeoutMillis ?: 5_000L, 5_000L).coerceAtLeast(1_000L)
                    val drained = withTimeoutOrNull(graceMillis) {
                        while (owners.sumOf { activeRuns(it, drain = true) } > 0) delay(250)
                        true
                    } == true
                    if (!drained) {
                        System.err.println("Kernel host upgrade proceeding with --force while external workspace runs remain active.")
                    }
                } else {
                    drain(owners, drainTimeoutMillis ?: DrainMillis)
                }
                if (old.backends.isNotEmpty()) {
                    replace(command, directory, old, jobs, force = force, drainTimeoutMillis = drainTimeoutMillis)
                } else {
                    replaceCold(command, directory, old.processId, jobs)
                }
                val reopened = reopenPrimary(directory, preferredRoot) { workspace ->
                    ask(HostRequest("open", workspace.root), directory, OpenMillis).failure
                }
                pruneAfterUpgrade(directory, listOf(Label, AlternateLabel).map(jobs::plist))
                return reopened
            } catch (failure: Exception) {
                owners.forEach { runCatching { activeRuns(it, drain = false) } }
                throw failure
            } finally { owners.forEach { it.close() } }
        } }
    }

    private suspend fun replaceCold(command: List<String>, directory: Path, oldPid: Long, jobs: LaunchAgents) {
        FileChannel.open(directory.resolve("install.lock"), CREATE, WRITE).use { channel -> channel.lock().use {
            val label = activeLabel(directory)
            check(jobs.loaded(label) && !jobs.loaded(otherLabel(label))) { "Expected only the kernel launchd job $label" }
            val plist = jobs.plist(label)
            val previous = Files.readString(plist)
            val content = configuration(snapshotServiceCommand(command, directory), directory, label)
            atomicWrite(plist, content)
            val stop = jobs.stop(label, oldPid)
            var bootAttempted = false
            try {
                stop.await()
                awaitHostExit(directory)
                bootAttempted = true
                jobs.start(label)
                awaitHostStart(directory, oldPid, label, jobs)
                atomicWrite(directory.resolve("launch-agent.plist"), content)
            } catch (failure: Exception) {
                withContext(NonCancellable) {
                    runCatching {
                        atomicWrite(plist, previous)
                        val cleanup = if (bootAttempted) jobs.stop(label, respondingPid(directory)) else stop
                        try {
                            cleanup.await()
                        } catch (unsettled: IllegalStateException) {
                            val serving = respondingPid(directory)
                            if (!jobs.serving(label, serving) || (!bootAttempted && serving != oldPid)) throw unsettled
                            if (bootAttempted) {
                                atomicWrite(plist, content)
                                atomicWrite(directory.resolve("launch-agent.plist"), content)
                            }
                            return@runCatching
                        }
                        restartPrevious(directory, label, cleanup.previousPid, jobs)
                    }.onFailure(failure::addSuppressed)
                }
                throw failure
            }
        } }
    }

    private suspend fun awaitHostExit(directory: Path) {
        FileChannel.open(directory.resolve("host.lock"), CREATE, WRITE).use { channel ->
            withTimeout(60_000) {
                while (tryLock(channel)?.use { true } != true) delay(100)
            }
        }
    }

    private suspend fun awaitHostStart(directory: Path, previousPid: Long, label: String, jobs: LaunchAgents) {
        withTimeout(BootMillis) {
            while (true) {
                val process = respondingPid(directory)
                if (process != previousPid && jobs.serving(label, process)) return@withTimeout
                delay(100)
            }
        }
    }

    private suspend fun restartPrevious(directory: Path, label: String, exitingPid: Long, jobs: LaunchAgents) {
        awaitHostExit(directory)
        try {
            jobs.start(label)
        } catch (failure: Exception) {
            if (!jobs.loaded(label)) throw failure
        }
        awaitHostStart(directory, exitingPid, label, jobs)
    }

    private fun respondingPid(directory: Path): Long = runCatching {
        ask(HostRequest("list"), directory, patienceMillis = 1000).takeIf { it.ok }?.processId
    }.getOrNull() ?: 0

    private suspend fun replace(
        command: List<String>,
        directory: Path,
        old: HostReply,
        jobs: LaunchAgents,
        force: Boolean = false,
        drainTimeoutMillis: Long? = null,
    ) {
        val previousLabel = activeLabel(directory)
        val nextLabel = otherLabel(previousLabel)
        val plist = jobs.plist(nextLabel)
        check(!jobs.loaded(nextLabel) && !Files.exists(plist)) { "Another kernel replacement already has $nextLabel" }
        val previous = Files.readString(jobs.plist(previousLabel))
        val transfer = AgentHostReplacement.create(directory, HostBackends(old.processId, old.backends))
        var candidatePid = 0L
        suspend fun awaitCandidate() {
            withTimeout(BootMillis) {
                while (activeLabel(directory) != nextLabel || !jobs.serving(nextLabel, respondingPid(directory))) delay(100)
            }
        }
        try {
            val content = configuration(snapshotServiceCommand(command, directory), directory, nextLabel, transfer.token)
            atomicWrite(plist, content)
            val boot = jobs.bootstrap(nextLabel)
            check(boot.first == 0) { "Could not prepare the replacement kernel: ${boot.second.take(500)}" }
            val candidate = withTimeout(BootMillis) {
                var ready = transfer.candidate
                while (ready == null) { delay(100); ready = transfer.candidate }
                ready
            }
            candidatePid = candidate.process
            check(candidatePid != old.processId && alive(candidatePid)) { "The replacement kernel exited during preparation" }
            val reply = ask(
                HostRequest("replace", transfer.token, force = force, drainTimeoutMillis = drainTimeoutMillis),
                directory,
                OpenMillis,
            )
            check(reply.ok) { reply.failure ?: "The old kernel could not hand over its listeners" }
            awaitCandidate()
        } catch (failure: Exception) {
            val recoveredCandidate = withContext(NonCancellable) {
                runCatchingCancellable {
                    if (transfer.abandonUnlessReleased { activeLabel(directory) == nextLabel }) {
                        jobs.stop(nextLabel, candidatePid).await()
                        Files.deleteIfExists(plist)
                        transfer.clear()
                        awaitHostStart(directory, 0, previousLabel, jobs)
                        return@runCatchingCancellable false
                    }
                    if (runCatchingCancellable { awaitCandidate() }.isSuccess) return@runCatchingCancellable true
                    jobs.stop(nextLabel, candidatePid).await()
                    jobs.stop(previousLabel, old.processId).await()
                    Files.deleteIfExists(plist)
                    transfer.clear()
                    atomicWrite(jobs.plist(previousLabel), previous)
                    atomicWrite(directory.resolve("launch-agent.plist"), previous)
                    atomicWrite(directory.resolve("active-label"), previousLabel)
                    restartPrevious(directory, previousLabel, old.processId, jobs)
                    false
                }.getOrElse { failure.addSuppressed(it); false }
            }
            if (!recoveredCandidate) throw failure
        }
        withContext(NonCancellable) {
            try {
                jobs.stopping(previousLabel, old.processId).await(RetireGraceMillis + StopMillis)
            } catch (failure: IllegalStateException) {
                if (!jobs.serving(nextLabel, respondingPid(directory))) throw failure
                runCatchingCancellable { jobs.stop(previousLabel, old.processId).await() }.getOrElse {
                    failure.addSuppressed(it)
                    throw failure
                }
            }
        }
    }

    internal fun reopenPrimary(
        directory: Path,
        preferredRoot: String? = null,
        report: (String) -> Unit = System.err::println,
        open: (HostedWorkspace) -> String?,
    ): List<String> {
        val available = availableWorkspaces(directory, report)
        val primary = selectPrimary(available, preferredRoot) ?: return emptyList()
        val failure = try {
            open(primary)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.message ?: failure.javaClass.simpleName
        }
        return when {
            failure == null -> listOf(primary.root)
            vanished(primary) -> {
                availableWorkspaces(directory, report)
                emptyList()
            }
            else -> error("The kernel could not reopen ${primary.root}: $failure")
        }
    }

    internal fun reopen(directory: Path, report: (String) -> Unit = System.err::println, open: (HostedWorkspace) -> String?): List<String> {
        val failures = mutableListOf<String>()
        val reopened = availableWorkspaces(directory, report).mapNotNull { workspace ->
            val failure = try {
                open(workspace)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.message ?: failure.javaClass.simpleName
            }
            when {
                failure == null -> workspace.root
                vanished(workspace) -> { availableWorkspaces(directory, report); null }
                else -> { failures += "${workspace.root}: $failure"; null }
            }
        }
        check(failures.isEmpty()) { "Reopened ${reopened.size} workspace${if (reopened.size == 1) "" else "s"}: ${reopened.joinToString()}; the kernel could not reopen ${failures.joinToString("; ")}" }
        return reopened
    }

    fun leave(root: File, directory: Path = directory()): String {
        edit(directory) { current -> current.filterNot { it.root == root.canonicalPath } }
        if (reachable(directory)) ask(HostRequest("close", root.canonicalPath), directory, 60000)
        return "The kernel no longer hosts ${root.path}. Unfinished tasks remain checkpointed for its next start."
    }

    fun detach(root: File, directory: Path = directory()): String {
        val folder = root.canonicalFile.toPath()
        val listed = hosted(directory).map { it.root }.filter { Path.of(it).startsWith(folder) }
        edit(directory) { current -> current.filterNot { Path.of(it.root).startsWith(folder) } }
        val released = if (!reachable(directory)) emptyList() else ask(HostRequest("detach", folder.toString()), directory, DetachMillis)
            .also { reply -> check(reply.ok) { reply.failure ?: "The kernel could not detach ${root.path}" } }.workspaces.map { it.root }
        val closed = (listed + released).distinct().sorted()
        return if (closed.isEmpty()) "The kernel serves no workspace inside ${root.path}; its indexing and watchers there are stopped."
        else "The kernel stopped serving ${closed.joinToString()}; its indexing and watchers inside ${root.path} are stopped."
    }

    fun stop(directory: Path = directory()): String {
        val label = activeLabel(directory)
        val result = retireLaunchAgent(label)
        check(result.first == 0) { "Could not stop the kernel host: ${result.second.take(500)}" }
        return "Kernel host stopped. Every hosted workspace keeps its checkpointed tasks for the next start."
    }

    fun describe(home: File, loaded: Boolean): String? {
        val directory = directory(home)
        val label = activeLabel(directory)
        if (!File(home, "Library/LaunchAgents/$label.plist").isFile) return null
        val workspaces = hosted(directory)
        return "$label  kernel host, ${if (loaded) "loaded" else "not loaded"}  ${workspaces.size} " +
            "${if (workspaces.size == 1) "workspace" else "workspaces"}${workspaces.joinToString("") { "\n  ${it.root}" }}"
    }

    fun serve(
        directory: Path = directory(), show: (() -> Unit)? = null,
        listeners: (Map<Int, Int>, serve: (AgentHostFront?) -> Unit) -> Unit = { _, start -> start(null) },
        vacate: (Path?) -> Unit = {},
        primaryWorkspace: () -> String? = { null },
        onControlReady: (((String, Long) -> Boolean) -> Unit) = {},
        onIdleCloseReady: (((String) -> Boolean) -> Unit) = {},
        open: (HostedWorkspace) -> AutoCloseable?,
    ) = serve(directory, show, System.getenv(LabelVariable), System.getenv(AgentHostReplacement.Variable),
        launchAgents(), ::unloadLaunchAgent, open, vacate, primaryWorkspace, onControlReady, onIdleCloseReady, listeners)

    internal fun serve(
        directory: Path, show: (() -> Unit)? = null, label: String?, replacementToken: String? = null,
        launchAgents: Path, unload: (String, Long?) -> Boolean, open: (HostedWorkspace) -> AutoCloseable?,
        vacate: (Path?) -> Unit = {},
        primaryWorkspace: () -> String? = { null },
        onControlReady: (((String, Long) -> Boolean) -> Unit) = {},
        onIdleCloseReady: (((String) -> Boolean) -> Unit) = {},
        listeners: (Map<Int, Int>, serve: (AgentHostFront?) -> Unit) -> Unit,
    ) {
        privateDirectory(directory)
        val job = label?.takeIf { it == Label || it == AlternateLabel }
        val handoff = if (job != null && job != activeLabel(directory))
            liveReplacement(directory, replacementToken) else null

        fun serveHost(lock: FileLock, front: AgentHostFront?) {
            val retiring = AgentServiceHostProcess(
                directory, open, show, front, vacate, primaryWorkspace, onControlReady, onIdleCloseReady,
            ).use { host ->
                Runtime.getRuntime().addShutdownHook(Thread(host::close, "kernel/shutdown"))
                front?.activate()
                if (handoff != null && job != null) {
                    finishReplacement(directory, job, handoff.first, handoff.second.process, launchAgents, unload)
                }
                host.run()
                if (host.retiring) {
                    host.close()
                    front?.checkpoint?.invoke()
                }
                host.retiring
            }
            if (retiring) {
                lock.release()
                CountDownLatch(1).await()
            }
        }

        fun retireInactive(job: String) {
            removeLaunchAgentFile(launchAgents, job)
            if (!unload(job, null)) System.err.println("The inactive kernel launchd job could not be retired: $job")
        }

        FileChannel.open(directory.resolve("host.lock"), CREATE, WRITE).use { channel ->
            if (handoff != null && job != null && !handoff.first.released) {
                val (replacement, old) = handoff
                listeners(old.ports) { front ->
                    val candidate = requireNotNull(front) { "A replacement kernel needs its loopback listeners" }
                    runBlocking { candidate.prepare(availableWorkspaces(directory)) }
                    replacement.prepare(candidate.backends)
                    println("Kernel host handoff phase=prepared previous_pid=${old.process} candidate_pid=${ProcessHandle.current().pid()}")
                    val released = runBlocking { withTimeout(OpenMillis + BootMillis) {
                        while (!replacement.switching) {
                            if (replacement.abandoned || (!upgradeInProgress(directory) && !replacement.switching)) return@withTimeout false
                            delay(100)
                        }
                        candidate.forward(candidate.backends)
                        replacement.markRouted()
                        while (!replacement.released) {
                            if (replacement.abandoned) return@withTimeout false
                            delay(50)
                        }
                        true
                    } }
                    if (released) waitForLock(channel).use { serveHost(it, candidate) }
                    else retireInactive(job)
                }
            } else {
                val lock = if (handoff == null) tryLock(channel) else waitForLock(channel)
                lock.use {
                    if (handoff == null && job != null && job != activeLabel(directory)) retireInactive(job)
                    else if (lock == null) println("Another kernel host already serves $directory")
                    else listeners(emptyMap()) { front -> serveHost(lock, front) }
                }
            }
        }
    }

    private fun liveReplacement(directory: Path, token: String?): Pair<AgentHostReplacement, HostBackends>? = runCatching {
        val replacement = AgentHostReplacement.find(directory, token) ?: return null
        val previous = replacement.previous
        if (!replacement.previousAlive(previous)) return null
        if (!replacement.released) {
            if (!replacement.switching && !upgradeInProgress(directory)) return null
            val owner = ask(HostRequest("list"), directory, patienceMillis = 3000)
            if (!owner.ok || owner.processId != previous.process || owner.backends != previous.ports) return null
        }
        replacement to previous
    }.getOrNull()

    private fun upgradeInProgress(directory: Path): Boolean =
        FileChannel.open(directory.resolve("upgrade.lock"), CREATE, WRITE).use { channel ->
            tryLock(channel)?.use { false } ?: true
        }

    private fun tryLock(channel: FileChannel): FileLock? = try {
        channel.tryLock()
    } catch (_: OverlappingFileLockException) {
        null
    }

    private fun waitForLock(channel: FileChannel): FileLock = runBlocking { withTimeout(BootMillis) {
        var lock = tryLock(channel)
        while (lock == null) { delay(50); lock = tryLock(channel) }
        lock
    } }

    private fun finishReplacement(
        directory: Path, current: String, replacement: AgentHostReplacement, oldPid: Long,
        launchAgents: Path, unload: (String, Long?) -> Boolean,
    ) {
        val previous = otherLabel(current)
        val plist = launchAgents.resolve("$current.plist")
        atomicWrite(directory.resolve("launch-agent.plist"), Files.readString(plist))
        atomicWrite(directory.resolve("active-label"), current)
        removeLaunchAgentFile(launchAgents, previous)
        println("Kernel host handoff phase=active previous_pid=$oldPid candidate_pid=${ProcessHandle.current().pid()}")
        Thread.startVirtualThread {
            Thread.sleep(RetireGraceMillis)
            if (activeLabel(directory) != current) return@startVirtualThread
            if (unload(previous, oldPid)) {
                removeLaunchAgentFile(launchAgents, previous)
                replacement.clear()
                println("Kernel host handoff phase=retired previous_pid=$oldPid")
                pruneAfterUpgrade(directory, listOf(Label, AlternateLabel).map { launchAgents.resolve("$it.plist") })
            } else {
                System.err.println("The old kernel launchd job could not be retired: $previous")
            }
        }
    }

    private fun pruneAfterUpgrade(directory: Path, supervisors: List<Path>) {
        runCatching {
            pruneServiceImages(
                directory = directory,
                keepDays = 0,
                keepImages = PostUpgradeKeepImages,
                apply = true,
                supervisors = supervisors,
            )
        }.onFailure { failure ->
            System.err.println("Post-upgrade kernel runtime pruning skipped: ${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    private fun removeLaunchAgentFile(launchAgents: Path, label: String) {
        runCatching { Files.deleteIfExists(launchAgents.resolve("$label.plist")) }.onFailure {
            System.err.println("The kernel LaunchAgent plist could not be removed: $label")
        }
    }

    fun show(directory: Path = directory()): Boolean = runCatching { ask(HostRequest("show"), directory, patienceMillis = 3000).ok }.getOrDefault(false)

    internal fun ask(request: HostRequest, directory: Path, patienceMillis: Long = 10000): HostReply =
        SocketChannel.open(UnixDomainSocketAddress.of(directory.resolve("control.sock"))).use { channel ->
            Channels.newWriter(channel, Charsets.UTF_8).apply { write(ConductorJson.encodeToString(HostRequest.serializer(), request) + "\n"); flush() }
            val line = CompletableFuture.supplyAsync { Channels.newReader(channel, Charsets.UTF_8).buffered().readLine() }
                .get(patienceMillis, TimeUnit.MILLISECONDS) ?: error("The kernel host closed its control connection")
            ConductorJson.decodeFromString(HostReply.serializer(), line)
        }

    internal fun configuration(command: List<String>, directory: Path, label: String = Label, replacement: String? = null): String {
        require(command.isNotEmpty() && File(command.first()).isAbsolute)
        fun xml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        fun string(value: String) = "<string>${xml(value)}</string>"
        val log = directory.resolve("kernel.log").toString()
        val handoff = replacement?.let { "<key>${AgentHostReplacement.Variable}</key>${string(it)}" }.orEmpty()
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key>${string(label)}
<key>ProgramArguments</key><array>${command.joinToString("") { string(it) }}</array>
<key>WorkingDirectory</key>${string(directory.toString())}
<key>KeepAlive</key><true/>
<key>RunAtLoad</key><true/>
<key>ThrottleInterval</key><integer>10</integer>
<key>ExitTimeOut</key><integer>60</integer>
<key>AbandonProcessGroup</key><false/>
<key>ProcessType</key><string>Standard</string>
<key>EnvironmentVariables</key><dict><key>REAKTOR_AGENT_SUPERVISOR</key><string>launchd</string><key>PATH</key>${string(agentServicePath())}<key>$LabelVariable</key>${string(label)}$handoff</dict>
<key>StandardOutPath</key>${string(log)}
<key>StandardErrorPath</key>${string(log)}
</dict></plist>
"""
    }

    private fun start(command: List<String>, directory: Path) {
        if (reachable(directory)) return
        privateDirectory(directory)
        FileChannel.open(directory.resolve("install.lock"), CREATE, WRITE).use { channel -> channel.lock().use install@{
            if (reachable(directory)) return@install
            check(System.getProperty("os.name").lowercase().contains("mac")) { "The kernel host runs under launchd on macOS" }
            val label = activeLabel(directory)
            val plist = launchAgents().also { Files.createDirectories(it) }.resolve("$label.plist")
            if (loaded(label)) return@install
            if (!Files.exists(plist)) configuration(snapshotServiceCommand(command, directory), directory, label).let { content ->
                atomicWrite(directory.resolve("launch-agent.plist"), content)
                atomicWrite(plist, content)
            }
            val result = AgentBackgroundService.run(listOf("/bin/launchctl", "bootstrap", domain(), plist.toString()))
            check(result.first == 0 || loaded(label)) {
                "Could not start the kernel host: ${result.second.take(500)}"
            }
        } }
        val readyBy = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (!reachable(directory)) {
            check(System.nanoTime() < readyBy) { "The kernel host did not open its control socket. Inspect ${directory.resolve("kernel.log")}" }
            Thread.sleep(25)
        }
    }

    private fun reachable(directory: Path): Boolean = runCatching { ask(HostRequest("list"), directory).ok }.getOrDefault(false)

    private fun hostProcessId(directory: Path): Long = runCatching { ask(HostRequest("list"), directory).processId }.getOrDefault(0L)

    internal fun admit(workspace: HostedWorkspace, directory: Path) {
        val canonical = canonicalRoot(workspace.root)
        edit(directory) { current ->
            current.filterNot { it.root == workspace.root || canonicalRoot(it.root) == canonical } + workspace
        }
    }

    private fun edit(directory: Path, change: (List<HostedWorkspace>) -> List<HostedWorkspace>): List<HostedWorkspace> = synchronized(workspaceListLock) {
        privateDirectory(directory)
        FileChannel.open(directory.resolve("workspaces.lock"), CREATE, WRITE).use { channel -> channel.lock().use {
            val previous = hosted(directory)
            val updated = change(previous)
            if (updated != previous) atomicWrite(directory.resolve("workspaces.json"), ConductorJson.encodeToString(ListSerializer(HostedWorkspace.serializer()), updated))
            updated
        } }
    }

    private suspend fun drain(owners: List<AgentWorkspaceConnection>, timeoutMillis: Long = DrainMillis) = try {
        withTimeout(timeoutMillis) { while (owners.sumOf { activeRuns(it, drain = true) } > 0) delay(1000) }
    } catch (failure: Exception) {
        owners.forEach { runCatching { activeRuns(it, drain = false) } }
        throw failure
    }

    private suspend fun activeRuns(owner: AgentWorkspaceConnection, drain: Boolean): Int =
        owner.call("agent_service_drain", buildJsonObject { put("enabled", JsonPrimitive(drain)) }).jsonObject.getValue("activeRuns").jsonPrimitive.int

    private fun retire(root: File) {
        Files.deleteIfExists(launchAgents().resolve("${AgentBackgroundService.label(root)}.plist"))
        Files.deleteIfExists(AgentWorkspaceConnection.defaultDirectory(root).resolve("launch-agent.plist"))
    }

    internal fun activeLabel(directory: Path): String =
        runCatching { Files.readString(directory.resolve("active-label")).trim() }.getOrNull()
            ?.takeIf { it == Label || it == AlternateLabel } ?: Label

    private fun otherLabel(label: String) = if (label == Label) AlternateLabel else Label

    internal class LaunchAgents(
        private val path: Path, private val domain: String, private val run: (List<String>, Boolean) -> Pair<Int, String>,
        private val processAlive: (Long) -> Boolean = ::alive,
    ) {
        class Job(val pid: Long?, val running: Boolean)

        fun plist(label: String): Path = path.resolve("$label.plist")

        fun loaded(label: String): Boolean = job(label) != null

        fun serving(label: String, pid: Long): Boolean =
            pid > 0 && runCatching { job(label)?.let { it.pid == pid && it.running } == true }.getOrDefault(false)

        fun bootout(label: String) = call("bootout", "$domain/$label")

        fun bootstrap(label: String) = call("bootstrap", domain, plist(label).toString())

        fun stop(label: String, processId: Long): Stop = stopping(label, processId).also { it.request() }

        fun stopping(label: String, processId: Long): Stop = Stop(label, processId)

        inner class Stop(private val label: String, val previousPid: Long) {
            private val pids = mutableSetOf<Long>().apply { if (previousPid > 0) add(previousPid) }
            private var request = Result.success(0)

            internal fun request() {
                val before = observe()
                if (before.isFailure || before.getOrNull() != null) request = runCatching { bootout(label).first }
            }

            suspend fun await(timeoutMillis: Long = StopMillis) {
                val settled = withTimeoutOrNull(timeoutMillis) {
                    while (!stopped()) delay(250)
                    true
                }
                if (settled != true) {
                    val exit = request.getOrNull()
                    val detail = if (exit != null && exit != 0) " (launchctl exit $exit)" else ""
                    throw IllegalStateException("Could not unload the kernel host $label before launchd settled$detail", request.exceptionOrNull())
                }
            }

            private fun stopped(): Boolean {
                val observation = observe()
                return observation.isSuccess && observation.getOrNull() == null && pids.none(processAlive)
            }

            private fun observe(): Result<Job?> = runCatching { job(label).also { it?.pid?.let(pids::add) } }
        }

        fun start(label: String) {
            val result = bootstrap(label)
            check(result.first == 0) { "Could not bootstrap the kernel host $label (launchctl exit ${result.first})" }
        }

        fun job(label: String): Job? {
            val (exit, output) = call("print", "$domain/$label", fullOutput = true)
            return when (exit) {
                0 -> Job(LaunchdPid.find(output)?.groupValues?.get(1)?.toLongOrNull(),
                    LaunchdState.find(output)?.groupValues?.get(1) == "running")
                3, 113 -> null
                else -> error("Could not inspect the kernel host $label (launchctl exit $exit)")
            }
        }

        private fun call(vararg args: String, fullOutput: Boolean = false) = run(listOf("/bin/launchctl") + args, fullOutput)
    }

    private val LaunchdPid = Regex("""(?m)^\h+pid = ([1-9][0-9]*)\h*$""")
    private val LaunchdState = Regex("""(?m)^\h+state = (\w+)""")

    private fun launchd() = LaunchAgents(launchAgents(), domain(), AgentBackgroundService::run)

    private fun loaded(label: String): Boolean = launchd().loaded(label)

    private fun retireLaunchAgent(label: String) = launchd().bootout(label)

    private fun unloadLaunchAgent(label: String, retiringPid: Long?): Boolean =
        if (retiringPid == null) retireLaunchAgent(label).first == 0 || !loaded(label)
        else runCatching { runBlocking { launchd().stop(label, retiringPid).await() } }.isSuccess

    private const val LabelVariable = "REAKTOR_KERNEL_LABEL"

    private fun alive(processId: Long) = ProcessHandle.of(processId).map { it.isAlive }.orElse(false)
    private fun domain() = "gui/${AgentBackgroundService.uid()}"
    private fun launchAgents(): Path = Path.of(System.getProperty("user.home"), "Library", "LaunchAgents")
}

internal class AgentServiceHostProcess(
    private val directory: Path,
    private val open: (HostedWorkspace) -> AutoCloseable?,
    private val show: (() -> Unit)? = null,
    private val front: AgentHostFront? = null,
    private val vacate: (Path?) -> Unit = {},
    private val primaryWorkspace: () -> String? = { null },
    private val onControlReady: (((String, Long) -> Boolean) -> Unit) = {},
    private val onIdleCloseReady: (((String) -> Boolean) -> Unit) = {},
) : AutoCloseable {
    private val socket = directory.resolve("control.sock")
    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    private val workspaces = mutableMapOf<String, Workspace>()
    private val openSlots = java.util.concurrent.Semaphore(3)
    private val sweeper = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "kernel/vanished").apply { isDaemon = true } }
    private val controlPool = ThreadPoolExecutor(
        2,
        MaxControlHandlers,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(MaxQueuedControlRequests),
    ) { task -> Thread(task, "kernel/control").apply { isDaemon = true } }.apply {
        allowCoreThreadTimeOut(true)
    }
    private val closed = AtomicBoolean()
    private val released = CountDownLatch(1)
    @Volatile var retiring = false
        private set
    private val processId = ProcessHandle.current().pid()

    private inner class Workspace(val spec: HostedWorkspace) {
        val opened = CountDownLatch(1)
        val released = CountDownLatch(1)
        val finished = CountDownLatch(1)
        @Volatile var failure: String? = null
        val thread = Thread(::serve, "workspace/" + File(spec.root).name).apply { isDaemon = false }
        val live get() = failure == null && finished.count > 0

        private fun serve() {
            val handle = try {
                openSlots.acquire()
                try {
                    check(!AgentServiceHost.vanished(spec)) { "The workspace folder is gone" }
                    open(spec) ?: error("Another process already owns ${spec.root}")
                } finally {
                    openSlots.release()
                }
            } catch (problem: Throwable) {
                failure = problem.message ?: problem.javaClass.name
                try {
                    if (AgentServiceHost.vanished(spec)) AgentServiceHost.availableWorkspaces(directory)
                    else System.err.println(formatWorkspaceOpenFailure(spec.root, problem))
                } finally {
                    opened.countDown()
                    finished.countDown()
                }
                return
            }
            println("Serving ${spec.root} on ${Thread.currentThread().name}")
            opened.countDown()
            try { released.await() }
            finally {
                try { handle.close() } catch (problem: Throwable) { problem.printStackTrace() }
                finally { finished.countDown() }
            }
        }

        fun state() = HostedState(spec.root, thread.name, opened.count == 0L && live, failure)
    }

    init {
        Files.deleteIfExists(socket)
        server.bind(UnixDomainSocketAddress.of(socket))
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"))
        System.err.println("[reaktor-startup] control-bound uptime=${ManagementFactory.getRuntimeMXBean().uptime}ms")
    }

    fun run() {
        val admitted = AgentServiceHost.availableWorkspaces(directory)
        onControlReady(::ensureOpen)
        onIdleCloseReady(::closeWorkspaceIfOpen)
        val primary = AgentServiceHost.selectPrimary(admitted, runCatching(primaryWorkspace).getOrNull())
        primary?.let(::begin)
        println(
            "Kernel host $processId started with ${admitted.size} workspaces" +
                if (admitted.size > 1) " (booting primary ${primary?.root ?: "none"}, ${admitted.size - 1} on-demand)" else "",
        )
        sweeper.scheduleWithFixedDelay({ runCatching { sweep() }.onFailure { it.printStackTrace() } },
            AgentServiceHost.SweepMillis, AgentServiceHost.SweepMillis, TimeUnit.MILLISECONDS)
        if (System.getenv("REAKTOR_AGENT_SUPERVISOR") == "launchd") {
            val rotation = KernelLogRotation(directory.resolve("kernel.log"))
            sweeper.scheduleWithFixedDelay({
                runCatching { rotation.rotate()?.let { println("Kernel log rotated into $it") } }.onFailure { it.printStackTrace() }
            }, 0, 1, TimeUnit.HOURS)
        }
        while (!closed.get()) {
            val client = try { server.accept() } catch (_: ClosedChannelException) { break } catch (_: AsynchronousCloseException) { break }
            try {
                controlPool.execute { answer(client) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    internal fun ensureOpen(root: String, awaitMillis: Long = 0L): Boolean {
        if (closed.get() || root.isBlank()) return false
        val target = AgentServiceHost.canonicalRoot(root)
        val spec = AgentServiceHost.availableWorkspaces(directory).firstOrNull {
            it.root == root || AgentServiceHost.canonicalRoot(it.root) == target
        } ?: return false
        val workspace = runCatching { begin(spec) }.getOrNull() ?: return false
        if (awaitMillis <= 0L) return true
        return workspace.opened.await(awaitMillis, TimeUnit.MILLISECONDS) && workspace.failure == null
    }

    internal fun closeWorkspaceIfOpen(root: String): Boolean {
        if (closed.get() || root.isBlank()) return false
        val canonical = AgentServiceHost.canonicalRoot(root)
        val removed = synchronized(this) {
            workspaces.remove(root) ?: workspaces.entries.firstOrNull {
                AgentServiceHost.canonicalRoot(it.key) == canonical
            }?.let { workspaces.remove(it.key) }
        } ?: return false
        Thread.startVirtualThread {
            runCatching { release(removed) }
            println("Retired idle workspace ${removed.spec.root} (remains registered for on-demand reopen)")
        }
        return true
    }

    @Synchronized private fun begin(spec: HostedWorkspace): Workspace {
        check(!closed.get()) { "The kernel host is stopping" }
        workspaces[spec.root]?.takeIf { it.spec == spec && it.live }?.let { return it }
        workspaces.remove(spec.root)?.let(::release)
        return Workspace(spec).also { workspaces[spec.root] = it; it.thread.start() }
    }

    private fun release(workspace: Workspace) {
        workspace.released.countDown()
        workspace.finished.await(50, TimeUnit.SECONDS)
    }

    internal fun sweep() {
        val gone = synchronized(this) { workspaces.values.filter { AgentServiceHost.vanished(it.spec) }.onEach { workspaces.remove(it.spec.root) } }
        if (gone.isNotEmpty()) AgentServiceHost.availableWorkspaces(directory)
        gone.forEach(::release)
        vacate(null)
    }

    private fun detach(folder: Path): List<HostedState> {
        val inside = synchronized(this) { workspaces.values.filter { Path.of(it.spec.root).startsWith(folder) }.onEach { workspaces.remove(it.spec.root) } }
        inside.forEach(::release)
        vacate(folder)
        return inside.map { it.state() }
    }

    private fun answer(client: SocketChannel) {
        var request: HostRequest? = null
        var reply: HostReply? = null
        try {
            client.use { channel ->
                val line = readControlLine(channel) ?: return
                val decoded = decodeControlRequest(line) ?: run {
                    writeControlReply(channel, HostReply(false, "Invalid kernel host request", processId = processId))
                    return
                }
                request = decoded
                val computed = runCatching { reply(decoded) }
                    .getOrElse { HostReply(false, it.message ?: it.javaClass.name, processId = processId) }
                reply = computed
                writeControlReply(channel, computed)
            }
        } catch (failure: IOException) {
            logControlIoFailure(request?.action, failure)
        } catch (failure: Throwable) {
            if (failure is Error) throw failure
            ControlLogger.log(Level.WARNING, "Kernel control request failed (${request?.action ?: "unknown"})", failure)
        } finally {
            if (reply?.ok == true && request?.action == "replace") close()
        }
    }

    private fun readControlLine(channel: SocketChannel): String? {
        val watchdog = scheduleControlTimeout(channel, ControlReadTimeoutMillis)
        return try {
            Channels.newReader(channel, Charsets.UTF_8).buffered().readLine()
        } finally {
            watchdog?.cancel(false)
        }
    }

    private fun decodeControlRequest(line: String): HostRequest? = try {
        ConductorJson.decodeFromString(HostRequest.serializer(), line)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun writeControlReply(channel: SocketChannel, reply: HostReply) {
        val watchdog = scheduleControlTimeout(channel, ControlWriteTimeoutMillis)
        try {
            val writer = Channels.newWriter(channel, Charsets.UTF_8)
            writer.write(ConductorJson.encodeToString(HostReply.serializer(), reply) + "\n")
            writer.flush()
        } finally {
            watchdog?.cancel(false)
        }
    }

    private fun scheduleControlTimeout(channel: SocketChannel, timeoutMillis: Long): ScheduledFuture<*>? = runCatching {
        sweeper.schedule({ runCatching { channel.close() } }, timeoutMillis, TimeUnit.MILLISECONDS)
    }.getOrNull()

    private fun logControlIoFailure(action: String?, failure: IOException) {
        val level = if (isPeerDisconnect(failure)) Level.FINE else Level.INFO
        val detail = "${failure.javaClass.simpleName}: ${failure.message}"
        ControlLogger.log(level, "Kernel control connection closed (${action ?: "read"}): $detail")
    }

    private fun isPeerDisconnect(failure: IOException): Boolean {
        val channelClosed = failure is EOFException ||
            failure is ClosedChannelException ||
            failure is AsynchronousCloseException
        if (channelClosed) return true
        val message = failure.message?.lowercase().orEmpty()
        return "broken pipe" in message ||
            "connection reset" in message ||
            "socket closed" in message ||
            "stream closed" in message ||
            "not connected" in message
    }

    private fun reply(request: HostRequest): HostReply = when (request.action) {
        "list" -> HostReply(true, workspaces = synchronized(this) { workspaces.values.map { it.state() } },
            processId = processId, backends = front?.backends.orEmpty())
        "replace" -> transfer(request.root, request.force, request.drainTimeoutMillis)
        "ensure" -> {
            val requested = request.root
            if (requested.isNullOrBlank()) {
                HostReply(false, "Ensure needs a workspace root", processId = processId)
            } else {
                val started = ensureOpen(requested, awaitMillis = 0L)
                HostReply(
                    started,
                    if (started) null else "$requested is not on the kernel's workspace list",
                    processId = processId,
                )
            }
        }
        "open" -> {
            val requested = request.root
            val canonical = requested?.let(AgentServiceHost::canonicalRoot)
            val spec = AgentServiceHost.availableWorkspaces(directory).firstOrNull {
                it.root == requested || (canonical != null && AgentServiceHost.canonicalRoot(it.root) == canonical)
            } ?: return HostReply(false, "${request.root} is not on the kernel's workspace list", processId = processId)
            val workspace = begin(spec)
            if (!workspace.opened.await(5, TimeUnit.MINUTES)) HostReply(false, "${spec.root} did not open within five minutes", processId = processId)
            else HostReply(workspace.failure == null, workspace.failure, processId = processId)
        }
        "close" -> {
            val requested = request.root
            val canonical = requested?.let(AgentServiceHost::canonicalRoot)
            synchronized(this) {
                workspaces.remove(requested) ?: canonical?.let { target ->
                    workspaces.entries.firstOrNull { AgentServiceHost.canonicalRoot(it.key) == target }?.let {
                        workspaces.remove(it.key)
                    }
                }
            }?.let(::release)
            HostReply(true, processId = processId)
        }
        "detach" -> HostReply(true, workspaces = detach(Path.of(requireNotNull(request.root) { "Detach needs a folder" })), processId = processId)
        "show" -> show?.let {
            System.err.println("[reaktor-startup] show-received uptime=${ManagementFactory.getRuntimeMXBean().uptime}ms")
            it()
            HostReply(true, processId = processId)
        } ?: HostReply(false, "This kernel host has no window", processId = processId)
        else -> HostReply(false, "Unknown kernel host request ${request.action}", processId = processId)
    }

    private fun transfer(token: String?, force: Boolean = false, drainTimeoutMillis: Long? = null): HostReply = runBlocking {
        val transport = requireNotNull(front) { "This kernel does not have an overlapping listener" }
        val transfer = requireNotNull(AgentHostReplacement.find(directory, token)) { "The replacement request is missing" }
        transfer.decide {
            val candidate = requireNotNull(transfer.candidate) { "The replacement kernel has not bound its listeners" }
            check(!retiring && !transfer.abandoned && transfer.previous.process == processId && transfer.previous.ports == transport.backends)
            check(candidate.ports.keys == transport.backends.keys && candidate.ports.values.all { it in 1..65535 })
            val started = System.nanoTime()
            val maxDrain = (drainTimeoutMillis ?: 120_000L).coerceIn(1_000L, 120_000L)
            try {
                transport.forward(candidate.ports)
                transfer.switch()
                withTimeout(10_000) { while (!transfer.routed) delay(10) }
                println("Kernel host handoff phase=draining previous_pid=$processId candidate_pid=${candidate.process} force=$force")
                val remaining = maxDrain - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                val drainer = if (force) (transport.drainForce ?: transport.drain) else transport.drain
                check(remaining > 0 && drainer(remaining)) {
                    "The old kernel still has active calls or streams"
                }
                transfer.release()
            } catch (failure: Throwable) {
                if (!transfer.released) {
                    try {
                        transport.forward(transport.backends)
                    } finally {
                        transport.resume()
                    }
                    throw failure
                }
            }
            // Release is the ownership boundary. A listener cleanup failure must never reopen the old owner.
            retiring = true
            runCatching { transport.stopAccepting() }.onFailure {
                System.err.println("Kernel host listener cleanup failed after handoff (${it::class.simpleName})")
            }
            HostReply(true, processId = processId)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            released.await()
            return
        }
        try {
            sweeper.shutdownNow()
            controlPool.shutdown()
            runCatching { server.close() }
            val all = synchronized(this) { workspaces.values.toList().also { workspaces.clear() } }
            all.forEach { it.released.countDown() }
            all.forEach { it.finished.await(50, TimeUnit.SECONDS) }
            Files.deleteIfExists(socket)
        } finally {
            controlPool.shutdownNow()
            released.countDown()
        }
    }

    private companion object {
        const val MaxControlHandlers = 16
        const val MaxQueuedControlRequests = 64
        const val ControlReadTimeoutMillis = 10_000L
        const val ControlWriteTimeoutMillis = 10_000L
        val ControlLogger: Logger = Logger.getLogger(AgentServiceHostProcess::class.java.name)
    }
}

internal fun formatWorkspaceOpenFailure(root: String, problem: Throwable): String = buildString {
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    fun appendFrames(error: Throwable, maxFrames: Int) {
        val frames = error.stackTrace
        val shown = minOf(frames.size, maxFrames)
        for (index in 0 until shown) {
            append("\n  at ").append(frames[index])
        }
        if (frames.size > shown) {
            append("\n  ... ${frames.size - shown} more")
        }
    }

    append("Could not open ").append(root).append(": ")
    append(problem.javaClass.name)
    problem.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
    visited.add(problem)
    appendFrames(problem, maxFrames = 8)

    var cause = problem.cause
    var depth = 0
    while (cause != null && depth < 8 && visited.add(cause)) {
        append("\nCaused by: ").append(cause.javaClass.name)
        cause.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        appendFrames(cause, maxFrames = 5)
        cause = cause.cause
        depth++
    }
    if (cause != null && depth >= 8) {
        append("\nCaused by: ... (cause chain truncated)")
    }

    val suppressed = problem.suppressed
    val shownSuppressed = minOf(suppressed.size, 3)
    for (index in 0 until shownSuppressed) {
        val extra = suppressed[index]
        append("\nSuppressed: ").append(extra.javaClass.name)
        extra.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
    }
    if (suppressed.size > shownSuppressed) {
        append("\nSuppressed: ... ${suppressed.size - shownSuppressed} more")
    }
}
