package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.NodeId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

object ArtifactRetention {
    const val ReceiptDays = 7L
    const val BundleDays = 3L
    const val PlanDays = 7L
    const val MaxReceipts = 200
    const val MaxTransientFiles = 60
    private const val Day = 86_400_000L
    private val lenient = Json { ignoreUnknownKeys = true }

    @Serializable private class ObservedTask(val task: NodeId)
    @Serializable private class ReceiptKeys(val requestedNodes: List<NodeId> = emptyList(),
        val tasks: List<ObservedTask> = emptyList(), val finishedAtEpochMillis: Long)

    fun receipts(directory: File, now: Long = System.currentTimeMillis()): List<File> {
        val marker = directory.resolveSibling(".receipt-retention")
        if (!directory.isDirectory) return emptyList()
        val entries = directory.listFiles().orEmpty()
        if (marker.isFile && now - marker.lastModified() < Day && entries.size <= MaxReceipts * 2) return emptyList()
        marker.writeText("")
        marker.setLastModified(now)
        entries.filter { it.extension == "pending" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && now - it.lastModified() >= Day }
            .forEach { Files.deleteIfExists(it.toPath()) }
        val receipts = entries
            .filter { it.extension == "json" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .associateWith { runCatching { lenient.decodeFromString(ReceiptKeys.serializer(), it.readText()) }.getOrNull() }
        val newest = mutableMapOf<NodeId, Pair<Long, File>>()
        receipts.forEach { (file, keys) ->
            if (keys != null) (keys.requestedNodes + keys.tasks.map(ObservedTask::task)).forEach { node ->
                if ((newest[node]?.first ?: Long.MIN_VALUE) < keys.finishedAtEpochMillis) newest[node] = keys.finishedAtEpochMillis to file
            }
        }
        val kept = newest.values.mapTo(mutableSetOf()) { it.second }
        val expired = receipts.filter { (file, keys) -> keys != null && now - keys.finishedAtEpochMillis >= ReceiptDays * Day && file !in kept }.keys
        val remaining = receipts.filter { (file, keys) -> keys != null && file !in expired }
        val overflow = if (remaining.size > MaxReceipts) {
            remaining.entries
                .sortedBy { it.value!!.finishedAtEpochMillis }
                .filter { (file, keys) -> now - keys!!.finishedAtEpochMillis >= Day && file !in kept }
                .take((remaining.size - MaxReceipts).coerceAtLeast(0))
                .map { it.key }
        } else emptyList()
        return (expired + overflow).distinct().filter { Files.deleteIfExists(it.toPath()) }.sorted()
    }

    @OptIn(ExperimentalPathApi::class)
    fun bundles(root: File, now: Long = System.currentTimeMillis()): List<File> {
        val deploy = root.resolve("${GradleProtocol.PlanDirectory}/deploy")
        val folder = deploy.resolve("bundles")
        if (!folder.isDirectory) return emptyList()
        val current = mutableSetOf<File>()
        for (plan in deploy.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }) {
            val obj = BuildModelReader.json.parseToJsonElement(plan.readText()).jsonObject
            val bundleElement = obj["bundle"]
            when {
                bundleElement != null && bundleElement !is JsonNull -> {
                    val path = bundleElement.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) ?: return emptyList()
                    current.add(File(path).canonicalFile)
                }
                bundleElement is JsonNull -> Unit
                isNonBundleDeployPlan(obj) -> Unit
                else -> return emptyList()
            }
        }
        return folder.listFiles().orEmpty().filter { run ->
            Files.isDirectory(run.toPath(), NOFOLLOW_LINKS) && run.canonicalFile !in current && now - newest(run.toPath()) >= BundleDays * Day
        }.sorted().onEach { it.toPath().deleteRecursively() }
    }

    fun workspace(root: File, now: Long = System.currentTimeMillis()): List<File> {
        val base = root.resolve("build/dependeasy")
        val marker = base.resolve(".workspace-retention")
        if (!base.isDirectory || marker.isFile && now - marker.lastModified() < Day) return emptyList()
        marker.writeText("")
        marker.setLastModified(now)
        val removed = mutableListOf<File>()
        runCatching { removed.addAll(bundles(root, now)) }
        listOf(
            root.resolve(GradleProtocol.PlanDirectory),
            root.resolve("${GradleProtocol.PlanDirectory}/cache"),
            root.resolve("${GradleProtocol.PlanDirectory}/deploy/candidates"),
            root.resolve(GradleProtocol.ResultDirectory),
            root.resolve(GradleProtocol.RequestDirectory),
        ).forEach { dir ->
            removed.addAll(pruneJsonDirectory(dir, now, PlanDays * Day, MaxTransientFiles))
        }
        listOf(
            root.resolve("build/reports/configuration-cache"),
            root.resolve("build/reports/kotlin-build"),
        ).forEach { dir ->
            removed.addAll(pruneReportDirectory(dir, now, keepNewest = 10))
        }
        return removed.sorted()
    }

    @OptIn(ExperimentalPathApi::class)
    private fun pruneReportDirectory(directory: File, now: Long, keepNewest: Int): List<File> {
        if (!directory.isDirectory) return emptyList()
        val entries = directory.listFiles().orEmpty()
            .filter { !Files.isSymbolicLink(it.toPath()) }
            .sortedByDescending { it.lastModified() }
        val kept = entries.take(keepNewest).toSet()
        return entries.filter { entry -> entry !in kept && now - entry.lastModified() >= Day }
            .filter { entry ->
                runCatching {
                    if (entry.isDirectory) entry.toPath().deleteRecursively() else Files.deleteIfExists(entry.toPath())
                    true
                }.getOrDefault(false)
            }
    }

    private fun isNonBundleDeployPlan(obj: Map<String, kotlinx.serialization.json.JsonElement>): Boolean =
        ("image" in obj && "containerIndex" in obj) ||
            ("infrastructure" in obj) ||
            ("spec" in obj && "entry" !in obj && "artifactDigest" !in obj)

    private fun pruneJsonDirectory(directory: File, now: Long, maxAgeMillis: Long, keepNewest: Int): List<File> {
        if (!directory.isDirectory) return emptyList()
        val files = directory.listFiles().orEmpty()
            .filter { it.extension == "json" && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .sortedByDescending { it.lastModified() }
        val kept = files.take(keepNewest).toSet()
        return files.filter { file ->
            file !in kept || now - file.lastModified() >= maxAgeMillis
        }.filter { file ->
            now - file.lastModified() >= Day && Files.deleteIfExists(file.toPath())
        }
    }

    private fun newest(path: Path): Long = Files.walk(path).use { paths ->
        paths.mapToLong { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis() }.max().orElse(Long.MAX_VALUE)
    }
}
