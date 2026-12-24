package dev.shibasis.reaktor.conductor.workspace.board

import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.TaskCoordination
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardLedger
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardTaskDocument
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphDocument
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.host.DurableWakeTimer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Properties
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.time.Clock
import kotlin.time.Instant

class WorkspaceGraphOwner private constructor(
    private val driver: SqlDriver,
    val graph: WorkspaceGraph,
    private val wake: Job,
    private val checkpointScope: CoroutineScope,
) : AutoCloseable {
    override fun close() {
        wake.cancel()
        runBlocking {
            wake.join()
            graph.flushCheckpoints()
        }
        checkpointScope.cancel()
        driver.close()
    }

    companion object {
        fun openWorkspace(directory: Path, clock: () -> Long = System::currentTimeMillis): WorkspaceGraphOwner =
            open(directory.resolve("workgraph"), directory.resolve("plans"), clock, board = directory.resolve("board"))

        fun open(directory: Path, plans: Path, clock: () -> Long = System::currentTimeMillis,
            board: Path? = null, checkpointImport: Boolean = true): WorkspaceGraphOwner {
            privateDirectory(directory)
            require(!Files.exists(directory.resolve("workspace.db.unreadable"), NOFOLLOW_LINKS)) { "The workspace work graph needs database recovery" }
            val file = directory.resolve("workspace.db")
            require(!Files.isSymbolicLink(file)) { "The workspace database must be a local file" }
            val driver = createCachingSqliteDriver(
                "jdbc:sqlite:${file.toAbsolutePath()}",
                Properties().apply {
                    put("journal_mode", "WAL")
                    put("synchronous", "NORMAL")
                    put("busy_timeout", "10000")
                    put("cache_size", "-32000")
                    put("temp_store", "MEMORY")
                },
            )
            val database = SqliteObjectDatabase(driver, "workspace")
            val checkpointScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val workspace = runBlocking {
                    WorkspaceGraph.open(
                        database,
                        clock = clock,
                        checkpointScope = checkpointScope,
                        checkpointFailure = { error ->
                            logger.log(Level.WARNING, "Could not checkpoint the workspace work graph", error)
                        },
                    ).also { workspace ->
                        val revision = workspace.snapshot().revision
                        workspace.edit { graph ->
                            if (PlanData.root(graph.store.snapshot()) == null) {
                                val archived = read(plans.resolve("archive"), WorkPlan.serializer()) { it.endsWith(".json") }.associateBy { it.thread }
                                val active = read(plans, WorkPlan.serializer()) { it.endsWith(".json") }
                                PlanLedger.import(graph, active, clock(), archived)
                            }
                            val legacy = board
                            if (legacy != null && TaskGraphLedger.root(graph.store.snapshot()) == null) {
                                val graphs = listOf(legacy.resolve("graphs") to false, legacy.resolve("archive/graphs") to true)
                                    .flatMap { (folder, archived) ->
                                        read(folder, TaskGraph.serializer()) { GraphFile.matches(it) }.map { graph ->
                                            val records = folder.resolve("${graph.id}-coordination.json")
                                            require(!Files.isRegularFile(records, NOFOLLOW_LINKS) ||
                                                Files.size(records) <= TaskCoordination.Retained.toLong() * 3 * (TaskCoordination.RecordBytes + 4096) + 4096)
                                            TaskGraphDocument(graph, readOne(records, TaskCoordination.serializer()) ?: TaskCoordination(), archived)
                                        }
                                    }
                                val tasks = listOf(legacy.resolve("tasks") to false, legacy.resolve("archive/tasks") to true)
                                    .flatMap { (folder, archived) ->
                                        read(folder, BoardTask.serializer()) { TaskFile.matches(it) }.map { BoardTaskDocument(it, archived = archived) }
                                    }
                                val saved = readOne(legacy.resolve("board.json"), BoardLedger.serializer()) ?: BoardLedger()
                                val ledger = saved.copy(
                                    next = maxOf(saved.next, (tasks.maxOfOrNull { it.metadata.number } ?: 0) + 1),
                                    graphs = maxOf(saved.graphs, (graphs.maxOfOrNull { it.graph.number } ?: 0) + 1),
                                )
                                TaskGraphLedger.import(graph, ledger, graphs, tasks, clock())
                            }
                        }
                        if (checkpointImport && workspace.snapshot().revision > revision) workspace.checkpoint()
                    }
                }
                val timer = DurableWakeTimer(database, "workspace", object : Clock {
                    override fun now() = Instant.fromEpochMilliseconds(clock())
                }) { error ->
                    logger.log(Level.WARNING, "Could not wake the workspace work graph", error)
                }
                val wake = CoroutineScope(Dispatchers.IO).launch {
                    launch(start = CoroutineStart.UNDISPATCHED) { workspace.changes.collect { timer.changed() } }
                    timer.run(workspace::nextDue, { now ->
                        workspace.edit { graph ->
                            val before = graph.store.snapshot().revision
                            if (graph.nextDue(now)?.let { it <= now } == true) graph.tick(now)
                            graph.store.snapshot().revision != before
                        }
                    })
                }
                return WorkspaceGraphOwner(driver, workspace, wake, checkpointScope)
            } catch (error: Throwable) {
                checkpointScope.cancel()
                driver.close()
                throw error
            }
        }

        private val logger = Logger.getLogger(WorkspaceGraphOwner::class.java.name)
        private val GraphFile = Regex("""G[0-9]+\.json""")
        private val TaskFile = Regex("""T[0-9]+\.json""")

        private fun <T> read(directory: Path, serializer: KSerializer<T>, matches: (String) -> Boolean): List<T> {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
            return Files.list(directory).use { files ->
                files.filter { matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }.sorted().toList()
            }.mapNotNull { readOne(it, serializer) }
        }

        private fun <T> readOne(file: Path, serializer: KSerializer<T>): T? {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
            return try {
                ConductorJson.decodeFromString(serializer, Files.readString(file))
            } catch (_: IllegalArgumentException) {
                error("The workspace has a legacy record that could not be imported")
            }
        }
    }
}
