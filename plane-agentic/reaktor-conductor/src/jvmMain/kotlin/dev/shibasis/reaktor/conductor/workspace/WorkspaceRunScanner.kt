package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/**
 * Stateless startup scanner that builds the bounded recent-run index from on-disk run snapshots
 * and journals without decoding every historical file.
 */
internal object WorkspaceRunScanner {
    const val RecentRunLimit = 200
    private const val StartupRunScanLimit = 400
    private const val MtimeSkewWindowMillis = 60_000L
    private const val HeaderPeekBytes = 4096
    val RunIdPattern = Regex("[a-f0-9]{64}")
    private val StartedAtPattern = Regex(""""startedAt"\s*:\s*(-?\d+)""")

    data class RunFileInventory(
        val jsonMtimes: Map<String, Long>,
        val journalMtimes: Map<String, Long>,
        val nonEmptyJournals: Set<String>,
    ) {
        fun effectiveMtime(id: String): Long = maxOf(jsonMtimes[id] ?: 0L, journalMtimes[id] ?: 0L)
    }

    fun scanRunFiles(runsDir: Path): RunFileInventory {
        val jsonMtimes = HashMap<String, Long>()
        val journalMtimes = HashMap<String, Long>()
        val nonEmptyJournals = HashSet<String>()
        Files.list(runsDir).use { paths ->
            paths.forEach { path -> recordRunFile(path, jsonMtimes, journalMtimes, nonEmptyJournals) }
        }
        return RunFileInventory(jsonMtimes, journalMtimes, nonEmptyJournals)
    }

    private fun recordRunFile(
        path: Path,
        jsonMtimes: MutableMap<String, Long>,
        journalMtimes: MutableMap<String, Long>,
        nonEmptyJournals: MutableSet<String>,
    ) {
        val name = path.fileName.toString()
        val mtime = { runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L) }
        when {
            name.endsWith(".json") -> {
                val id = name.removeSuffix(".json")
                if (RunIdPattern.matches(id)) jsonMtimes[id] = mtime()
            }
            name.endsWith(".journal") -> {
                val id = name.removeSuffix(".journal")
                if (!RunIdPattern.matches(id)) return
                if (runCatching { Files.size(path) }.getOrDefault(0L) > 0L) nonEmptyJournals += id
                journalMtimes[id] = mtime()
            }
        }
    }

    fun peekRunStartedAt(path: Path): Long? {
        val bytes = runCatching {
            FileChannel.open(path, READ).use { channel ->
                val limit = minOf(channel.size(), HeaderPeekBytes.toLong()).toInt()
                if (limit <= 0) return@use null
                val buffer = ByteBuffer.allocate(limit)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) break
                }
                buffer.array().copyOf(buffer.position())
            }
        }.getOrNull() ?: return null
        val prefix = bytes.decodeToString(throwOnInvalidSequence = false)
        return StartedAtPattern.find(prefix)?.groupValues?.get(1)?.toLongOrNull()
    }

    fun interruptedOnRestart(saved: AgentRunRecord, background: Boolean): AgentRunRecord {
        val canAutoRecover = background &&
            saved.pending.isEmpty() &&
            saved.participants.values.none { it.pending.isNotEmpty() }
        return saved.copy(
            status = AgentRunStatus.Interrupted,
            revision = saved.revision + 1,
            recovery = if (canAutoRecover) AgentRecovery.Pending else AgentRecovery.NeedsReview,
            recoveryReason = "Previous owner exited; inspecting saved execution state",
            pending = emptyList(),
            participants = saved.participants.mapValues { (_, participant) ->
                if (participant.status == AgentRunStatus.Running) {
                    participant.copy(status = AgentRunStatus.Interrupted, activeTurn = null, pending = emptyList())
                } else {
                    participant
                }
            },
            failure = "Workspace owner stopped without a terminal result. Inspect changes before continuing.",
            updatedAt = System.currentTimeMillis(),
        )
    }

    fun readExistingRunIndex(index: Path): List<String> {
        val existing = if (Files.exists(index)) {
            ConductorJson.decodeFromString(ListSerializer(String.serializer()), Files.readString(index))
        } else {
            emptyList()
        }
        require(existing.size <= RecentRunLimit) { "Invalid recent-run index" }
        return existing
    }

    fun selectStartupCandidates(
        existingIndex: List<String>,
        inventory: RunFileInventory,
    ): List<String> {
        val indexedPresent = existingIndex.filterTo(LinkedHashSet()) { it in inventory.jsonMtimes }
        val minIndexedMtime = indexedPresent.minOfOrNull(inventory::effectiveMtime) ?: 0L
        val diskCandidates = inventory.jsonMtimes.keys.asSequence()
            .filter { it !in indexedPresent }
            .filter { id ->
                indexedPresent.size < RecentRunLimit ||
                    id in inventory.nonEmptyJournals ||
                    inventory.effectiveMtime(id) >= minIndexedMtime - MtimeSkewWindowMillis
            }
            .sortedByDescending(inventory::effectiveMtime)
            .take(StartupRunScanLimit)
            .toList()
        return ArrayList<String>(indexedPresent.size + diskCandidates.size).apply {
            addAll(indexedPresent)
            addAll(diskCandidates)
        }
    }

    fun loadTopRecentRuns(
        runsDir: Path,
        candidates: List<String>,
        loadedOnce: MutableMap<String, AgentRunRecord>,
        load: (String) -> AgentRunRecord?,
    ): List<AgentRunRecord> {
        val ranked = candidates.mapNotNull { id ->
            val startedAt = peekRunStartedAt(runsDir.resolve("$id.json"))
                ?: load(id)?.also { loadedOnce[id] = it }?.startedAt
            startedAt?.let { id to it }
        }.sortedByDescending { it.second }
        val topRecords = ArrayList<AgentRunRecord>(minOf(ranked.size, RecentRunLimit))
        for ((id, _) in ranked) {
            if (topRecords.size >= RecentRunLimit) break
            val saved = loadedOnce[id] ?: load(id) ?: continue
            loadedOnce[id] = saved
            topRecords += saved
        }
        return topRecords
    }
}
