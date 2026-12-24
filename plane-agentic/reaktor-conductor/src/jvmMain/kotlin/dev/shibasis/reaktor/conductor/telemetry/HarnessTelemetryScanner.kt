package dev.shibasis.reaktor.conductor.telemetry

import dev.shibasis.reaktor.conductor.AgentUsage
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

data class ScannedTelemetryRequest(
    val runtime: RuntimeKind,
    val sessionId: String,
    val requestId: String,
    val at: Long,
    val directory: String?,
    val subagent: Boolean,
    val model: String?,
    val provider: ProviderTelemetry,
    val sample: TelemetrySample,
    val usage: AgentUsage,
)

data class HarnessTelemetryScan(
    val requests: List<ScannedTelemetryRequest>,
    val allRequests: List<ScannedTelemetryRequest>,
    val codexWeeklyAllowances: List<CodexTelemetry.WeeklyAllowance>,
    val filesRead: Int,
    val malformedLines: Int,
    val unreadableFiles: Int,
    val unidentifiableRequests: Int,
) {
    fun filterRows(since: Long, until: Long, cwd: String? = null): List<ScannedTelemetryRequest> =
        HarnessTelemetryScanner.filterRows(allRequests, since, until, cwd)
}

object HarnessTelemetryScanner {
    private val antigravityCaches = listOf(
        ".gemini/antigravity/cache/last_conversations.json",
        ".gemini/antigravity-cli/cache/last_conversations.json",
    )

    private val antigravityBrains = listOf(
        ".gemini/antigravity/brain",
        ".gemini/antigravity-cli/brain",
    )

    private val codexFolders = listOf(".codex/sessions", ".codex/archived_sessions")

    private val pathArgumentKeys = listOf(
        "Cwd", "DirectoryPath", "SearchDirectory", "TargetFile", "AbsolutePath", "Path", "File",
    )

    private const val MAX_CACHED_FILES = 512
    private const val KIND_CLAUDE: Byte = 1
    private const val KIND_CODEX: Byte = 2
    private const val KIND_GEMINI: Byte = 3
    private const val KIND_WORKSPACE_MAP: Byte = 4

    private data class FileStamp(val size: Long, val modified: FileTime, val fileKey: Any?)
    private data class CacheKey(val kind: Byte, val path: String, val extra: String = "")
    private sealed interface CacheEntry {
        val stamp: FileStamp
    }
    private class CachedClaudeFile(
        override val stamp: FileStamp,
        val requests: List<ScannedTelemetryRequest>,
        val malformedLines: Int,
        val unidentifiableRequests: Int,
    ) : CacheEntry
    private class CachedCodexFile(
        override val stamp: FileStamp,
        val requests: List<ScannedTelemetryRequest>,
        val allowances: List<CodexTelemetry.WeeklyAllowance>,
        val malformedLines: Int,
        val unidentifiableRequests: Int,
    ) : CacheEntry
    private class CachedGeminiFile(
        override val stamp: FileStamp,
        val steps: List<ProviderTelemetry.Gemini>,
        val childIds: Set<String>,
        val observedPaths: List<String>,
        val malformedLines: Int,
        val unidentifiableRequests: Int,
    ) : CacheEntry
    private class CachedWorkspaceMap(
        override val stamp: FileStamp,
        val entries: List<Pair<String, String>>,
    ) : CacheEntry

