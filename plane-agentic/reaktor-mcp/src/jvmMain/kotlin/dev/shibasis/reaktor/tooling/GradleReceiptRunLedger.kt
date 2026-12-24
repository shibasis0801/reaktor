package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GradleReceiptRunLedger(
    private val root: File,
    private val nativeWatch: ((List<java.nio.file.Path>, (List<String>, Boolean) -> Unit) -> AutoCloseable)? = null,
) : RunLedger {
    private val directory = root.resolve(GradleProtocol.ReceiptDirectory).apply { mkdirs() }
    private val deployments = directory.resolve("deploy").apply {
        require(!Files.isSymbolicLink(toPath())) { "Deploy receipts must remain inside their owner" }
        mkdirs()
    }
    private val directoryCanonical = directory.canonicalFile
    private val deploymentsCanonical = deployments.canonicalFile
    private val workspace = WorkspaceId("workspace-" + MessageDigest.getInstance("SHA-256")
        .digest(root.canonicalPath.toByteArray()).joinToString("") { "%02x".format(it) }.take(24))

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<ReceiptCacheKey, List<TaskRun>>(MaxCachedReceipts + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReceiptCacheKey, List<TaskRun>>?): Boolean =
            size > MaxCachedReceipts
    }
    private val overflowWarned = AtomicBoolean()
    internal var maxReceiptsToScan: Int = DefaultMaxReceiptsToScan
    internal var warn: (String) -> Unit = System.err::println
    internal val diskReads = AtomicInteger()

    override suspend fun append(event: RunEvent) = error("Gradle owns its immutable receipt ledger")
    override suspend fun run(runId: RunId): TaskRun? =
        if (runId.value.startsWith("gradle-") || runId.value.startsWith("deploy-")) entries(1, runId).firstOrNull()
        else null
    override suspend fun runs(workspaceId: WorkspaceId?, limit: Int): List<TaskRun> =
        if (workspaceId != null && workspaceId != workspace) emptyList() else entries(limit.coerceIn(0, 1000))

    fun changes(backlog: Int, runId: RunId? = null): Flow<List<TaskRun>> = callbackFlow {
        val native = nativeWatch
        if (native != null) {
            val delivered = mutableSetOf<RunId>()
            val pending = kotlinx.coroutines.channels.Channel<Pair<List<String>, Boolean>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val watchPaths = listOf(directory.canonicalFile.toPath(), deployments.canonicalFile.toPath())
            val subscription = native(watchPaths) { paths, dropped ->
                pending.trySend(paths to dropped)
            }
            val job = launch(Dispatchers.IO) {
                suspend fun deliver(runs: List<TaskRun>) {
                    runs.filter { delivered.add(it.id) }.takeIf { it.isNotEmpty() }?.let { send(it) }
                }
                deliver(recent(backlog, runId))
                for ((paths, dropped) in pending) {
                    if (dropped) {
                        deliver(recent(backlog, runId))
                    } else {
                        for (raw in paths) {
                            val file = File(raw)
                            if (file.extension == "json") deliver(read(file))
                        }
                    }
                }
            }
            awaitClose {
                job.cancel()
                pending.close()
                subscription.close()
            }
            return@callbackFlow
        }
        FileSystems.getDefault().newWatchService().use { watcher ->
            for (source in listOf(directory, deployments)) for (attempt in 1..3) {
                try {
                    source.toPath().register(watcher, ENTRY_CREATE)
                    break
                } catch (missing: NoSuchFileException) {
                    if (attempt == 3 || !source.isDirectory) throw missing
                }
            }
            val delivered = mutableSetOf<RunId>()
            val job = launch(Dispatchers.IO) {
                suspend fun deliver(runs: List<TaskRun>) {
                    runs.filter { delivered.add(it.id) }.takeIf { it.isNotEmpty() }?.let { send(it) }
                }
                deliver(recent(backlog, runId))
                while (true) {
                    val key = try { runInterruptible { watcher.take() } }
                    catch (closed: java.nio.file.ClosedWatchServiceException) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        throw closed
                    }
                    for (event in key.pollEvents()) {
                        val relative = event.context() as? java.nio.file.Path ?: continue
                        val file = (key.watchable() as java.nio.file.Path).resolve(relative).toFile()
                        if (file.extension == "json") deliver(read(file))
                    }
                    if (!key.reset()) break
                }
            }
            awaitClose { job.cancel() }
        }
    }

    override fun events(runId: RunId, afterSequence: Long): Flow<RunEvent> = flow {
        changes(1, runId).collect { runs ->
            runs.filter { it.id == runId }.forEach { run ->
                run.artifacts.forEachIndexed { index, artifact ->
                    if (index.toLong() > afterSequence) emit(RunEvent.ArtifactProduced(runId, index.toLong(),
                        run.finishedAtEpochMillis ?: run.createdAtEpochMillis, artifact))
                }
                val sequence = run.artifacts.size.toLong()
                if (sequence > afterSequence) emit(RunEvent.Completed(runId, sequence,
                    run.finishedAtEpochMillis ?: run.createdAtEpochMillis, run))
            }
        }
    }

    private fun entries(limit: Int, runId: RunId? = null): List<TaskRun> {
        if (limit <= 0) return emptyList()
        val onlyDeploy = when {
            runId == null -> null
            runId.value.startsWith("deploy-") -> true
            runId.value.startsWith("gradle-") -> false
            else -> return emptyList()
        }
        val sorted = candidates(onlyDeploy)
        if (sorted.isEmpty()) return emptyList()
        if (runId != null) return findByRunId(sorted, runId, limit)
        val target = (limit.toLong() + TimestampMargin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val found = ArrayList<TaskRun>(minOf(target, sorted.size))
        for (candidate in sorted) {
            if (found.size >= target) break
            found.addAll(readCached(candidate))
        }
        return found.sortedByDescending { it.finishedAtEpochMillis }.take(limit)
    }

    private fun findByRunId(sorted: List<CandidateReceipt>, runId: RunId, limit: Int): List<TaskRun> {
        val expectedName = runId.value.substringAfter('-').substringBefore('/') + ".json"
        val direct = sorted.firstOrNull { it.file.name == expectedName }
        if (direct != null) {
            val matched = readCached(direct).filter { it.id == runId }
            if (matched.isNotEmpty()) return matched.sortedByDescending { it.finishedAtEpochMillis }.take(limit)
        }
        val found = ArrayList<TaskRun>(limit)
        for (candidate in sorted) {
            if (candidate === direct) continue
            readCached(candidate).filterTo(found) { it.id == runId }
            if (found.size >= limit) break
        }
        return found.sortedByDescending { it.finishedAtEpochMillis }.take(limit)
    }

    private fun recent(limit: Int, runId: RunId? = null): List<TaskRun> = entries(limit, runId)

    private fun candidates(onlyDeploy: Boolean?): List<CandidateReceipt> {
        val collected = ArrayList<CandidateReceipt>()
        if (onlyDeploy != true) collectCandidates(directory, directoryCanonical, isDeploy = false, collected)
        if (onlyDeploy != false) collectCandidates(deployments, deploymentsCanonical, isDeploy = true, collected)
        collected.sortWith(
            compareByDescending<CandidateReceipt> { it.lastModifiedNanos }
                .thenByDescending { it.canonicalPath },
        )
        val cap = maxReceiptsToScan.coerceAtLeast(1)
        if (collected.size > cap) {
            if (overflowWarned.compareAndSet(false, true)) {
                warn("Receipt ledger in ${directory.path} contains ${collected.size} receipts; capping scan to the newest $cap files")
            }
            return collected.subList(0, cap)
        }
        return collected
    }

    private fun collectCandidates(
        source: File,
        canonicalParent: File,
        isDeploy: Boolean,
        out: MutableList<CandidateReceipt>,
    ) {
        val files = source.listFiles() ?: return
        for (file in files) {
            if (!file.name.endsWith(".json")) continue
            val attrs = runCatching {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: continue
            if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
            val canonical = File(canonicalParent, file.name)
            out.add(
                CandidateReceipt(
                    file = canonical,
                    canonicalPath = canonical.path,
                    isDeploy = isDeploy,
                    lastModifiedNanos = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                    fileSize = attrs.size(),
                ),
            )
        }
    }

    private fun read(file: File): List<TaskRun> = runCatching {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isSymbolicLink) return emptyList()
        val canonical = file.canonicalFile
        val isDeploy = when (canonical.parentFile) {
            deploymentsCanonical -> true
            directoryCanonical -> false
            else -> return emptyList()
        }
        readCached(
            CandidateReceipt(
                file = canonical,
                canonicalPath = canonical.path,
                isDeploy = isDeploy,
                lastModifiedNanos = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                fileSize = attrs.size(),
            ),
        )
    }.getOrDefault(emptyList())

    private fun readCached(candidate: CandidateReceipt): List<TaskRun> {
        val key = ReceiptCacheKey(candidate.canonicalPath, candidate.lastModifiedNanos, candidate.fileSize)
        synchronized(cacheLock) { cache[key] }?.let { return it }
        val parsed = runCatching { parseCandidate(candidate) }.getOrDefault(emptyList())
        synchronized(cacheLock) { cache[key] = parsed }
        return parsed
    }

    private fun parseCandidate(candidate: CandidateReceipt): List<TaskRun> {
        diskReads.incrementAndGet()
        return if (candidate.isDeploy) parseDeployReceipt(candidate) else parseGradleReceipt(candidate)
    }

    private fun parseDeployReceipt(candidate: CandidateReceipt): List<TaskRun> {
        require(candidate.fileSize <= MaxDeployReceiptBytes) { "Deploy receipt exceeds its bounded read limit" }
        val bytes = readBoundedBytes(candidate.file, MaxDeployReceiptBytes, "Deploy receipt exceeds its bounded read limit")
        val receipt = BuildModelReader.json.decodeFromString(DeployReceipt.serializer(), bytes.toString(Charsets.UTF_8))
        val artifact = ArtifactReference(
            id = ArtifactId("deploy-${receipt.run}"),
            kind = "deploy-receipt",
            location = candidate.canonicalPath,
            mediaType = "application/json",
            sizeBytes = bytes.size.toLong(),
            digest = sha256Hex(bytes),
            attributes = buildMap {
                put("node", receipt.node.toString())
                put("environment", receipt.environment.name)
                put("service", receipt.service.name)
                put("action", receipt.action)
                put("phase", receipt.phase)
                put("planDigest", receipt.planDigest)
                put("artifactDigest", receipt.artifactDigest)
                receipt.remoteVersion?.let { put("remoteVersion", it) }
                receipt.rollbackTarget?.let { put("rollbackTarget", it) }
            },
        )
        return listOf(
            TaskRun(
                id = RunId("deploy-${receipt.run}/${receipt.node}"),
                workspaceId = workspace,
                taskId = TaskId(receipt.node.toString()),
                planId = PlanId(receipt.planDigest),
                status = if (receipt.result == ReceiptStatus.Succeeded) RunStatus.Succeeded else RunStatus.Failed,
                createdAtEpochMillis = receipt.startedAtEpochMillis,
                startedAtEpochMillis = receipt.startedAtEpochMillis,
                finishedAtEpochMillis = receipt.finishedAtEpochMillis,
                exitCode = if (receipt.result == ReceiptStatus.Succeeded) 0 else 1,
                failure = if (receipt.result == ReceiptStatus.Failed) {
                    RunFailure("deploy-failure", "Deployment failed in ${receipt.phase}")
                } else null,
                artifacts = listOf(artifact),
            ),
        )
    }

    private fun parseGradleReceipt(candidate: CandidateReceipt): List<TaskRun> {
        require(candidate.fileSize <= MaxGradleReceiptBytes) { "Build artifact exceeds $MaxGradleReceiptBytes bytes" }
        val bytes = readBoundedBytes(candidate.file, MaxGradleReceiptBytes, "Build artifact exceeds $MaxGradleReceiptBytes bytes")
        val receipt = BuildModelReader.json.decodeFromString(RunReceipt.serializer(), bytes.toString(Charsets.UTF_8))
        require(receipt.schema == 1) { "Unsupported Gradle receipt schema" }
        require(receipt.finishedAtEpochMillis >= receipt.startedAtEpochMillis) { "Invalid receipt duration" }
        if (receipt.dryRun) return emptyList()
        val artifact = ArtifactReference(
            id = ArtifactId("gradle-${receipt.run}"),
            kind = "gradle-receipt",
            location = candidate.canonicalPath,
            mediaType = "application/json",
            sizeBytes = bytes.size.toLong(),
            digest = sha256Hex(bytes),
            attributes = mapOf("build" to receipt.build) +
                receipt.operationRunId?.let { mapOf("operationRunId" to it) }.orEmpty(),
        )
        return receipt.requestedNodes.map { node ->
            TaskRun(
                id = RunId("gradle-${receipt.run}/$node"),
                workspaceId = workspace,
                taskId = TaskId(node.toString()),
                planId = PlanId("gradle-${receipt.requestDigest ?: receipt.modelDigest ?: receipt.run}"),
                status = if (receipt.status == ReceiptStatus.Succeeded) RunStatus.Succeeded else RunStatus.Failed,
                createdAtEpochMillis = receipt.startedAtEpochMillis,
                startedAtEpochMillis = receipt.startedAtEpochMillis,
                finishedAtEpochMillis = receipt.finishedAtEpochMillis,
                exitCode = if (receipt.status == ReceiptStatus.Succeeded) 0 else 1,
                failure = if (receipt.status == ReceiptStatus.Failed) {
                    RunFailure(
                        "gradle-task-failure",
                        (receipt.failures + receipt.tasks.flatMap { it.failures }).joinToString("\n").take(8192),
                    )
                } else null,
                artifacts = listOf(artifact),
            )
        }
    }

    private fun readBoundedBytes(file: File, maxBytes: Int, limitMessage: String): ByteArray =
        file.inputStream().use { stream ->
            val bytes = stream.readNBytes(maxBytes + 1)
            require(bytes.size <= maxBytes) { limitMessage }
            bytes
        }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class ReceiptCacheKey(
        val canonicalPath: String,
        val lastModifiedNanos: Long,
        val fileSize: Long,
    )

    private data class CandidateReceipt(
        val file: File,
        val canonicalPath: String,
        val isDeploy: Boolean,
        val lastModifiedNanos: Long,
        val fileSize: Long,
    )

    private companion object {
        const val DefaultMaxReceiptsToScan = 10_000
        const val MaxCachedReceipts = 2_048
        const val TimestampMargin = 16
        const val MaxDeployReceiptBytes = 4_194_304
        const val MaxGradleReceiptBytes = 8 * 1024 * 1024
    }
}

