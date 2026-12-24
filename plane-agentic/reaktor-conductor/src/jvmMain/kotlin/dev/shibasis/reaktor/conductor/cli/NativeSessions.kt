package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

enum class SessionApp(val prefix: String, val runtime: RuntimeKind) {
    Claude("claude", RuntimeKind.ClaudeCode),
    Codex("codex", RuntimeKind.Codex),
    Antigravity("agy", RuntimeKind.Gemini),
}

data class NativeAddress(val app: SessionApp, val id: String) {
    init { require(Id.matches(id) && id != "." && id != "..") { "Invalid native session id" } }

    override fun toString() = "${app.prefix}:$id"

    companion object {
        private val Id = Regex("[a-zA-Z0-9._-]{1,200}")

        fun parse(value: String): NativeAddress? {
            val app = SessionApp.entries.firstOrNull { value.startsWith(it.prefix + ":") } ?: return null
            return NativeAddress(app, value.substringAfter(':'))
        }
    }
}

@Serializable
data class NativeSession(
    val address: String,
    val app: String,
    val title: String,
    val folder: String? = null,
    val state: String,
    val lastActivity: String,
    val model: String? = null,
    val duplicateAddress: Boolean = false,
    val queuedMessages: Int? = null,
)

data class CodexThreadStatus(
    val busy: Boolean,
    val queueDepth: Int? = null,
)

@Serializable
data class NativeReply(val at: String? = null, val text: String)

@Serializable
data class NativeReplies(val session: String, val replies: List<NativeReply>, val partial: Boolean)

