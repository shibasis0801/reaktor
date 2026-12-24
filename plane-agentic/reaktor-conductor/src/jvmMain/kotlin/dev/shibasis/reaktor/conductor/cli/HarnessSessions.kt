package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.telemetry.CodexTelemetry
import dev.shibasis.reaktor.conductor.telemetry.TelemetryRollup
import dev.shibasis.reaktor.conductor.telemetry.rollupTelemetry
import dev.shibasis.reaktor.conductor.worklog.StepStatus
import dev.shibasis.reaktor.conductor.worklog.WorkLogs
import dev.shibasis.reaktor.conductor.worklog.WorkStep
import dev.shibasis.reaktor.conductor.worklog.NoteKind
import dev.shibasis.reaktor.conductor.worklog.Checklist
import dev.shibasis.reaktor.conductor.worklog.PlanItem
import dev.shibasis.reaktor.conductor.worklog.PlanState
import dev.shibasis.reaktor.conductor.worklog.parsedArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import dev.shibasis.reaktor.core.framework.lenientJson

data class HarnessStep(val at: Long?, val tool: String, val detail: String?, val door: Boolean, val file: String? = null)

data class HarnessEdit(val file: String, val at: Long?)

data class SessionTotals(val steps: Int, val doorCalls: Int)

data class HarnessCheck(val text: String, val state: PlanState, val files: List<String> = emptyList())

data class HarnessSubagent(
    val id: String,
    val title: String,
    val model: String? = null,
    val tokens: Long? = null,
    val costUsd: Double? = null,
    val steps: Int = 0,
    val active: Boolean = false,
    val failed: Boolean = false,
    val startedAt: Long? = null,
    val lastActiveAt: Long? = null,
)

enum class HarnessActivity { NeedsYou, Working, Waiting, Ended }

data class HarnessSession(
    val runtime: RuntimeKind,
    val id: String,
    val title: String,
    val directory: String,
    val startedAt: Long?,
    val lastActiveAt: Long,
    val origin: String?,
    val version: String?,
    val branch: String?,
    val model: String?,
    val effort: String?,
    val tokens: Long?,
    val steps: List<HarnessStep>,
    val transcript: String,
    val files: List<String> = steps.mapNotNull { it.file }.distinct(),
    val activity: HarnessActivity = HarnessActivity.Ended,
    val status: String? = null,
    val pid: Long? = null,
    val checklist: List<HarnessCheck> = emptyList(),
    val checklistAt: Long? = null,
    val telemetry: TelemetryRollup? = null,
    val turnStartedAt: Long? = null,
    val turnId: String? = null,
    val subagents: List<HarnessSubagent> = emptyList(),
) {
    val doorCalls: Int get() = steps.count { it.door }

    fun live(now: Long): Boolean = now - lastActiveAt <= LiveMillis

    fun resumeCommand(): String = when (runtime) {
        RuntimeKind.Codex -> "codex resume $id"
        RuntimeKind.Gemini -> "agy --conversation $id"
        else -> "claude --resume $id"
    }

    companion object {
        const val LiveMillis: Long = 120_000
    }
}

enum class HarnessEntryKind { Prompt, Reply, Tool, Note }

data class HarnessEntry(val at: Long?, val kind: HarnessEntryKind, val text: String, val detail: String? = null, val file: String? = null)

data class HarnessTimeline(val entries: List<HarnessEntry>, val partial: Boolean)

interface HarnessProcesses {
    fun alive(pid: Long): Boolean

    fun openTranscripts(): Set<String>?

    fun startTimeMillis(pid: Long): Long? = null

    object System : HarnessProcesses {
        private const val OpenMillis = 5_000L

        @Volatile
        private var open: Pair<Long, Set<String>?>? = null

        override fun alive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

        override fun startTimeMillis(pid: Long): Long? =
            ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { it.toEpochMilli() }.orElse(null)

        override fun openTranscripts(): Set<String>? {
            val now = java.lang.System.currentTimeMillis()
            open?.takeIf { now - it.first < OpenMillis }?.let { return it.second }
            return listOpen().also { open = now to it }
        }

        private fun listOpen(): Set<String>? = runCatching {
            val codex = ProcessHandle.allProcesses()
                .filter { process -> process.info().command().orElse("").substringAfterLast('/').startsWith("codex") }
                .map { it.pid() }.toList()
            if (codex.isEmpty()) return@runCatching emptySet<String>()
            val lsof = ProcessBuilder("lsof", "-n", "-P", "-Fn", "-p", codex.joinToString(","))
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val output = CompletableFuture.supplyAsync {
                    lsof.inputStream.bufferedReader().use { it.readLines() }
                }
                if (!lsof.waitFor(3, TimeUnit.SECONDS)) return@runCatching null
                output.get(1, TimeUnit.SECONDS)
                    .filter { it.startsWith("n") && it.endsWith(".jsonl") }
                    .map { it.drop(1) }
                    .toSet()
            } finally {
                if (lsof.isAlive) lsof.destroyForcibly()
            }
        }.getOrNull()
    }
}

object HarnessSessions {
    private const val WindowMillis = 72 * 3_600_000L
    private const val HeadBytes = 256 * 1024
    private const val TailBytes = 768 * 1024
    private const val TimelineBytes = 4 * 1024 * 1024
    private const val StepsKept = 40
    private const val ChecklistFiles = 20
    private const val EntriesKept = 400
    private const val EntryChars = 16_000
    private const val ParsedKept = 4_096
    private const val TotalsKept = 512
    private const val EditScansKept = 512
    private const val ReadCacheKept = 32
    private const val ReadCacheTtlMillis = 3_000L
    private const val ReadCacheTtlNanos = 3_000_000_000L
    private const val TrimmedParsedKept = 512
    private const val TrimmedTotalsKept = 128
    private const val TrimmedEditScansKept = 128
    private const val ScanBytes = 1 shl 20
    private const val NewLine = '\n'.code.toByte()
    private val ApprovalEvents = setOf("exec_approval_request", "apply_patch_approval_request", "request_user_input")
    private val EditTools = setOf("Edit", "Write", "MultiEdit", "NotebookEdit")
    private val ClaudeTool = "\"name\":\"".encodeToByteArray()
    private val ClaudeEdits = EditTools.map { "$it\"".encodeToByteArray() }
    private val CodexItem = "\"type\":\"".encodeToByteArray()
    private val CodexEdits = listOf("FileChange\"".encodeToByteArray())
    private val AntigravityEdits = listOf("replace_file_content\"", "multi_replace_file_content\"", "write_to_file\"", "edit_file\"", "write_file\"").map { it.encodeToByteArray() }
    private val AntigravityEditTools = setOf("replace_file_content", "multi_replace_file_content", "write_to_file", "edit_file", "write_file")
    private val AntigravityBrains = listOf(".gemini/antigravity/brain", ".gemini/antigravity-cli/brain")
    private val AntigravityCaches = listOf(".gemini/antigravity/cache/last_conversations.json", ".gemini/antigravity-cli/cache/last_conversations.json")

    private data class ReadCacheKey(val workspacePath: String, val homePath: String)

    private class ReadCacheEntry(
        val storedAtNanos: Long,
        val queryNow: Long,
        val sessions: List<HarnessSession>,
    ) {
        fun isFresh(nowNanos: Long, now: Long): Boolean =
            nowNanos - storedAtNanos < ReadCacheTtlNanos && abs(now - queryNow) < ReadCacheTtlMillis
    }

    private class InFlightRead(
        val queryNow: Long,
        val future: CompletableFuture<List<HarnessSession>>,
    )