internal object GradleReceiptEvidence {
    fun artifact(file: File, receipt: RunReceipt, digest: String? = BuildModelReader.digest(file)) = ArtifactReference(
        id = ArtifactId("gradle-${receipt.run}"), kind = "gradle-receipt", location = file.canonicalPath,
        mediaType = "application/json", sizeBytes = file.length(), digest = digest,
        attributes = mapOf("build" to receipt.build) + receipt.operationRunId?.let { mapOf("operationRunId" to it) }.orEmpty(),
    )

    fun collect(request: ProcessExecutionRequest, runId: RunId): List<ArtifactReference> =
        request.plan.artifacts.filter { it.kind == "gradle-result" }.flatMap { expected ->
            val root = request.workingDirectory.canonicalFile
            val file = root.resolve(requireNotNull(expected.path)).canonicalFile
            require(file.parentFile == root.resolve(GradleProtocol.ResultDirectory).canonicalFile) { "Gradle result escapes its owner" }
            if (!file.isFile) return@flatMap emptyList()
            val result = BuildModelReader.readRunResult(file)
            if (result.operationRunId != runId.value) return@flatMap emptyList()
            result.receipts.map { location ->
                val receiptFile = root.resolve(location).canonicalFile
                require(receiptFile.parentFile == root.resolve(GradleProtocol.ReceiptDirectory).canonicalFile) { "Receipt escapes its owner" }
                val receipt = BuildModelReader.readReceipt(receiptFile)
                require(receipt.requestDigest == result.requestDigest && receipt.operationRunId == runId.value)
                artifact(receiptFile, receipt)
            }
        }
}