    private val cacheLock = Any()
    private val fileCache = object : LinkedHashMap<CacheKey, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean =
            size > MAX_CACHED_FILES
    }
    private var cacheHits: Long = 0
    private var cacheMisses: Long = 0

    internal fun clearCache() {
        synchronized(cacheLock) {
            fileCache.clear()
            cacheHits = 0
            cacheMisses = 0
        }
    }

    internal fun cacheStats(): Pair<Long, Long> = synchronized(cacheLock) { cacheHits to cacheMisses }

    private fun readStamp(file: File): FileStamp? = runCatching {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        FileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
    }.getOrNull()

    private fun canonicalKeyPath(file: File): String = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    @Suppress("UNCHECKED_CAST")
    private fun <T : CacheEntry> getCached(key: CacheKey, stamp: FileStamp): T? = synchronized(cacheLock) {
        val entry = fileCache[key]
        if (entry != null && entry.stamp == stamp) {
            cacheHits++
            entry as T
        } else {
            cacheMisses++
            null
        }
    }

    private fun putCached(key: CacheKey, entry: CacheEntry) {
        synchronized(cacheLock) {
            fileCache[key] = entry
        }
    }

    fun scan(
        home: File,
        since: Long,
        until: Long,
        directory: File? = null,
        runtimes: Set<RuntimeKind> = setOf(RuntimeKind.ClaudeCode, RuntimeKind.Codex, RuntimeKind.Gemini),
        onlyModifiedSince: Long? = null,
        resolveGeminiModel: (String) -> String? = { null },
    ): HarnessTelemetryScan {
        require(since < until) { "--since must precede --until" }
        val state = ScanState(since, until, onlyModifiedSince, resolveGeminiModel)
        if (RuntimeKind.Codex in runtimes) {
            codexFolders.forEach { relative ->
                state.walkJsonlFiles(File(home, relative)) { file -> state.readCodexFile(file) }
            }
        }
        if (RuntimeKind.ClaudeCode in runtimes) {
            state.walkJsonlFiles(File(home, ".claude/projects")) { file -> state.readClaudeFile(file) }
        }
        if (RuntimeKind.Gemini in runtimes) {
            state.readGeminiBrains(home)
        }
        val all = state.requests.values.toList()
        val selected = filterRows(all, since, until, directory?.canonicalPath)
        return HarnessTelemetryScan(
            requests = selected,
            allRequests = all,
            codexWeeklyAllowances = state.allowances.toSortedMap().values.toList(),
            filesRead = state.filesRead,
            malformedLines = state.malformedLines,
            unreadableFiles = state.unreadableFiles,
            unidentifiableRequests = state.unidentifiableRequests,
        )
    }

    fun filterRows(
        rows: Collection<ScannedTelemetryRequest>,
        since: Long,
        until: Long,
        cwd: String? = null,
    ): List<ScannedTelemetryRequest> {
        val scope = cwd?.let { File(it).canonicalFile.toPath() }
        val resolvedDirectories = mutableMapOf<String, Path?>()
        return rows.asSequence()
            .filter { it.at >= since && it.at < until }
            .filter { request ->
                scope == null || request.directory?.let { path ->
                    resolvedDirectories.getOrPut(path) {
                        runCatching { File(path).takeIf { it.isAbsolute }?.canonicalFile?.toPath() }.getOrNull()
                    }?.startsWith(scope) == true
                } == true
            }
            .sortedWith(compareBy({ it.at }, { it.runtime.name }, { it.requestId }))
            .toList()
    }

    fun readAntigravityWorkspaceMap(home: File): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (relative in antigravityCaches) {
            val file = File(home, relative)
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) continue
            val stamp = readStamp(file)
            val cacheKey = if (stamp != null) CacheKey(KIND_WORKSPACE_MAP, canonicalKeyPath(file)) else null
            val cached = if (cacheKey != null && stamp != null) getCached<CachedWorkspaceMap>(cacheKey, stamp) else null
            val entries = if (cached != null) {
                cached.entries
            } else {
                val parsed = runCatching { ConductorJson.parseToJsonElement(file.readText()) as? JsonObject }
                    .getOrNull()
                    .orEmpty()
                    .entries
                    .mapNotNull { (folder, id) -> (id as? JsonPrimitive)?.contentOrNull?.let { it to folder } }
                if (cacheKey != null && stamp != null) putCached(cacheKey, CachedWorkspaceMap(stamp, parsed))
                parsed
            }
            for ((conversationId, folder) in entries) {
                result[conversationId] = folder
            }
        }
        return result
    }

    private class ScanState(
        private val since: Long,
        private val until: Long,
        private val onlyModifiedSince: Long?,
        private val resolveGeminiModel: (String) -> String?,
    ) {
        val requests = linkedMapOf<Pair<RuntimeKind, String>, ScannedTelemetryRequest>()
        val allowances = linkedMapOf<String, CodexTelemetry.WeeklyAllowance>()
        var filesRead = 0
        var malformedLines = 0
        var unreadableFiles = 0
        var unidentifiableRequests = 0

        fun walkJsonlFiles(root: File, onFile: (File) -> Unit) {
            if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return
            root.walkTopDown()
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { file ->
                    file.isFile &&
                        file.extension == "jsonl" &&
                        !Files.isSymbolicLink(file.toPath()) &&
                        (onlyModifiedSince == null || file.lastModified() >= onlyModifiedSince)
                }
                .forEach(onFile)
        }

        fun readClaudeFile(file: File) {
            filesRead++
            val fileSubagent = file.parentFile?.name == "subagents"
            val stamp = readStamp(file)
            val cacheKey = if (stamp != null) CacheKey(KIND_CLAUDE, canonicalKeyPath(file), if (fileSubagent) "1" else "0") else null
            val cached = if (cacheKey != null && stamp != null) getCached<CachedClaudeFile>(cacheKey, stamp) else null
            if (cached != null) {
                malformedLines += cached.malformedLines
                unidentifiableRequests += cached.unidentifiableRequests
                for (request in cached.requests) upsert(request)
                return
            }
            val fileRequests = LinkedHashMap<String, ScannedTelemetryRequest>()
            var fileMalformed = 0
            var fileUnidentifiable = 0
            try {
                file.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val record = parseJsonObjectOrNull(line)
                    if (record == null) {
                        fileMalformed++
                        return@forEachLine
                    }
                    if (record.str("type") != "assistant") return@forEachLine
                    val parsed = ClaudeTelemetry.parseRecord(record, subagent = fileSubagent) as? ProviderTelemetry.Claude
                        ?: return@forEachLine
                    val id = parsed.requestId
                    val at = parsed.timestampMillis
                    if (id == null || at == null) {
                        fileUnidentifiable++
                        return@forEachLine
                    }
                    val subagent = parsed.subagent
                    val parentId = record.str("sessionId") ?: file.parentFile?.parentFile?.name ?: file.nameWithoutExtension
                    val sessionId = if (subagent) {
                        "$parentId:${record.str("agentId") ?: file.nameWithoutExtension}"
                    } else {
                        record.str("sessionId") ?: file.nameWithoutExtension
                    }
                    val updated = parsed.copy(subagent = subagent)
                    val incoming = ScannedTelemetryRequest(
                        runtime = RuntimeKind.ClaudeCode,
                        sessionId = sessionId,
                        requestId = id,
                        at = at,
                        directory = record.str("cwd"),
                        subagent = subagent,
                        model = updated.model,
                        provider = updated,
                        sample = updated.normalize(),
                        usage = updated.toAgentUsage(),
                    )
                    val existing = fileRequests[id]
                    fileRequests[id] = if (existing == null) incoming else mergeScannedRequest(existing, incoming)
                }
            } catch (_: IOException) {
                malformedLines += fileMalformed
                unidentifiableRequests += fileUnidentifiable
                for (request in fileRequests.values) upsert(request)
                unreadableFiles++
                return
            }
            val parsedList = fileRequests.values.toList()
            if (cacheKey != null && stamp != null) {
                putCached(cacheKey, CachedClaudeFile(stamp, parsedList, fileMalformed, fileUnidentifiable))
            }
            malformedLines += fileMalformed
            unidentifiableRequests += fileUnidentifiable
            for (request in parsedList) upsert(request)
        }

        fun readCodexFile(file: File) {
            filesRead++
            val stamp = readStamp(file)
            val cacheKey = if (stamp != null) CacheKey(KIND_CODEX, canonicalKeyPath(file)) else null
            val cached = if (cacheKey != null && stamp != null) getCached<CachedCodexFile>(cacheKey, stamp) else null
            if (cached != null) {
                malformedLines += cached.malformedLines
                unidentifiableRequests += cached.unidentifiableRequests
                for (allowance in cached.allowances) recordAllowance(allowance)
                for (request in cached.requests) upsert(request)
                return
            }
            val cursor = CodexTelemetry.SessionCursor()
            val fileRequests = LinkedHashMap<String, ScannedTelemetryRequest>()
            val fileAllowances = ArrayList<CodexTelemetry.WeeklyAllowance>()
            var fileMalformed = 0
            var fileUnidentifiable = 0
            try {
                file.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val record = parseJsonObjectOrNull(line)
                    if (record == null) {
                        fileMalformed++
                        return@forEachLine
                    }
                    CodexTelemetry.parseWeeklyAllowances(record).forEach { allowance ->
                        fileAllowances.add(allowance)
                    }
                    val event = cursor.ingest(record) ?: return@forEachLine
                    if (event.unidentifiable) {
                        fileUnidentifiable++
                        return@forEachLine
                    }
                    val codex = event.record
                    if (codex.compacted) return@forEachLine
                    val requestId = codex.requestId
                    val at = codex.timestampMillis
                    val sessionId = event.sessionId
                    if (requestId == null || at == null || sessionId == null) {
                        fileUnidentifiable++
                        return@forEachLine
                    }
                    val incoming = ScannedTelemetryRequest(
                        runtime = RuntimeKind.Codex,
                        sessionId = sessionId,
                        requestId = requestId,
                        at = at,
                        directory = event.cwd,
                        subagent = codex.subagent,
                        model = codex.model,
                        provider = codex,
                        sample = codex.normalize(),
                        usage = codex.toAgentUsage(),
                    )
                    val existing = fileRequests[requestId]
                    fileRequests[requestId] = if (existing == null) incoming else mergeScannedRequest(existing, incoming)
                }
            } catch (_: IOException) {
                malformedLines += fileMalformed
                unidentifiableRequests += fileUnidentifiable
                for (allowance in fileAllowances) recordAllowance(allowance)
                for (request in fileRequests.values) upsert(request)
                unreadableFiles++
                return
            }
            val parsedList = fileRequests.values.toList()
            if (cacheKey != null && stamp != null) {
                putCached(cacheKey, CachedCodexFile(stamp, parsedList, fileAllowances, fileMalformed, fileUnidentifiable))
            }
            malformedLines += fileMalformed
            unidentifiableRequests += fileUnidentifiable
            for (allowance in fileAllowances) recordAllowance(allowance)
            for (request in parsedList) upsert(request)
        }

        private fun recordAllowance(allowance: CodexTelemetry.WeeklyAllowance) {
            if (allowance.observedAtEpochMillis in since until until) {
                val prior = allowances[allowance.limitId]?.observedAtEpochMillis ?: Long.MIN_VALUE
                if (allowance.observedAtEpochMillis >= prior) {
                    allowances[allowance.limitId] = allowance
                }
            }
        }

        fun readGeminiBrains(home: File) {
            val workspaceByConversation = readAntigravityWorkspaceMap(home)
            val transcripts = mutableListOf<GeminiTranscript>()
            antigravityBrains.forEach { relative ->
                val brainRoot = File(home, relative)
                if (!brainRoot.isDirectory || Files.isSymbolicLink(brainRoot.toPath())) return@forEach
                val children = brainRoot.listFiles().orEmpty()
                for (conversationDir in children) {
                    if (!conversationDir.isDirectory || Files.isSymbolicLink(conversationDir.toPath())) continue
                    val systemDir = File(conversationDir, ".system_generated")
                    val logsDir = File(systemDir, "logs")
                    val transcript = File(logsDir, "transcript.jsonl")
                    if (Files.isSymbolicLink(systemDir.toPath()) ||
                        Files.isSymbolicLink(logsDir.toPath()) ||
                        !transcript.isFile ||
                        Files.isSymbolicLink(transcript.toPath())
                    ) continue
                    if (onlyModifiedSince != null && transcript.lastModified() < onlyModifiedSince) continue
                    readGeminiTranscript(conversationDir.name, transcript, workspaceByConversation[conversationDir.name])
                        ?.let(transcripts::add)
                }
            }
            val parentByChild = linkedMapOf<String, GeminiTranscript>()
            for (transcript in transcripts) {
                for (childId in transcript.childConversationIds) {
                    if (childId != transcript.conversationId) {
                        parentByChild.putIfAbsent(childId, transcript)
                    }
                }
            }
            for (transcript in transcripts) {
                val parent = parentByChild[transcript.conversationId]
                val isSubagent = parent != null
                val sessionId = if (parent != null) "${parent.conversationId}:${transcript.conversationId}" else transcript.conversationId
                val directory = transcript.directory ?: parent?.directory
                for (step in transcript.steps) {
                    val updated = step.copy(
                        requestId = "${transcript.conversationId}:${step.stepIndex}",
                        subagent = isSubagent,
                    )
                    upsert(
                        ScannedTelemetryRequest(
                            runtime = RuntimeKind.Gemini,
                            sessionId = sessionId,
                            requestId = requireNotNull(updated.requestId),
                            at = requireNotNull(updated.timestampMillis),
                            directory = directory,
                            subagent = isSubagent,
                            model = updated.model,
                            provider = updated,
                            sample = updated.normalize(),
                            usage = updated.toAgentUsage(),
                        )
                    )
                }
            }
        }

        private fun readGeminiTranscript(
            conversationId: String,
            file: File,
            mappedWorkspace: String?,
        ): GeminiTranscript? {
            filesRead++
            val desktop = "/.gemini/antigravity/brain/" in file.invariantSeparatorsPath
            val defaultModel = if (desktop) resolveGeminiModel(conversationId) else null
            val stamp = readStamp(file)
            val cacheKey = if (stamp != null) CacheKey(KIND_GEMINI, canonicalKeyPath(file), defaultModel ?: "\u0000") else null
            val cached = if (cacheKey != null && stamp != null) getCached<CachedGeminiFile>(cacheKey, stamp) else null
            if (cached != null) {
                malformedLines += cached.malformedLines
                unidentifiableRequests += cached.unidentifiableRequests
                val directory = mappedWorkspace ?: inferGeminiDirectory(cached.observedPaths)
                return GeminiTranscript(
                    conversationId = conversationId.lowercase(),
                    directory = directory,
                    steps = cached.steps,
                    childConversationIds = cached.childIds,
                )
            }
            val steps = linkedMapOf<Int, ProviderTelemetry.Gemini>()
            val childIds = linkedSetOf<String>()
            val observedPaths = linkedListPaths()
            var expectingSubagentReply = false
            var fileMalformed = 0
            var fileUnidentifiable = 0
            try {
                file.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val record = parseJsonObjectOrNull(line)
                    if (record == null) {
                        fileMalformed++
                        return@forEachLine
                    }
                    extractGeminiPathsAndSubagents(record, observedPaths, childIds).let { invoked ->
                        if (expectingSubagentReply) {
                            childIds.addAll(GeminiTelemetry.extractSubagentIdsFromStepResult(record))
                        }
                        expectingSubagentReply = invoked
                    }
                    if (record.str("type") != "PLANNER_RESPONSE") return@forEachLine
                    val parsed = GeminiTelemetry.parseRecord(record, defaultModel, subagent = false) as? ProviderTelemetry.Gemini
                        ?: return@forEachLine
                    val index = parsed.stepIndex
                    val at = parsed.timestampMillis
                    if (index == null || at == null) {
                        fileUnidentifiable++
                        return@forEachLine
                    }
                    val existing = steps[index]
                    steps[index] = if (existing == null) parsed else mergeGemini(existing, parsed)
                }
            } catch (_: IOException) {
                malformedLines += fileMalformed
                unidentifiableRequests += fileUnidentifiable
                unreadableFiles++
                return null
            }
            val stepList = steps.values.toList()
            if (cacheKey != null && stamp != null) {
                putCached(cacheKey, CachedGeminiFile(stamp, stepList, childIds, observedPaths, fileMalformed, fileUnidentifiable))
            }
            malformedLines += fileMalformed
            unidentifiableRequests += fileUnidentifiable
            val directory = mappedWorkspace ?: inferGeminiDirectory(observedPaths)
            return GeminiTranscript(
                conversationId = conversationId.lowercase(),
                directory = directory,
                steps = stepList,
                childConversationIds = childIds,
            )
        }

        private fun parseJsonObjectOrNull(line: String): JsonObject? =
            runCatching { ConductorJson.parseToJsonElement(line) as? JsonObject }.getOrNull()

        private fun upsert(incoming: ScannedTelemetryRequest) {
            val key = incoming.runtime to incoming.requestId
            val existing = requests[key]
            requests[key] = if (existing == null) incoming else mergeScannedRequest(existing, incoming)
        }
    }

    private fun mergeScannedRequest(
        existing: ScannedTelemetryRequest,
        incoming: ScannedTelemetryRequest,
    ): ScannedTelemetryRequest {
        val mergedProvider = mergeProvider(existing.provider, incoming.provider)
        val mergedUsage = mergeAgentUsage(existing.usage, incoming.usage)
        return existing.copy(
            at = minOf(existing.at, incoming.at),
            directory = existing.directory ?: incoming.directory,
            subagent = existing.subagent || incoming.subagent,
            model = incoming.model ?: existing.model,
            provider = mergedProvider,
            sample = mergedProvider.normalize(),
            usage = mergedUsage,
        )
    }

    private data class GeminiTranscript(
        val conversationId: String,
        val directory: String?,
        val steps: List<ProviderTelemetry.Gemini>,
        val childConversationIds: Set<String>,
    )

    private fun linkedListPaths(): MutableList<String> = mutableListOf()

    private fun extractGeminiPathsAndSubagents(
        record: JsonObject,
        observedPaths: MutableList<String>,
        childIds: MutableSet<String>,
    ): Boolean {
        var invokedSubagent = false
        val calls = record["tool_calls"] as? JsonArray ?: return false
        for (item in calls) {
            val call = item as? JsonObject ?: continue
            val name = call.str("name")
            if (name == "invoke_subagent") {
                invokedSubagent = true
                extractUuids(call["result"] ?: call["output"]).forEach(childIds::add)
            }
            val args = parseArgumentsObject(call["args"]) ?: continue
            for (key in pathArgumentKeys) {
                val candidate = args.str(key)?.takeIf { it.startsWith("/") && !it.contains("/.gemini/") } ?: continue
                observedPaths += candidate
            }
        }
        return invokedSubagent
    }

    private fun parseArgumentsObject(element: JsonElement?): JsonObject? = when (element) {
        is JsonObject -> element
        is JsonPrimitive -> element.contentOrNull?.let { text ->
            runCatching { ConductorJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        }
        else -> null
    }

    private fun inferGeminiDirectory(paths: List<String>): String? {
        for (raw in paths) {
            val candidate = runCatching {
                val file = File(raw)
                if (file.isDirectory) file.path
                else if (file.exists()) file.parentFile?.path
                else if (file.extension.isNotEmpty()) file.parentFile?.path ?: file.path
                else file.path
            }.getOrNull()
            if (!candidate.isNullOrBlank()) return candidate
        }
        return null
    }

    private fun minLong(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        a <= b -> a
        else -> b
    }

    private fun maxLong(a: Long?, b: Long?): Long? = when {
        a == null -> b
        b == null -> a
        a >= b -> a
        else -> b
    }

    private fun maxDouble(a: Double?, b: Double?): Double? = when {
        a == null -> b
        b == null -> a
        a >= b -> a
        else -> b
    }

    private fun mergeProvider(first: ProviderTelemetry, second: ProviderTelemetry): ProviderTelemetry = when {
        first is ProviderTelemetry.Claude && second is ProviderTelemetry.Claude -> ClaudeTelemetry.mergeHighWater(first, second)
        first is ProviderTelemetry.Gemini && second is ProviderTelemetry.Gemini -> mergeGemini(first, second)
        first is ProviderTelemetry.Codex && second is ProviderTelemetry.Codex -> first.copy(
            timestampMillis = minLong(first.timestampMillis, second.timestampMillis),
            model = second.model ?: first.model,
            effort = second.effort ?: first.effort,
            inclusiveInputTokens = maxLong(first.inclusiveInputTokens, second.inclusiveInputTokens),
            cachedInputTokens = maxLong(first.cachedInputTokens, second.cachedInputTokens),
            cacheWriteInputTokens = maxLong(first.cacheWriteInputTokens, second.cacheWriteInputTokens),
            outputTokens = maxLong(first.outputTokens, second.outputTokens),
            reasoningOutputTokens = maxLong(first.reasoningOutputTokens, second.reasoningOutputTokens),
            totalTokens = maxLong(first.totalTokens, second.totalTokens),
            contextTokens = maxLong(first.contextTokens, second.contextTokens),
            costUsd = maxDouble(first.costUsd, second.costUsd),
            subagent = first.subagent || second.subagent,
        )
        else -> second
    }

    private fun mergeGemini(first: ProviderTelemetry.Gemini, second: ProviderTelemetry.Gemini): ProviderTelemetry.Gemini =
        first.copy(
            timestampMillis = minLong(first.timestampMillis, second.timestampMillis),
            model = second.model ?: first.model,
            effort = second.effort ?: first.effort,
            freshInputTokens = maxLong(first.freshInputTokens, second.freshInputTokens),
            inclusiveInputTokens = maxLong(first.inclusiveInputTokens, second.inclusiveInputTokens),
            cacheReadTokens = maxLong(first.cacheReadTokens, second.cacheReadTokens),
            cacheWriteTokens = maxLong(first.cacheWriteTokens, second.cacheWriteTokens),
            outputTokens = maxLong(first.outputTokens, second.outputTokens),
            thinkingTokens = maxLong(first.thinkingTokens, second.thinkingTokens),
            costUsd = maxDouble(first.costUsd, second.costUsd),
            truncatedFields = if (first.truncatedFields.isEmpty()) second.truncatedFields
            else if (second.truncatedFields.isEmpty()) first.truncatedFields
            else (first.truncatedFields + second.truncatedFields).distinct(),
            subagent = first.subagent || second.subagent,
        )

    private fun mergeAgentUsage(first: AgentUsage, second: AgentUsage): AgentUsage = AgentUsage(
        inputTokens = maxLong(first.inputTokens, second.inputTokens),
        outputTokens = maxLong(first.outputTokens, second.outputTokens),
        cachedInputTokens = maxLong(first.cachedInputTokens, second.cachedInputTokens),
        cacheWriteInputTokens = maxLong(first.cacheWriteInputTokens, second.cacheWriteInputTokens),
        reasoningOutputTokens = maxLong(first.reasoningOutputTokens, second.reasoningOutputTokens),
        costUsd = maxDouble(first.costUsd, second.costUsd),
        durationMillis = maxLong(first.durationMillis, second.durationMillis),
        scope = second.scope,
    )

    private val uuidRegex = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    private fun extractUuids(element: JsonElement?): Set<String> {
        if (element == null) return emptySet()
        return uuidRegex.findAll(element.toString()).map { it.value.lowercase() }.toSet()
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