    private val readCache = object : LinkedHashMap<ReadCacheKey, ReadCacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReadCacheKey, ReadCacheEntry>?): Boolean =
            size > ReadCacheKept
    }
    private val inFlightReads = ConcurrentHashMap<ReadCacheKey, InFlightRead>()

    fun read(
        workspace: File,
        home: File = File(System.getProperty("user.home")),
        now: Long = System.currentTimeMillis(),
        processes: HarnessProcesses = HarnessProcesses.System,
    ): List<HarnessSession> {
        if (processes !== HarnessProcesses.System) {
            return readUncached(workspace, home, now, processes)
        }
        val key = ReadCacheKey(
            workspacePath = runCatching { workspace.canonicalPath }.getOrElse { workspace.absolutePath },
            homePath = runCatching { home.canonicalPath }.getOrElse { home.absolutePath },
        )
        val nowNanos = System.nanoTime()
        synchronized(readCache) {
            readCache[key]?.takeIf { it.isFresh(nowNanos, now) }?.let { return it.sessions }
        }
        val existing = inFlightReads[key]
        if (existing != null && abs(now - existing.queryNow) < ReadCacheTtlMillis) {
            return awaitInFlight(existing.future)
        }
        val candidate = InFlightRead(now, CompletableFuture())
        val winner = inFlightReads.putIfAbsent(key, candidate)
        if (winner != null) {
            if (abs(now - winner.queryNow) < ReadCacheTtlMillis) {
                return awaitInFlight(winner.future)
            }
            return readUncached(workspace, home, now, processes)
        }
        return try {
            val result = readUncached(workspace, home, now, processes)
            val completedNanos = System.nanoTime()
            synchronized(readCache) {
                readCache[key] = ReadCacheEntry(completedNanos, now, result)
            }
            candidate.future.complete(result)
            result
        } catch (failure: Throwable) {
            candidate.future.completeExceptionally(failure)
            throw failure
        } finally {
            inFlightReads.remove(key, candidate)
        }
    }

    private fun awaitInFlight(future: CompletableFuture<List<HarnessSession>>): List<HarnessSession> = try {
        future.get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }

    private fun readUncached(
        workspace: File,
        home: File,
        now: Long,
        processes: HarnessProcesses,
    ): List<HarnessSession> {
        val roots = GitWorktrees.federatedRoots(workspace, now)
        val since = now - WindowMillis
        return (claude(home, since, now, roots, processes) + codex(home, since, now, roots, processes.openTranscripts()) + antigravity(home, since, now, roots))
            .sortedByDescending { it.lastActiveAt }
            .distinctBy { it.runtime to it.id }
    }

    internal fun nativeClaude(
        home: File,
        since: Long,
        processes: HarnessProcesses,
        inbox: File,
        now: Long = System.currentTimeMillis(),
    ): List<NativeSession> {
        val live = claudeLive(home, "/", processes)
        val recent = claudeFiles(home, since).sortedByDescending(File::lastModified).take(NativeSessions.MaxSessions)
        val found = recent.mapNotNull { file ->
            val id = file.nameWithoutExtension
            val address = validNativeAddress(SessionApp.Claude, id) ?: return@mapNotNull null
            val head = readNativeRecords(file, false)
            val tail = readNativeRecords(file, true)
            val entry = live[id]
            val metadata = (head + tail).filterNot { it.text("isSidechain") == "true" }
            NativeSession(address, "claude",
                metadata.asReversed().firstNotNullOfOrNull { it.field("customTitle", "agentName") } ?: entry?.name
                    ?: metadata.firstNotNullOfOrNull(::claudePrompt)?.oneLine() ?: "Untitled session",
                metadata.asReversed().firstNotNullOfOrNull { it.field("relocatedCwd", "cwd") } ?: entry?.cwd,
                nativeClaudeState(id, inbox, entry, processes, now), nativeTime(maxOf(file.lastModified(), entry?.updatedAt ?: 0L)),
                metadata.asReversed().firstNotNullOfOrNull { it.nested("message")?.field("model") })
        }
        val seen = found.map { it.address }.toSet()
        return found + live.values.mapNotNull { entry ->
            val address = validNativeAddress(SessionApp.Claude, entry.sessionId) ?: return@mapNotNull null
            if (address in seen) return@mapNotNull null
            NativeSession(address, "claude", entry.name ?: "Untitled session", entry.cwd,
                nativeClaudeState(entry.sessionId, inbox, entry, processes, now), nativeTime(entry.updatedAt ?: entry.startedAt ?: since))
        }
    }

    private fun nativeClaudeState(
        id: String,
        inbox: File,
        entry: ClaudeLive?,
        processes: HarnessProcesses,
        now: Long,
    ): String = when {
        entry?.status in setOf("waiting", "needs_input", "needs_permission") -> "waiting"
        entry?.activity == HarnessActivity.Working -> "working"
        isClaudeWaiterLiveForEntry(inbox.resolve("claude-$id.waiter"), id, entry, processes, now) -> "listening"
        else -> "idle"
    }

    fun isClaudeWaiterLive(
        waiterFile: File,
        sessionId: String,
        processes: HarnessProcesses = HarnessProcesses.System,
        now: Long = System.currentTimeMillis(),
    ): Boolean = isClaudeWaiterLiveForEntry(waiterFile, sessionId, null, processes, now)

    private fun isClaudeWaiterLiveForEntry(
        waiterFile: File,
        sessionId: String,
        entry: ClaudeLive?,
        processes: HarnessProcesses,
        now: Long,
    ): Boolean {
        val path = waiterFile.toPath()
        if (!java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        if (waiterFile.length() > MaxWaiterBytes) return false
        val text = runCatching { waiterFile.readText().trim() }.getOrNull() ?: return false
        if (text.isEmpty()) {
            if (entry != null) return processes.alive(entry.pid)
            return waiterFile.lastModified() >= now - WaiterFreshnessMillis
        }
        val plainPid = text.toLongOrNull()
        if (plainPid != null) return plainPid > 0L && processes.alive(plainPid)
        val obj = parse(text) ?: return false
        val ownerSession = obj.field("sessionId", "session")
        if (ownerSession != null && ownerSession != sessionId) return false
        val pid = obj.long("pid") ?: return false
        if (pid <= 0L || !processes.alive(pid)) return false
        val expectedStart = obj.long("startedAt") ?: obj.long("processStartMillis")
        val actualStart = processes.startTimeMillis(pid)
        if (expectedStart != null && actualStart != null && abs(actualStart - expectedStart) > WaiterStartSkewMillis) {
            return false
        }
        val expiresAt = obj.long("expiresAt")
        if (expiresAt != null && expiresAt < now) return false
        val updatedAt = obj.long("updatedAt")
        if (updatedAt != null && now - updatedAt > WaiterFreshnessMillis) return false
        return true
    }

    /** Deletes a stale waiter claim only if it is a regular file owned by [sessionId] and proven dead/expired. */
    fun pruneStaleClaudeWaiter(
        inbox: File,
        sessionId: String,
        processes: HarnessProcesses = HarnessProcesses.System,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val waiter = inbox.resolve("claude-$sessionId.waiter")
        val path = waiter.toPath()
        if (!java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        if (isClaudeWaiterLive(waiter, sessionId, processes, now)) return false
        val text = runCatching { waiter.readText().trim() }.getOrNull() ?: return false
        if (text.isNotEmpty() && text.toLongOrNull() == null) {
            val ownerSession = parse(text)?.field("sessionId", "session")
            if (ownerSession != null && ownerSession != sessionId) return false
        }
        return runCatching { java.nio.file.Files.deleteIfExists(path) }.getOrDefault(false)
    }

    private const val MaxWaiterBytes = 4096L
    private const val WaiterFreshnessMillis = 5 * 60_000L
    private const val WaiterStartSkewMillis = 5_000L

    internal fun nativeClaudeLive(home: File, processes: HarnessProcesses, id: String): Boolean =
        id in claudeLive(home, "/", processes)

    internal fun nativeClaudeFile(home: File, id: String): File? =
        home.resolve(".claude/projects").listFiles().orEmpty().asSequence()
            .map { it.resolve("$id.jsonl") }.filter(File::isFile).uniqueTranscript()

    internal fun nativeCodexFiles(home: File, since: Long, now: Long): List<File> =
        codexFiles(home, since, now).sortedByDescending(File::lastModified).take(NativeSessions.MaxSessions)

    internal fun nativeCodexFile(home: File, id: String, now: Long): File? =
        codexFiles(home, 0, now).asSequence().filter { it.name.endsWith("-$id.jsonl") }.uniqueTranscript()

    private fun Sequence<File>.uniqueTranscript(): File? {
        val matches = distinctBy { it.canonicalPath }.take(2).toList()
        require(matches.size <= 1) { "Multiple transcripts own this address. Select a unique session." }
        return matches.singleOrNull()
    }

    internal fun nativeCodexFallback(
        file: File,
        open: Set<String>?,
        now: Long,
        activeThreads: Set<String> = emptySet(),
        queuedCounts: Map<String, Int> = emptyMap(),
    ): NativeSession? {
        val meta = readNativeRecords(file, false).firstOrNull { it.field("type") == "session_meta" }?.nested("payload") ?: return null
        val id = meta.field("id") ?: return null
        if (validNativeAddress(SessionApp.Codex, id) == null) return null
        return nativeCodex(
            file = file,
            open = open,
            now = now,
            id = id,
            title = meta.field("title"),
            folder = meta.field("cwd"),
            updated = file.lastModified(),
            turnInProgress = id in activeThreads,
            queuedMessages = queuedCounts[id],
        )
    }

    internal fun nativeCodex(
        file: File?,
        open: Set<String>?,
        now: Long,
        id: String,
        title: String?,
        folder: String?,
        updated: Long,
        defaultModel: String? = null,
        turnInProgress: Boolean = false,
        queuedMessages: Int? = null,
    ): NativeSession {
        val head = file?.let { readNativeRecords(it, false) }.orEmpty()
        val tail = file?.let { readNativeRecords(it, true) }.orEmpty()
        val payloads = tail.filter { it.field("type") == "event_msg" }.mapNotNull { it.nested("payload") }
        val held = file != null && (open?.contains(file.path) == true || now - file.lastModified() <= HarnessSession.LiveMillis)
        val tailTurn = payloads.lastOrNull { it.field("type") in NativeTurnEvents }
        val reverse = if (tailTurn == null && held && file != null) {
            runCatching {
                WorkLogs.reverseRecord(file, file.length(), "\"event_msg\"") {
                    it.field("type") == "event_msg" && it.nested("payload")?.field("type") in NativeTurnEvents
                }
            }.getOrNull()
        } else {
            null
        }
        val last = tailTurn ?: reverse?.record?.nested("payload")
        val isRunning = turnInProgress ||
            (reverse?.capped == true && held) ||
            last?.field("type") in setOf("task_started", "turn_started")
        val state = when {
            held && isRunning && payloads.lastOrNull()?.field("type") in ApprovalEvents -> "waiting"
            held && isRunning -> "working"
            else -> "idle"
        }
        val context = (head + tail).lastOrNull { it.field("type") == "turn_context" }?.nested("payload")
        val fallbackTitle = head.firstNotNullOfOrNull { record ->
            record.nested("payload")?.takeIf { it.field("type") == "user_message" }?.field("message")
        }
        val resolvedModel = context?.field("model") ?: defaultModel?.takeIf(String::isNotBlank)
        return NativeSession(
            address = NativeAddress(SessionApp.Codex, id).toString(),
            app = "codex",
            title = (title?.takeIf(String::isNotBlank) ?: fallbackTitle ?: "Untitled session").oneLine(),
            folder = folder ?: context?.field("cwd"),
            state = state,
            lastActivity = nativeTime(maxOf(updated, file?.lastModified() ?: 0L)),
            model = resolvedModel,
            queuedMessages = queuedMessages?.takeIf { it > 0 },
        )
    }

    internal fun nativeAntigravity(
        home: File,
        since: Long,
        summaries: Map<String, JsonObject>,
        projectsById: Map<String, List<AntigravityApp.Project>> = emptyMap(),
    ): List<NativeSession> {
        val folderCache = AntigravityCaches.flatMap { path ->
            home.resolve(path).takeIf { it.isFile && it.length() <= HeadBytes }
                ?.let { runCatching { parse(it.readText()) }.getOrNull() }.orEmpty()
                .entries.mapNotNull { (folder, id) -> (id as? JsonPrimitive)?.contentOrNull?.let { it to folder } }
        }.toMap()
        val files = antigravityFiles(home, since)
            .sortedByDescending(File::lastModified)
            .take(NativeSessions.MaxSessions * 2)
            .groupBy { it.parentFile.parentFile.parentFile.name }
        val live = summaries.entries.sortedByDescending { (_, value) -> nativeAntigravityTime(value) ?: 0L }
            .take(NativeSessions.MaxSessions).map { it.key }
        return (live + files.keys).distinct().mapNotNull { id ->
            val address = validNativeAddress(SessionApp.Antigravity, id) ?: return@mapNotNull null
            val summary = summaries[id]
            val candidateFiles = files[id].orEmpty()
            val file = candidateFiles.firstOrNull { "/.gemini/antigravity/brain/" in it.path } ?: candidateFiles.firstOrNull()
            val last = maxOf(summary?.let(::nativeAntigravityTime) ?: 0L, file?.lastModified() ?: 0L)
            val status = summary?.field("status")
            val state = when {
                status == "CASCADE_RUN_STATUS_RUNNING" -> "working"
                status?.contains("WAITING") == true -> "waiting"
                else -> "idle"
            }
            if (last < since && state == "idle") return@mapNotNull null
            val head = file?.let { readNativeRecords(it, false) }.orEmpty()
            val title = summary?.field("summary", "title") ?: head.firstNotNullOfOrNull { record ->
                record.takeIf { it.field("type") == "USER_INPUT" }?.let(::antigravityPrompt)
            }
            val summaryFolder = summary?.let { AntigravityApp.conversationFolder(it, projectsById) }
            val folder = summaryFolder
                ?: folderCache[id]?.let(::nativeFolder)
                ?: file?.let { inferAntigravityTranscriptFolder(it, head) }
            NativeSession(address, "agy", (title ?: "Untitled session").oneLine(), folder, state,
                nativeTime(if (last == 0L) since else last), summary?.field("model") ?: AntigravityConversationModels.of(id))
        }
    }

    private fun inferAntigravityTranscriptFolder(file: File, head: List<JsonObject>): String? {
        for (record in head) {
            val direct = record.field("cwd", "workspacePath", "workspaceUri", "folder")
            if (direct != null) return nativeFolder(direct)
            val content = record.field("content").orEmpty()
            val cwdMatch = CliWorkingDirPattern.find(content)?.groupValues?.get(1)?.trim()
            if (cwdMatch != null) return nativeFolder(cwdMatch)
        }
        val snapshot = runCatching { WorkLogs.gemini(file, root = null, rail = true) }.getOrNull() ?: return null
        val dirs = snapshot.paths.mapNotNull { path ->
            val f = File(path)
            if (f.isAbsolute) (if (f.isDirectory) f else f.parentFile)?.path else null
        }.distinct()
        return dirs.firstOrNull()
    }

    private val CliWorkingDirPattern = Regex("Command Working Directory:\\s*(/[^\\r\\n]+)")

    internal fun nativeReplies(address: NativeAddress, file: File?, last: Int, since: Long?): NativeReplies {
        requireNotNull(file) { "No transcript is available for $address" }
        val records = records(file, true, TimelineBytes)
        val entries = when (address.app) {
            SessionApp.Claude -> records.flatMap { record ->
                if (record.field("type") == "assistant" && record.text("isSidechain") != "true")
                    claudeEntries(record, "/").filter { it.kind == HarnessEntryKind.Reply } else emptyList()
            }
            SessionApp.Codex -> records.flatMap { codexEntries(it, "/").filter { entry -> entry.kind == HarnessEntryKind.Reply } }
                .ifEmpty {
                    records.mapNotNull { record ->
                        val payload = record.nested("payload") ?: return@mapNotNull null
                        if (record.field("type") != "event_msg" || payload.field("type") != "agent_message") return@mapNotNull null
                        payload.field("message")?.let { HarnessEntry(instant(record.field("timestamp")), HarnessEntryKind.Reply, it.take(EntryChars)) }
                    }
                }
            SessionApp.Antigravity -> records.mapNotNull { record ->
                if (record.field("type") != "PLANNER_RESPONSE") return@mapNotNull null
                record.field("content")?.let { HarnessEntry(instant(record.field("created_at")), HarnessEntryKind.Reply, it.take(EntryChars)) }
            }
        }
        val eligible = entries.filter { since == null || it.at?.let { time -> time >= since } == true }.takeLast(last)
        var budget = 48_000
        val replies = eligible.asReversed().mapNotNull { entry ->
            if (budget == 0) return@mapNotNull null
            val text = entry.text.take(budget)
            budget -= text.length
            NativeReply(entry.at?.let(::nativeTime), text)
        }.asReversed()
        return NativeReplies(address.toString(), replies, file.length() > TimelineBytes || replies.size < eligible.size ||
            replies.map { it.text } != eligible.map { it.text })
    }

    private fun validNativeAddress(app: SessionApp, id: String): String? =
        runCatching { NativeAddress(app, id).toString() }.getOrNull()

    private fun readNativeRecords(file: File, tail: Boolean): List<JsonObject> =
        runCatching { records(file, tail, 96 * 1024) }.getOrDefault(emptyList())

    private fun nativeTime(time: Long): String = Instant.ofEpochMilli(time).toString()

    private fun nativeAntigravityTime(summary: JsonObject): Long? =
        summary.field("lastModifiedTime", "lastUpdateTime", "updatedAt", "lastActivity", "createdAt")?.let { value ->
            instant(value) ?: value.toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000 else it }
        }

    private val NativeTurnEvents = setOf("task_started", "turn_started", "task_complete", "turn_completed", "turn_aborted")

    fun refresh(session: HarnessSession, home: File, now: Long, processes: HarnessProcesses): HarnessSession? {
        val file = File(session.transcript)
        if (!file.isFile) return null
        val worktrees = listOf(GitWorktree(File(session.directory), branch = null))
        return when (session.runtime) {
            RuntimeKind.Codex -> codexSession(file, mapOf(session.id to session.title), worktrees, processes.openTranscripts(), now)
            RuntimeKind.ClaudeCode -> claudeSession(file, worktrees, claudeLive(home, worktrees, processes), now)
            RuntimeKind.Gemini -> parsed(file, session.directory) { antigravityParse(file, session.id, session.directory, worktrees) }
                ?.let { it.copy(activity = geminiActivity(file, it.activity, now)) }
            else -> session
        }
    }

    fun stamp(home: File = File(System.getProperty("user.home")), now: Long = System.currentTimeMillis()): Long {
        val since = now - WindowMillis
        val registry = File(home, ".claude/sessions").listFiles { file -> file.isFile && file.extension == "json" }.orEmpty().toList()
        return (registry + claudeFiles(home, since) + codexFiles(home, since, now) + antigravityFiles(home, since))
            .sumOf { file -> (file.path.hashCode() * 31L + file.lastModified()) * 31L + file.length() }
    }

    fun timeline(session: HarnessSession, workspace: File): HarnessTimeline {
        val file = File(session.transcript)
        if (session.transcript.isBlank() || !file.isFile) return HarnessTimeline(emptyList(), false)
        val root = workspace.canonicalPath
        val records = records(file, fromEnd = true, TimelineBytes)
        val entries = when (session.runtime) {
            RuntimeKind.Codex -> records.flatMap { codexEntries(it, root) }
            RuntimeKind.Gemini -> records.flatMap { antigravityEntries(it, root) }
            else -> records.flatMap { claudeEntries(it, root) }
        }
        return HarnessTimeline(entries.takeLast(EntriesKept), file.length() > TimelineBytes || entries.size > EntriesKept)
    }

    fun edited(session: HarnessSession, workspace: File): List<HarnessEdit> {
        val file = File(session.transcript)
        if (session.transcript.isBlank() || !file.isFile) return LinkedHashMap<String, Long?>().apply { add(session.steps) }.edits()
        val root = workspace.canonicalPath
        val key = "$root\u0000${file.path}"
        val known = editScans[key]?.takeIf { it.offset <= file.length() } ?: EditScan(0, emptyList())
        val latest = LinkedHashMap<String, Long?>().apply { known.edits.forEach { put(it.file, it.at) } }
        val (prefix, names) = when (session.runtime) {
            RuntimeKind.Codex -> CodexItem to CodexEdits
            RuntimeKind.Gemini -> ClaudeTool to AntigravityEdits
            else -> ClaudeTool to ClaudeEdits
        }
        val offset = lines(file, known.offset) { line ->
            if (line.mentions(prefix, names)) parse(line.decodeToString())?.let { latest.add(steps(it, session.runtime, root)) }
        }
        val edits = latest.edits()
        if (editScans.size >= EditScansKept) {
            synchronized(editScans) {
                if (editScans.size >= EditScansKept) {
                    val drop = maxOf(1, EditScansKept / 5)
                    editScans.entries
                        .sortedBy { it.value.lastUsed }
                        .take(drop)
                        .forEach { (k, v) -> editScans.remove(k, v) }
                }
            }
        }
        editScans[key] = EditScan(offset, edits, parsedSequence.incrementAndGet())
        return edits
    }

    private class EditScan(val offset: Long, val edits: List<HarnessEdit>, @Volatile var lastUsed: Long = 0L)

    private val editScans = ConcurrentHashMap<String, EditScan>()

    private fun steps(record: JsonObject, runtime: RuntimeKind, root: String): List<HarnessStep> {
        val at = instant(record.string("timestamp"))
        return when (runtime) {
            RuntimeKind.Codex -> record.nested("payload")?.takeIf { it.string("type") == "item_completed" }?.let { codexSteps(it.nested("item"), at, root) }.orEmpty()
            RuntimeKind.Gemini -> antigravitySteps(record, root)
            else -> (record.nested("message")?.get("content") as? JsonArray).orEmpty()
                .mapNotNull { block -> (block as? JsonObject)?.takeIf { it.string("type") == "tool_use" }?.let { claudeStep(it, at, root) } }
        }
    }

    private fun MutableMap<String, Long?>.add(steps: List<HarnessStep>) =
        steps.forEach { step -> step.file?.let { path -> this[path] = listOfNotNull(this[path], step.at).maxOrNull() } }

    private fun Map<String, Long?>.edits(): List<HarnessEdit> = map { (path, at) -> HarnessEdit(path, at) }

    private fun lines(file: File, from: Long, each: (ByteArray) -> Unit): Long = file.inputStream().use { input ->
        input.skipNBytes(from)
        val buffer = ByteArray(ScanBytes)
        val pending = java.io.ByteArrayOutputStream()
        var position = from
        var complete = from
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            var start = 0
            for (index in 0 until read) {
                if (buffer[index] != NewLine) continue
                if (pending.size() == 0) each(buffer.copyOfRange(start, index))
                else each(pending.apply { write(buffer, start, index - start) }.toByteArray().also { pending.reset() })
                start = index + 1
                complete = position + index + 1
            }
            pending.write(buffer, start, read - start)
            position += read
        }
        complete
    }

    private fun ByteArray.mentions(prefix: ByteArray, names: List<ByteArray>): Boolean {
        var at = find(prefix, 0)
        while (at >= 0) {
            val after = at + prefix.size
            if (names.any { matches(it, after) }) return true
            at = find(prefix, after)
        }
        return false
    }

    private fun ByteArray.find(marker: ByteArray, from: Int): Int {
        for (index in from..size - marker.size) if (matches(marker, index)) return index
        return -1
    }

    private fun ByteArray.matches(marker: ByteArray, at: Int): Boolean {
        if (at + marker.size > size) return false
        for (offset in marker.indices) if (this[at + offset] != marker[offset]) return false
        return true
    }

    private class ClaudeLive(
        val pid: Long, val sessionId: String, val cwd: String, val status: String?, val name: String?,
        val entrypoint: String?, val version: String?, val startedAt: Long?, val updatedAt: Long?,
    ) {
        val activity get() = when (status) {
            null, "idle" -> HarnessActivity.Waiting
            else -> HarnessActivity.Working
        }
    }

    private fun claudeLive(home: File, root: String, processes: HarnessProcesses): Map<String, ClaudeLive> =
        claudeLive(home, listOf(GitWorktree(File(root), null)), processes)

    private fun claudeLive(home: File, roots: List<GitWorktree>, processes: HarnessProcesses): Map<String, ClaudeLive> =
        File(home, ".claude/sessions").listFiles { file -> file.isFile && file.extension == "json" && file.length() <= HeadBytes }.orEmpty().mapNotNull { file ->
            val entry = runCatching { lenientJson.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull() ?: return@mapNotNull null
            val pid = entry.text("pid")?.toLongOrNull() ?: return@mapNotNull null
            val cwd = entry.text("cwd") ?: return@mapNotNull null
            val sessionId = entry.text("sessionId") ?: return@mapNotNull null
            if (matchRoot(cwd, roots) == null || !processes.alive(pid)) return@mapNotNull null
            ClaudeLive(pid, sessionId, cwd, entry.text("status"), entry.text("name"), entry.text("entrypoint"), entry.text("version"),
                entry.text("startedAt")?.toLongOrNull(), (entry.text("statusUpdatedAt") ?: entry.text("updatedAt"))?.toLongOrNull())
        }.associateBy { it.sessionId }

    private fun claude(home: File, since: Long, now: Long, roots: List<GitWorktree>, processes: HarnessProcesses): List<HarnessSession> {
        val live = claudeLive(home, roots, processes)
        val read = claudeFiles(home, since).mapNotNull { file -> runCatching { claudeSession(file, roots, live, now) }.getOrNull() }
        val seen = read.map { it.id }.toSet()
        return read + live.values.filter { it.sessionId !in seen }.map { entry ->
            val matched = matchRoot(entry.cwd, roots)
            HarnessSession(
                runtime = RuntimeKind.ClaudeCode,
                id = entry.sessionId,
                title = entry.name ?: "Untitled session",
                directory = entry.cwd,
                startedAt = entry.startedAt,
                lastActiveAt = entry.updatedAt ?: entry.startedAt ?: now,
                origin = entry.entrypoint,
                version = entry.version,
                branch = matched?.branch,
                model = null,
                effort = null,
                tokens = null,
                steps = emptyList(),
                transcript = "",
                activity = entry.activity,
                status = entry.status,
                pid = entry.pid,
            )
        }
    }

    private class ClaudeParsed(val session: HarnessSession, val customTitle: String?, val prompt: String?, val ended: Boolean)

    private fun claudeSession(file: File, roots: List<GitWorktree>, live: Map<String, ClaudeLive>, now: Long): HarnessSession? {
        val cacheKey = rootsKey(roots)
        val base = parsed(file, cacheKey) { claudeParse(file, roots) } ?: return null
        val running = live[base.session.id]
        return base.session.copy(
            title = (base.customTitle ?: running?.name ?: base.prompt ?: "Untitled session").oneLine(),
            origin = running?.entrypoint ?: base.session.origin,
            activity = running?.activity ?: if (base.ended) HarnessActivity.Ended else if (now - base.session.lastActiveAt <= HarnessSession.LiveMillis) HarnessActivity.Working else HarnessActivity.Ended,
            status = running?.status,
            pid = running?.pid,
        )
    }

    private fun claudeParse(file: File, roots: List<GitWorktree>): ClaudeParsed? = WorkLogs.claude(file, roots.first().canonicalPath) { reader ->
        val directory = reader.metadata["cwd"] ?: return@claude null
        val matched = matchRoot(directory, roots) ?: return@claude null
        val relRoot = matched.canonicalPath
        val steps = reader.calls.map { call ->
            val input = call.input
            val path = input.string("file_path") ?: input.string("notebook_path")
            val detail = input.string("description") ?: path?.relativeTo(relRoot) ?: input.string("command") ?: input.string("pattern")
                ?: input.string("url") ?: input.string("query")
            HarnessStep(call.at, call.name.toolLabel(), detail?.oneLine(), call.name.startsWith("mcp__reaktor__"), path?.takeIf { call.name in EditTools }?.relativeTo(relRoot))
        }
        val rollup = reader.samples.takeIf { it.isNotEmpty() }?.rollupTelemetry()
        val subagents = reader.sidechains().distinctBy { it.id }.map { sidechain ->
            val prompt = sidechain.log.turns.firstNotNullOfOrNull { it.prompt }?.oneLine()?.ifEmpty { null }
            val label = prompt ?: sidechain.agentId?.let { "Subagent $it" } ?: "Subagent"
            val sidechainRollup = sidechain.samples.takeIf { it.isNotEmpty() }?.rollupTelemetry()
            val usageTokens = sidechain.usage.let {
                if (it.inputTokens != null || it.outputTokens != null) (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) else null
            }
            val rollupTokens = sidechainRollup?.let {
                if (it.inputTokens != null || it.outputTokens != null) (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) else null
            }
            val tokens = listOfNotNull(usageTokens, rollupTokens).maxOrNull()?.takeIf { it > 0L }
            val costUsd = sidechain.usage.costUsd ?: sidechainRollup?.costUsd ?: sidechainRollup?.estimatedCostUsd
            val stepCount = sidechain.log.turns.sumOf { it.steps.size }
            val active = sidechain.log.turns.lastOrNull()?.open == true
            val failed = sidechain.log.turns.any { turn -> turn.steps.any { it.status == StepStatus.Failed } }
            HarnessSubagent(
                id = sidechain.id,
                title = label,
                model = sidechain.model,
                tokens = tokens,
                costUsd = costUsd,
                steps = stepCount,
                active = active,
                failed = failed,
                startedAt = sidechain.log.turns.firstNotNullOfOrNull { it.startedAt },
                lastActiveAt = sidechain.log.turns.lastOrNull()?.let { it.endedAt ?: it.startedAt },
            )
        }
        ClaudeParsed(HarnessSession(
            runtime = RuntimeKind.ClaudeCode, id = reader.metadata["sessionId"] ?: file.nameWithoutExtension,
            title = "", directory = directory, startedAt = instant(reader.metadata["timestamp"]), lastActiveAt = file.lastModified(),
            origin = reader.metadata["entrypoint"], version = reader.metadata["version"], branch = reader.metadata["gitBranch"] ?: matched.branch,
            model = reader.model, effort = null, tokens = rollup?.let { if (it.inputTokens != null || it.outputTokens != null) (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) else null },
            steps = steps, transcript = file.path, files = steps.mapNotNull { it.file }.distinct(),
            checklist = reader.checks.map { (item, files) -> HarnessCheck(item.text, item.state, files) }, checklistAt = reader.checklistAt, telemetry = rollup,
            subagents = subagents),
            ended = reader.ended, customTitle = reader.customTitle, prompt = reader.firstPrompt)
    }

    private fun claudeChecklist(records: List<JsonObject>, root: String): Pair<List<HarnessCheck>, Long?> {
        var checks = emptyList<HarnessCheck>()
        var at: Long? = null
        records.filter { it.string("type") == "assistant" && it.text("isSidechain") != "true" }.forEach { record ->
            (record.nested("message")?.get("content") as? JsonArray).orEmpty().forEach { element ->
                val block = (element as? JsonObject)?.takeIf { it.string("type") == "tool_use" } ?: return@forEach
                val name = block.string("name").orEmpty()
                val input = block.nested("input") ?: return@forEach
                val next = Checklist.claude(name, input, checks.map { PlanItem(it.text, it.state) })
                if (next != null) {
                    checks = checks.revised(next)
                    at = instant(record.string("timestamp"))
                } else if (name in EditTools) (input.string("file_path") ?: input.string("notebook_path"))?.let { checks = checks.touched(it.relativeTo(root)) }
            }
        }
        return checks to at
    }

    private fun codexChecklist(records: List<JsonObject>, root: String): Pair<List<HarnessCheck>, Long?> {
        var checks = emptyList<HarnessCheck>()
        var at: Long? = null
        records.forEach { record ->
            val payload = record.nested("payload") ?: return@forEach
            val item = payload.nested("item")
            when {
                record.string("type") == "response_item" && payload.string("type") == "function_call" && payload.string("name") == "update_plan" ->
                    payload.string("arguments")?.let(::parse)?.let { arguments ->
                        checks = checks.revised(Checklist.codex(arguments))
                        at = instant(record.string("timestamp"))
                    }
                record.string("type") == "event_msg" && payload.string("type") == "item_completed" && item?.string("type") == "FileChange" ->
                    item.nested("changes")?.keys.orEmpty().forEach { path -> checks = checks.touched(path.relativeTo(root)) }
            }
        }
        return checks to at
    }

    private fun List<HarnessCheck>.revised(next: List<PlanItem>): List<HarnessCheck> =
        next.map { item -> HarnessCheck(item.text, item.state, firstOrNull { it.text == item.text }?.files.orEmpty()) }

    private fun List<HarnessCheck>.touched(path: String): List<HarnessCheck> = map { check ->
        if (check.state == PlanState.Active && path !in check.files && check.files.size < ChecklistFiles) check.copy(files = check.files + path) else check
    }

    private fun claudePrompt(record: JsonObject): String? {
        if (record.string("type") != "user") return null
        val content = record.nested("message")?.get("content")
        val text = (content as? JsonPrimitive)?.contentOrNull
            ?: (content as? JsonArray)?.firstNotNullOfOrNull { block -> (block as? JsonObject)?.takeIf { it.string("type") == "text" }?.string("text") }
        return text?.trim()?.takeUnless { it.isEmpty() || it.startsWith("<") || it.startsWith("Caveat:") }
    }

    private fun claudeStep(block: JsonObject, at: Long?, root: String): HarnessStep {
        val name = block.string("name").orEmpty()
        val input = block.nested("input")
        val path = input?.string("file_path") ?: input?.string("notebook_path")
        val edits = name in EditTools
        val detail = input?.string("description") ?: path?.relativeTo(root) ?: input?.string("command") ?: input?.string("pattern")
            ?: input?.string("url") ?: input?.string("query")
        return HarnessStep(at, name.toolLabel(), detail?.oneLine(), name.startsWith("mcp__reaktor__"), path?.takeIf { edits }?.relativeTo(root))
    }

    private fun claudeEntries(record: JsonObject, root: String): List<HarnessEntry> {
        if (record.text("isSidechain") == "true") return emptyList()
        val at = instant(record.string("timestamp"))
        return when (record.string("type")) {
            "user" -> listOfNotNull(claudePrompt(record)?.let { HarnessEntry(at, HarnessEntryKind.Prompt, it.take(EntryChars)) })
            "assistant" -> (record.nested("message")?.get("content") as? JsonArray).orEmpty().mapNotNull { element ->
                val block = element as? JsonObject ?: return@mapNotNull null
                when (block.string("type")) {
                    "text" -> block.string("text")?.trim()?.takeIf(String::isNotEmpty)?.let { HarnessEntry(at, HarnessEntryKind.Reply, it.take(EntryChars)) }
                    "tool_use" -> claudeStep(block, at, root).let { HarnessEntry(at, HarnessEntryKind.Tool, it.tool, it.detail, it.file) }
                    else -> null
                }
            }
            else -> emptyList()
        }
    }

    private fun codex(home: File, since: Long, now: Long, roots: List<GitWorktree>, open: Set<String>?): List<HarnessSession> {
        val titles = File(home, ".codex/session_index.jsonl").takeIf(File::isFile)?.readLines().orEmpty()
            .mapNotNull(::parse).mapNotNull { entry -> entry.string("id")?.let { id -> entry.string("thread_name")?.let { id to it } } }.toMap()
        return codexFiles(home, since, now).mapNotNull { file -> runCatching { codexSession(file, titles, roots, open, now) }.getOrNull() }
    }

    private fun codexFiles(home: File, since: Long, now: Long): List<File> {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
        return (0L..14L).map { today.minusDays(it) }
            .flatMap { day -> File(home, ".codex/sessions/%04d/%02d/%02d".format(day.year, day.monthValue, day.dayOfMonth))
                .listFiles { file -> file.extension == "jsonl" && file.lastModified() >= since }.orEmpty().toList() }
    }

    private fun claudeFiles(home: File, since: Long): List<File> =
        File(home, ".claude/projects").listFiles().orEmpty().filter(File::isDirectory)
            .flatMap { project -> project.listFiles { file -> file.extension == "jsonl" && file.lastModified() >= since }.orEmpty().toList() }

    private class CodexParsed(val session: HarnessSession, val prompt: String?, val turning: Boolean, val asking: Boolean)

    private fun codexSession(file: File, titles: Map<String, String>, roots: List<GitWorktree>, open: Set<String>?, now: Long): HarnessSession? {
        val base = parsed(file, rootsKey(roots)) { codexParse(file, roots) } ?: return null
        val held = open?.contains(file.path)
        val recent = now - base.session.lastActiveAt <= HarnessSession.LiveMillis
        return base.session.copy(
            title = (titles[base.session.id] ?: base.prompt ?: "Untitled session").oneLine(),
            activity = when {
                base.turning && (held == true || held == null && recent) -> if (base.asking) HarnessActivity.NeedsYou else HarnessActivity.Working
                !base.turning && held == true -> HarnessActivity.Waiting
                else -> HarnessActivity.Ended
            },
        )
    }

    private fun codexParse(file: File, roots: List<GitWorktree>): CodexParsed? {
        val head = records(file, fromEnd = false, HeadBytes)
        val tail = records(file, fromEnd = true, TailBytes)
        val meta = head.firstOrNull { it.string("type") == "session_meta" }?.nested("payload") ?: return null
        val directory = meta.string("cwd") ?: return null
        val context = (head + tail).lastOrNull { it.string("type") == "turn_context" }?.nested("payload")
        val candidateDirs = listOf(directory) + (context?.get("workspace_roots") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val matched = candidateDirs.firstNotNullOfOrNull { matchRoot(it, roots) } ?: return null
        val relRoot = matched.canonicalPath
        val id = meta.string("id") ?: file.nameWithoutExtension
        val items = (head + tail).filter { it.string("type") == "event_msg" && it.nested("payload")?.string("type") == "item_completed" }
        val steps = tail.filter { it.string("type") == "event_msg" && it.nested("payload")?.string("type") == "item_completed" }
            .flatMap { record -> codexSteps(record.nested("payload")?.nested("item"), instant(record.string("timestamp")), relRoot) }
        val usage = tail.lastOrNull { it.string("type") == "event_msg" && it.nested("payload")?.string("type") == "token_count" }
            ?.nested("payload")?.nested("info")?.nested("total_token_usage")
        val events = tail.filter { it.string("type") == "event_msg" }.mapNotNull { it.nested("payload")?.string("type") }
            .filter { it != "token_count" && it != "thread_settings_applied" }
        val (checklist, checklistAt) = codexChecklist(tail, relRoot)
        val boundary = WorkLogs.codexStatus(file)
        val window = if (file.length() <= TailBytes) tail else head + tail
        val cursor = CodexTelemetry.SessionCursor(context?.string("model"))
        val samples = window.mapNotNull { record ->
            cursor.ingest(record)?.record?.normalize()?.takeIf { it.hasTokens || it.costUsd != null || it.compacted }
        }
        val rollup = samples.takeIf { it.isNotEmpty() }?.rollupTelemetry()
        val totalTokens = usage?.long("total_tokens") ?: rollup?.let {
            if (it.inputTokens != null || it.outputTokens != null) (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) else null
        }
        return CodexParsed(
            HarnessSession(
                runtime = RuntimeKind.Codex,
                id = id,
                title = "",
                directory = directory,
                startedAt = instant(meta.string("timestamp")),
                lastActiveAt = file.lastModified(),
                origin = meta.string("originator"),
                version = meta.string("cli_version"),
                branch = matched.branch,
                model = context?.string("model"),
                effort = context?.string("effort"),
                tokens = totalTokens,
                steps = steps.takeLast(StepsKept),
                transcript = file.path,
                files = steps.mapNotNull { it.file }.distinct(),
                checklist = checklist,
                checklistAt = checklistAt,
                telemetry = rollup,
                turnStartedAt = boundary?.takeIf { it.type == "task_started" }?.at,
                turnId = boundary?.takeIf { it.type == "task_started" }?.turnId,
            ),
            prompt = items.firstNotNullOfOrNull { record ->
                record.nested("payload")?.nested("item")?.takeIf { it.string("type") == "UserMessage" }?.let(::codexText)
            },
            turning = boundary?.type == "task_started",
            asking = events.lastOrNull() in ApprovalEvents,
        )
    }

    private fun antigravity(home: File, since: Long, now: Long, roots: List<GitWorktree>): List<HarnessSession> {
        val folders = AntigravityCaches.flatMap { path ->
            File(home, path).takeIf(File::isFile)?.let { runCatching { lenientJson.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
                .orEmpty().entries.mapNotNull { (folder, id) -> (id as? JsonPrimitive)?.contentOrNull?.let { it to folder } }
        }.toMap()
        val cacheKey = rootsKey(roots)
        return antigravityFiles(home, since).mapNotNull { file ->
            val id = file.parentFile.parentFile.parentFile.name
            runCatching { parsed(file, cacheKey) { antigravityParse(file, id, folders[id], roots) } }.getOrNull()
                ?.let { it.copy(activity = geminiActivity(file, it.activity, now)) }
        }
    }

    private fun geminiActivity(file: File, parsedActivity: HarnessActivity, now: Long): HarnessActivity {
        AntigravityApp.recordedRun(file, now)?.let { run ->
            return when {
                run.running -> HarnessActivity.Working
                !run.ended.isNullOrBlank() && run.ended != "EXECUTOR_TERMINATION_REASON_NO_TOOL_CALL" -> HarnessActivity.Ended
                else -> HarnessActivity.Waiting
            }
        }
        return when (parsedActivity) {
            HarnessActivity.Working -> if (now - file.lastModified() <= HarnessSession.LiveMillis) HarnessActivity.Working else HarnessActivity.Ended
            else -> parsedActivity
        }
    }

    private fun antigravityFiles(home: File, since: Long): List<File> =
        AntigravityBrains.flatMap { brain -> File(home, brain).listFiles().orEmpty().map { File(it, ".system_generated/logs/transcript.jsonl") } }
            .filter { it.isFile && it.lastModified() >= since }

    private fun antigravityParse(file: File, id: String, folder: String?, roots: List<GitWorktree>): HarnessSession? {
        val snapshot = WorkLogs.gemini(file, root = null, rail = true)
        val log = snapshot.log
        val turn = log.turns.lastOrNull() ?: return null
        val firstPrompt = log.turns.firstNotNullOfOrNull { it.prompt }
            ?: if (log.earlier) records(file, fromEnd = false, HeadBytes).firstNotNullOfOrNull(::antigravityPrompt) else null
        if (firstPrompt == null) return null
        val matched = folder?.let { matchRoot(it, roots) }
            ?: snapshot.paths.firstNotNullOfOrNull { matchRoot(it, roots) }
            ?: return null
        val relRoot = matched.canonicalPath
        val steps = log.turns.flatMap { it.steps }.mapNotNull { step -> when (step) {
            is WorkStep.Command -> HarnessStep(step.at, "run command", step.command.oneLine(), false)
            is WorkStep.Edit -> {
                val relative = step.file.relativeTo(relRoot)
                HarnessStep(step.at, "edit", relative, false, relative)
            }
            is WorkStep.Tool -> HarnessStep(step.at, step.name, step.summary?.relativeTo(relRoot), step.server == "reaktor" || step.name.startsWith("mcp_reaktor"))
            else -> null
        } }
        val desktop = "/.gemini/antigravity/brain/" in file.path
        val model = if (desktop) AntigravityConversationModels.of(id) else null
        val samples = snapshot.samples.map { sample ->
            val resolvedModel = sample.model ?: model
            if (resolvedModel != null) sample.copy(model = resolvedModel).normalize() else sample.normalize()
        }.filter { it.hasTokens || it.costUsd != null }
        val rollup = samples.takeIf { it.isNotEmpty() }?.rollupTelemetry()
        val tokens = rollup?.let { if (it.inputTokens != null || it.outputTokens != null) (it.inputTokens ?: 0L) + (it.outputTokens ?: 0L) else null }
        return HarnessSession(
            runtime = RuntimeKind.Gemini,
            id = id,
            title = firstPrompt.oneLine().ifEmpty { "Untitled session" },
            directory = folder ?: matched.canonicalPath,
            startedAt = log.turns.firstNotNullOfOrNull { it.startedAt },
            lastActiveAt = file.lastModified(),
            origin = if (desktop) "ide" else "cli",
            version = null,
            branch = matched.branch,
            model = model,
            effort = model?.substringAfterLast('-')?.takeIf { it in setOf("low", "medium", "high", "xhigh") },
            tokens = tokens,
            steps = steps.takeLast(StepsKept),
            transcript = file.path,
            files = steps.mapNotNull { it.file }.distinct(),
            telemetry = rollup,
            activity = when {
                turn.steps.any { it is WorkStep.Note && it.kind in setOf(NoteKind.Error, NoteKind.Interrupted) } -> HarnessActivity.Ended
                turn.open -> HarnessActivity.Working
                else -> HarnessActivity.Waiting
            },
        )
    }

    private fun antigravityPrompt(record: JsonObject): String? {
        if (record.string("type") != "USER_INPUT") return null
        val text = record.string("content")?.trim().orEmpty()
        val request = if (text.startsWith("<")) Regex("<USER_REQUEST>(.*?)</USER_REQUEST>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1) else text
        return request?.trim()?.takeIf(String::isNotEmpty)
    }

    private fun antigravitySteps(record: JsonObject, root: String): List<HarnessStep> {
        if (record.string("type") != "PLANNER_RESPONSE") return emptyList()
        val at = instant(record.string("created_at"))
        return (record["tool_calls"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { call ->
            val name = call.string("name").orEmpty()
            val args = call.nested("args")?.parsedArguments()
            val path = (args?.string("TargetFile") ?: args?.string("AbsolutePath") ?: args?.string("Path"))?.relativeTo(root)
            val detail = args?.string("CommandLine") ?: path ?: args?.string("Pattern") ?: args?.string("toolSummary")
            HarnessStep(at, name.replace('_', ' '), detail?.oneLine(), name.startsWith("mcp_reaktor"), path?.takeIf { name in AntigravityEditTools })
        }
    }

    private fun antigravityEntries(record: JsonObject, root: String): List<HarnessEntry> {
        val at = instant(record.string("created_at"))
        return when (record.string("type")) {
            "USER_INPUT" -> listOfNotNull(antigravityPrompt(record)?.let { HarnessEntry(at, HarnessEntryKind.Prompt, it.take(EntryChars)) })
            "PLANNER_RESPONSE" -> listOfNotNull(record.string("content")?.trim()?.takeIf(String::isNotEmpty)?.let { HarnessEntry(at, HarnessEntryKind.Reply, it.take(EntryChars)) }) +
                antigravitySteps(record, root).map { HarnessEntry(at, HarnessEntryKind.Tool, it.tool, it.detail, it.file) }
            else -> emptyList()
        }
    }

    private fun codexText(item: JsonObject): String? = (item["content"] as? JsonArray).orEmpty()
        .firstNotNullOfOrNull { block -> (block as? JsonObject)?.string("text") }?.trim()?.takeUnless { it.isEmpty() || it.startsWith("<") }

    private fun codexCommand(item: JsonObject): String? =
        (item["parsed_cmd"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("cmd") }.joinToString(" && ").takeIf(String::isNotBlank)
            ?: ((item["command"] as? JsonArray)?.lastOrNull() as? JsonPrimitive)?.contentOrNull

    private fun codexSteps(item: JsonObject?, at: Long?, root: String): List<HarnessStep> = when (item?.string("type")) {
        "McpToolCall" -> listOf(HarnessStep(at, "${item.string("server")} · ${item.string("tool")}", null, item.string("server") == "reaktor"))
        "CommandExecution" -> listOf(HarnessStep(at, "shell", codexCommand(item)?.oneLine(), false))
        "FileChange" -> item.nested("changes")?.keys.orEmpty().map { path -> HarnessStep(at, "edit", path.relativeTo(root), false, path.relativeTo(root)) }
        else -> emptyList()
    }

    private fun codexEntries(record: JsonObject, root: String): List<HarnessEntry> {
        if (record.string("type") != "event_msg") return emptyList()
        val payload = record.nested("payload") ?: return emptyList()
        if (payload.string("type") != "item_completed") return emptyList()
        val item = payload.nested("item") ?: return emptyList()
        val at = instant(record.string("timestamp"))
        return when (item.string("type")) {
            "UserMessage" -> listOfNotNull(codexText(item)?.let { HarnessEntry(at, HarnessEntryKind.Prompt, it.take(EntryChars)) })
            "AgentMessage" -> listOfNotNull(codexText(item)?.let { HarnessEntry(at, HarnessEntryKind.Reply, it.take(EntryChars)) })
            "ContextCompaction" -> listOf(HarnessEntry(at, HarnessEntryKind.Note, "Context compacted"))
            else -> codexSteps(item, at, root).map { HarnessEntry(at, HarnessEntryKind.Tool, it.tool, it.detail, it.file) }
        }
    }

    fun totals(session: HarnessSession): SessionTotals? {
        val file = session.transcript.takeIf(String::isNotBlank)?.let(::File)?.takeIf(File::isFile) ?: return null
        val modified = file.lastModified()
        val length = file.length()
        synchronized(totalsLock) {
            totalsRead[file.path]?.takeIf { it.modified == modified && it.length == length }?.let { return it.value as SessionTotals }
        }
        val marker = when (session.runtime) {
            RuntimeKind.ClaudeCode -> "\"tool_use\""
            RuntimeKind.Codex -> "item_completed"
            RuntimeKind.Gemini -> "PLANNER_RESPONSE"
            else -> return null
        }
        var steps = 0
        var door = 0
        file.useLines { lines ->
            lines.filter { marker in it }.mapNotNull(::parse).forEach { record ->
                recordSteps(session.runtime, record, session.directory).forEach { step ->
                    steps++
                    if (step.door) door++
                }
            }
        }
        val result = SessionTotals(steps, door)
        synchronized(totalsLock) {
            totalsRead[file.path] = Parsed(modified, length, result, parsedSequence.incrementAndGet())
        }
        return result
    }

    private fun recordSteps(runtime: RuntimeKind, record: JsonObject, root: String): List<HarnessStep> = when (runtime) {
        RuntimeKind.ClaudeCode -> if (record.string("type") != "assistant") emptyList()
            else (record.nested("message")?.get("content") as? JsonArray).orEmpty()
                .mapNotNull { block -> (block as? JsonObject)?.takeIf { it.string("type") == "tool_use" }?.let { claudeStep(it, null, root) } }
        RuntimeKind.Codex -> if (record.string("type") == "event_msg" && record.nested("payload")?.string("type") == "item_completed")
            codexSteps(record.nested("payload")?.nested("item"), null, root) else emptyList()
        RuntimeKind.Gemini -> antigravitySteps(record, root)
        else -> emptyList()
    }

    private fun records(file: File, fromEnd: Boolean, limit: Int): List<JsonObject> = RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        val size = minOf(length, limit.toLong()).toInt()
        val start = if (fromEnd) length - size else 0L
        val bytes = ByteArray(size).also { raf.seek(start); raf.readFully(it) }
        val lines = bytes.decodeToString().split('\n')
        val whole = when {
            fromEnd && start > 0 -> lines.drop(1)
            !fromEnd && size < length -> lines.dropLast(1)
            else -> lines
        }
        whole.mapNotNull(::parse)
    }

    private class Parsed(val modified: Long, val length: Long, val value: Any?, @Volatile var lastUsed: Long = 0L)

    private val parsedFiles = ConcurrentHashMap<String, Parsed>()
    private val parsedSequence = AtomicLong()

    private val totalsLock = Any()
    private val totalsRead = object : LinkedHashMap<String, Parsed>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Parsed>?): Boolean =
            size > TotalsKept
    }

    fun trimCache(
        maxParsed: Int = TrimmedParsedKept,
        maxTotals: Int = TrimmedTotalsKept,
        maxEditScans: Int = TrimmedEditScansKept,
    ): Int {
        var removed = 0
        synchronized(readCache) {
            removed += readCache.size
            readCache.clear()
        }
        NativeSessions.trimCache()
        synchronized(parsedFiles) {
            val keep = maxParsed.coerceAtLeast(0)
            val excess = parsedFiles.size - keep
            if (excess > 0) {
                parsedFiles.entries
                    .sortedBy { it.value.lastUsed }
                    .take(excess)
                    .forEach { (k, v) -> if (parsedFiles.remove(k, v)) removed++ }
            }
        }
        synchronized(totalsLock) {
            val keep = maxTotals.coerceAtLeast(0)
            while (totalsRead.size > keep) {
                val iterator = totalsRead.entries.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        synchronized(editScans) {
            val keep = maxEditScans.coerceAtLeast(0)
            val excess = editScans.size - keep
            if (excess > 0) {
                editScans.entries
                    .sortedBy { it.value.lastUsed }
                    .take(excess)
                    .forEach { (k, v) -> if (editScans.remove(k, v)) removed++ }
            }
        }
        return removed
    }

    internal fun parsedCacheSizeForTest(): Int = parsedFiles.size

    internal fun parsedCacheCapacityForTest(): Int = ParsedKept

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> parsed(file: File, root: String, parse: () -> T?): T? {
        val key = "$root\u0000${file.path}"
        val modified = file.lastModified()
        val length = file.length()
        parsedFiles[key]?.takeIf { it.modified == modified && it.length == length }?.let {
            it.lastUsed = parsedSequence.incrementAndGet()
            return it.value as T?
        }
        val value = parse()
        evictOldestParsedIfFull()
        parsedFiles[key] = Parsed(modified, length, value, parsedSequence.incrementAndGet())
        return value
    }

    private fun evictOldestParsedIfFull() {
        if (parsedFiles.size < ParsedKept) return
        synchronized(parsedFiles) {
            if (parsedFiles.size < ParsedKept) return
            val drop = maxOf(1, ParsedKept / 10)
            parsedFiles.entries
                .sortedBy { it.value.lastUsed }
                .take(drop)
                .forEach { (k, v) -> parsedFiles.remove(k, v) }
        }
    }

    private fun parse(line: String): JsonObject? = line.takeIf { it.isNotBlank() }?.let { runCatching { lenientJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    private fun rootsKey(roots: List<GitWorktree>): String =
        roots.joinToString("|") { it.canonicalPath }

    private fun matchRoot(directory: String, roots: List<GitWorktree>): GitWorktree? =
        roots.filter { related(directory, it.canonicalPath) }.maxByOrNull { it.canonicalPath.length }

    private fun related(directory: String, root: String): Boolean {
        val path = directory.removePrefix("file://").trimEnd('/')
        return path.isNotEmpty() && (path == root || path.startsWith("${root.trimEnd('/')}/"))
    }

    private fun instant(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private fun String.relativeTo(root: String): String = removePrefix("$root/")

    private fun String.oneLine(): String = lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() }.orEmpty().take(140)

    private fun String.toolLabel(): String = if (startsWith("mcp__")) removePrefix("mcp__").split("__", limit = 2).joinToString(" · ") else this

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

    private fun JsonObject.nested(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