class NativeSessions(
    private val home: File = File(System.getProperty("user.home")),
    private val app: AntigravityApp = AntigravityApp(home),
    private val processes: HarnessProcesses = HarnessProcesses.System,
    private val inbox: File = System.getenv("REAKTOR_INBOX")?.takeIf(String::isNotBlank)?.let(::File) ?: home.resolve(".reaktor/inbox"),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val codex = CodexThreads(home)

    suspend fun list(provider: SessionApp?, folder: File?, hours: Int): List<NativeSession> = withContext(Dispatchers.IO) {
        require(hours in 1..336) { "Choose 1 to 336 hours" }
        val end = now()
        val since = end - hours * 3_600_000L
        val root = folder?.canonicalFile?.toPath()
        val sessions = if (processes === HarnessProcesses.System) {
            cachedScan(provider, hours, since, end)
        } else {
            scanSessions(provider, since, end)
        }
        val visible = sessions.filter { session ->
            root == null || session.folder?.let {
                runCatching { File(it).canonicalFile.toPath().startsWith(root) }.getOrDefault(false)
            } == true
        }
        distinguish(visible).take(MaxSessions)
    }

    private suspend fun cachedScan(provider: SessionApp?, hours: Int, since: Long, end: Long): List<NativeSession> {
        val key = SnapshotKey(
            homePath = runCatching { home.canonicalPath }.getOrElse { home.absolutePath },
            inboxPath = runCatching { inbox.canonicalPath }.getOrElse { inbox.absolutePath },
            provider = provider,
            hours = hours,
        )
        val nowNanos = System.nanoTime()
        synchronized(snapshotCache) {
            snapshotCache[key]?.takeIf { it.isFresh(nowNanos, end) }?.let { return it.sessions }
        }
        val existing = inFlightScans[key]
        if (existing != null && abs(end - existing.queryEnd) < SnapshotTtlMillis) {
            return existing.deferred.await()
        }
        val candidate = InFlightScan(end, CompletableDeferred())
        val winner = inFlightScans.putIfAbsent(key, candidate)
        if (winner != null) {
            if (abs(end - winner.queryEnd) < SnapshotTtlMillis) {
                return winner.deferred.await()
            }
            return scanSessions(provider, since, end)
        }
        return try {
            val result = scanSessions(provider, since, end)
            val completedNanos = System.nanoTime()
            synchronized(snapshotCache) {
                snapshotCache[key] = CachedSnapshot(completedNanos, end, result)
            }
            candidate.deferred.complete(result)
            result
        } catch (failure: Throwable) {
            candidate.deferred.completeExceptionally(failure)
            throw failure
        } finally {
            inFlightScans.remove(key, candidate)
        }
    }

    private suspend fun scanSessions(provider: SessionApp?, since: Long, end: Long): List<NativeSession> = coroutineScope {
        SessionApp.entries.filter { provider == null || it == provider }.map { vendor ->
            async {
                when (vendor) {
                    SessionApp.Claude -> HarnessSessions.nativeClaude(home, since, processes, inbox, end)
                    SessionApp.Codex -> codexSessions(since, end)
                    SessionApp.Antigravity -> antigravitySessions(since)
                }
            }
        }.awaitAll().flatten()
    }

    fun claudeKnown(id: String): Boolean =
        HarnessSessions.nativeClaudeFile(home, id) != null || HarnessSessions.nativeClaudeLive(home, processes, id)

    fun replies(address: NativeAddress, last: Int, since: String?): NativeReplies {
        require(last in 1..50) { "Choose 1 to 50 replies" }
        val after = since?.let {
            requireNotNull(runCatching { Instant.parse(it) }.getOrNull()) { "since must be an ISO-8601 instant" }.toEpochMilli()
        }
        val file = when (address.app) {
            SessionApp.Claude -> HarnessSessions.nativeClaudeFile(home, address.id)
            SessionApp.Codex -> {
                val indexed = codex.thread(address.id)?.file
                val found = HarnessSessions.nativeCodexFile(home, address.id, now())
                require(indexed == null || found == null || indexed.canonicalFile == found.canonicalFile) {
                    "Conflicting transcript owners for this address"
                }
                indexed ?: found
            }
            SessionApp.Antigravity -> app.resolveTranscript(address.id)
        }
        return HarnessSessions.nativeReplies(address, file, last, after)
    }

    fun codexStatus(id: String): CodexThreadStatus {
        val queueDepth = codex.queueDepth(id)
        val dbInProgress = codex.isTurnInProgress(id)
        if (dbInProgress != null) return CodexThreadStatus(busy = dbInProgress, queueDepth = queueDepth)
        val file = codex.thread(id)?.file ?: HarnessSessions.nativeCodexFile(home, id, now())
        if (file == null || !file.isFile) return CodexThreadStatus(busy = false, queueDepth = queueDepth)
        val open = runCatching { processes.openTranscripts() }.getOrNull()
        val session = HarnessSessions.nativeCodex(file, open, now(), id, null, null, file.lastModified())
        return CodexThreadStatus(busy = session.state == "working" || session.state == "waiting", queueDepth = queueDepth)
    }

    private fun codexSessions(since: Long, end: Long): List<NativeSession> {
        val open = processes.openTranscripts()
        val active = codex.activeThreads()
        val queued = codex.queuedCounts()
        val files = HarnessSessions.nativeCodexFiles(home, since, end)
        val used = mutableSetOf<File>()
        val fromDatabase = codex.recent(since).map { thread ->
            val file = thread.file ?: files.firstOrNull { it.name.endsWith("-${thread.id}.jsonl") }
            file?.let(used::add)
            HarnessSessions.nativeCodex(
                file = file,
                open = open,
                now = end,
                id = thread.id,
                title = thread.title,
                folder = thread.folder,
                updated = thread.updated,
                defaultModel = thread.defaultModel,
                turnInProgress = thread.id in active,
                queuedMessages = queued[thread.id],
            )
        }
        val fallback = files.asSequence().filterNot { it in used }
            .mapNotNull { HarnessSessions.nativeCodexFallback(it, open, end, active, queued) }.toList()
        return fromDatabase + fallback
    }

    private suspend fun antigravitySessions(since: Long): List<NativeSession> {
        val hub = app.hub()
        val summaries = hub?.let { runCatching { app.trajectories(it) }.getOrNull() }.orEmpty()
        val projectsById = hub?.let { runCatching { app.projects(it).groupBy { p -> p.id } }.getOrNull() }.orEmpty()
        val recent = HarnessSessions.nativeAntigravity(home, since, summaries, projectsById)
        if (hub == null) return recent
        val sorted = recent.sortedByDescending { Instant.parse(it.lastActivity) }
        val permits = Semaphore(MetadataConcurrency)
        return coroutineScope {
            sorted.mapIndexed { index, session ->
                val id = requireNotNull(NativeAddress.parse(session.address)).id
                val needsMetadata = summaries[id] != null &&
                    (session.folder == null || session.model == null || index < MetadataPriorityCount)
                if (!needsMetadata) {
                    async { session }
                } else {
                    async {
                        permits.withPermit {
                            val metadata = runCatching { app.conversationMetadata(hub, id) }.getOrNull()
                            val fields = metadata?.let { AntigravityApp.conversationFields(it) }
                            session.copy(
                                title = fields?.field("title", "summary") ?: session.title,
                                folder = fields?.let { AntigravityApp.conversationFolder(it, projectsById) } ?: session.folder,
                                model = metadata?.let { AntigravityApp.planModel(it) } ?: session.model,
                            )
                        }
                    }
                }
            }.awaitAll()
        }
    }

    companion object {
        private data class SnapshotKey(
            val homePath: String,
            val inboxPath: String,
            val provider: SessionApp?,
            val hours: Int,
        )

        private class CachedSnapshot(
            val storedAtNanos: Long,
            val queryEnd: Long,
            val sessions: List<NativeSession>,
        ) {
            fun isFresh(nowNanos: Long, end: Long): Boolean =
                nowNanos - storedAtNanos < SnapshotTtlNanos && abs(end - queryEnd) < SnapshotTtlMillis
        }

        private class InFlightScan(
            val queryEnd: Long,
            val deferred: CompletableDeferred<List<NativeSession>>,
        )

        private val snapshotCache = object : LinkedHashMap<SnapshotKey, CachedSnapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SnapshotKey, CachedSnapshot>?): Boolean =
                size > MaxCachedSnapshots
        }
        private val inFlightScans = ConcurrentHashMap<SnapshotKey, InFlightScan>()

        fun trimCache() {
            synchronized(snapshotCache) { snapshotCache.clear() }
        }

        /** Fold repeated observations of one transcript, keeping independently owned threads distinct. */
        internal fun distinguish(sessions: List<NativeSession>): List<NativeSession> {
            val unique = sessions.sortedByDescending { Instant.parse(it.lastActivity) }.distinctBy { session ->
                val folder = session.folder?.let { path ->
                    runCatching { File(path).canonicalPath }.getOrDefault(path)
                }
                session.address to folder
            }
            val counts = unique.groupingBy { it.address }.eachCount()
            return unique.map { session ->
                session.copy(duplicateAddress = counts.getValue(session.address) > 1)
            }
        }

        internal const val MaxSessions = 120
        private const val MetadataPriorityCount = 8
        private const val MetadataConcurrency = 8
        private const val MaxCachedSnapshots = 32
        private const val SnapshotTtlMillis = 3_000L
        private const val SnapshotTtlNanos = 3_000_000_000L
    }
}

internal fun JsonObject.field(vararg names: String): String? =
    names.firstNotNullOfOrNull { (get(it) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }

internal fun nativeFolder(value: String): String? = runCatching {
    (if (value.startsWith("file:")) File(URI(value)) else File(value)).takeIf(File::isAbsolute)?.path
}.getOrNull()

internal class CodexThreads(
    private val home: File,
    private val connect: (String) -> Connection = DriverManager::getConnection,
) {
    data class Thread(
        val id: String,
        val title: String?,
        val folder: String?,
        val updated: Long,
        val file: File?,
        val defaultModel: String? = null,
        val defaultEffort: String? = null,
    )

    fun thread(id: String): Thread? = read("WHERE id = ? LIMIT 1") { setString(1, id) }.singleOrNull()

    fun recent(since: Long): List<Thread> = read(
        "WHERE archived = 0 AND updated_at >= ? ORDER BY updated_at DESC LIMIT ${NativeSessions.MaxSessions}",
    ) { setLong(1, since / 1000) }

    fun activeThreads(): Set<String> = readOnlySqlite(home.resolve(".codex/thread_history_1.sqlite")) { connection ->
        connection.prepareStatement("SELECT DISTINCT thread_id FROM thread_turns WHERE status = 'inProgress'").use { st ->
            st.queryTimeout = 2
            st.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) rows.getString(1)?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
    }.orEmpty()

    fun isTurnInProgress(id: String): Boolean? = readOnlySqlite(home.resolve(".codex/thread_history_1.sqlite")) { connection ->
        val sql = "SELECT status FROM thread_turns WHERE thread_id = ? ORDER BY rowid DESC LIMIT 1"
        connection.prepareStatement(sql).use { st ->
            st.queryTimeout = 2
            st.setString(1, id)
            st.executeQuery().use { rows ->
                if (rows.next()) rows.getString(1) == "inProgress" else null
            }
        }
    }

    fun queuedCounts(): Map<String, Int> = readOnlySqlite(home.resolve(".codex/queue_1.sqlite")) { connection ->
        connection.prepareStatement("SELECT thread_id, COUNT(*) FROM queued_items GROUP BY thread_id").use { st ->
            st.queryTimeout = 2
            st.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val tid = rows.getString(1)?.takeIf(String::isNotBlank) ?: continue
                        val count = rows.getInt(2)
                        if (count > 0) put(tid, count)
                    }
                }
            }
        }
    }.orEmpty()

    fun queueDepth(id: String): Int? = readOnlySqlite(home.resolve(".codex/queue_1.sqlite")) { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM queued_items WHERE thread_id = ?").use { st ->
            st.queryTimeout = 2
            st.setString(1, id)
            st.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
        }
    }

    private fun <T> readOnlySqlite(database: File, query: (Connection) -> T): T? {
        if (!database.isFile) return null
        val url = "jdbc:sqlite:${database.toURI().toASCIIString()}?mode=ro"
        for (candidate in listOf(url, "$url&immutable=1")) {
            try {
                return connect(candidate).use(query)
            } catch (_: SQLException) {
                continue
            }
        }
        return null
    }

    private fun read(whereClause: String, bind: java.sql.PreparedStatement.() -> Unit): List<Thread> {
        val directory = home.resolve(".codex")
        val database = directory.resolve("state_5.sqlite")
        if (!database.isFile) return emptyList()
        val url = "jdbc:sqlite:${database.toURI().toASCIIString()}?mode=ro"
        for (candidate in listOf(url, "$url&immutable=1")) {
            try {
                return connect(candidate).use { connection ->
                    val columns = threadColumns(connection)
                    val modelCol = listOf("model", "default_model").firstOrNull { it in columns }
                    val effortCol = listOf("reasoning_effort", "model_reasoning_effort", "effort").firstOrNull { it in columns }
                    val select = buildString {
                        append("SELECT id,title,cwd,updated_at,rollout_path")
                        if (modelCol != null) append(",$modelCol AS thread_model")
                        if (effortCol != null) append(",$effortCol AS thread_effort")
                        append(" FROM threads ")
                        append(whereClause)
                    }
                    connection.prepareStatement(select).use { statement ->
                        statement.queryTimeout = 2
                        statement.bind()
                        statement.executeQuery().use { rows ->
                            buildList {
                                while (rows.next()) {
                                    val id = rows.getString("id")
                                    if (runCatching { NativeAddress(SessionApp.Codex, id) }.isFailure) continue
                                    val path = rows.getString("rollout_path")?.let(::File)?.canonicalFile
                                        ?.takeIf { it.extension == "jsonl" && it.toPath().startsWith(directory.canonicalFile.toPath()) && it.isFile }
                                    val model = if (modelCol != null) rows.getString("thread_model")?.takeIf(String::isNotBlank) else null
                                    val effort = if (effortCol != null) rows.getString("thread_effort")?.takeIf(String::isNotBlank) else null
                                    add(Thread(id, rows.getString("title"), rows.getString("cwd"), rows.getLong("updated_at") * 1000, path, model, effort))
                                }
                            }
                        }
                    }
                }
            } catch (_: SQLException) {
                continue
            }
        }
        return emptyList()
    }

    private fun threadColumns(connection: Connection): Set<String> = runCatching {
        connection.createStatement().use { st ->
            st.queryTimeout = 2
            st.executeQuery("PRAGMA table_info(threads)").use { rs ->
                buildSet {
                    while (rs.next()) rs.getString("name")?.let(::add)
                }
            }
        }
    }.getOrDefault(emptySet())
}
