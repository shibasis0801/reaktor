package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.TaskCoordination
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardLedger
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import dev.shibasis.reaktor.work.graph.DatabaseJournal
import dev.shibasis.reaktor.work.graph.Snapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

/** Synchronous compatibility API for existing command-line exporters. */
@Suppress("RedundantPackagePrefix")
object WorkspaceLegacyExport {
    data class Receipt(val directory: Path, val revision: Long, val previous: Path?)

    fun write(state: Path, workspace: Path, replace: Boolean = false): Receipt {
        require(Files.isDirectory(state, NOFOLLOW_LINKS)) { "No saved state for this workspace" }
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        try {
            return FileChannel.open(state.resolve("owner.lock"), setOf(CREATE, WRITE, NOFOLLOW_LINKS), permissions).use {
                    channel
                ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                requireNotNull(lock) { "Stop the workspace kernel before exporting legacy files" }.use {
                    val binding = state.resolve("workspace-root")
                    require(
                        Files.isRegularFile(binding, NOFOLLOW_LINKS) &&
                            Files.readString(binding) == workspace.toString()
                    ) {
                        "The saved state belongs to a different workspace or has no workspace binding"
                    }
                    val at = readJournal(state.resolve("workgraph"))
                    val staging = Files.createTempDirectory(
                        state, "legacy-export-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                    )
                    try {
                        writeRecords(staging, at)
                    } catch (failure: Exception) {
                        throw IllegalArgumentException("Could not stage the legacy files in $staging (${failure.javaClass.simpleName})")
                    }
                    val previous = if (replace) replaceLegacyFolders(state, staging) else null
                    Receipt(staging, at.revision, previous)
                }
            }
        } catch (failure: IOException) {
            throw IllegalArgumentException("Could not access the workspace export files (${failure.javaClass.simpleName})")
        }
    }

    @Suppress("ForbiddenCoroutineApi")
    private fun readJournal(directory: Path): Snapshot {
        val file = directory.resolve("workspace.db")
        require(Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            "This workspace has no durable work graph"
        }
        require(!Files.exists(directory.resolve("workspace.db.unreadable"), NOFOLLOW_LINKS)) {
            "The workspace work graph needs database recovery"
        }
        for (name in listOf("workspace.db-wal", "workspace.db-shm")) {
            val sidecar = directory.resolve(name)
            require(!Files.exists(sidecar, NOFOLLOW_LINKS) || Files.isRegularFile(sidecar, NOFOLLOW_LINKS)) {
                "The workspace database sidecars must be local files"
            }
        }
        val at = try {
            val driver = createCachingSqliteDriver("jdbc:sqlite:${file.toUri().toASCIIString()}?mode=ro")
            try {
                runBlocking {
                    val database = SqliteObjectDatabase.readOnly(driver, "workspace")
                    DatabaseJournal.Transactions(database, "workspace").restore().snapshot
                }
            } finally {
                driver.close()
            }
        } catch (failure: Exception) {
            throw IllegalArgumentException("Could not read the committed workspace journal (${failure.javaClass.simpleName})")
        }
        require(PlanData.root(at) != null && TaskGraphLedger.root(at) != null) {
            "This work graph does not contain initialized plans and task graphs"
        }
        return at
    }

    private fun writeRecords(folder: Path, at: Snapshot) {
        val plans = folder.resolve("plans")
        val board = folder.resolve("board")
        for (relative in listOf(
            "plans", "plans/archive", "board", "board/graphs", "board/tasks",
            "board/archive", "board/archive/graphs", "board/archive/tasks"
        )) {
            privateDirectory(folder.resolve(relative))
        }
        for ((_, _, document) in PlanData.documents(at)) {
            val thread = document.metadata.thread
            require(thread.isNotEmpty() && thread.none { it == '/' || it == '\\' || it.isISOControl() })
            val name = "${thread.replace(':', '-')}.json"
            record(plans.resolve(name), WorkPlan.serializer(), document.project(at))
            document.archive?.let { record(plans.resolve("archive/$name"), WorkPlan.serializer(), it) }
        }
        record(board.resolve("board.json"), BoardLedger.serializer(), TaskGraphLedger.board(at).second)
        for ((_, _, document) in TaskGraphLedger.graphs(at)) {
            val graph = document.graph
            require(GraphId.matches(graph.id))
            val target = board.resolve(if (document.archived) "archive/graphs" else "graphs")
            record(target.resolve("${graph.id}.json"), TaskGraph.serializer(), graph)
            record(target.resolve("${graph.id}-coordination.json"), TaskCoordination.serializer(), document.coordination)
        }
        for ((_, _, document) in TaskGraphLedger.tasks(at)) {
            val task = document.project(at)
            require(TaskId.matches(task.id))
            val target = board.resolve(if (document.archived) "archive/tasks" else "tasks")
            record(target.resolve("${task.id}.json"), BoardTask.serializer(), task)
        }
    }

    private fun <T> record(path: Path, serializer: KSerializer<T>, value: T) {
        check(!Files.exists(path, NOFOLLOW_LINKS)) { "Two records have the same legacy filename" }
        atomicWrite(path, ConductorJson.encodeToString(serializer, value))
    }

    private val GraphId = Regex("G[0-9]+")
    private val TaskId = Regex("T[0-9]+")
}

internal fun replaceLegacyFolders(
    state: Path,
    staging: Path,
    move: (Path, Path) -> Unit = { from, to -> Files.move(from, to, ATOMIC_MOVE) },
): Path {
    val names = listOf("plans", "board")
    val originals = names.filter { Files.exists(state.resolve(it), NOFOLLOW_LINKS) }
    require(originals.all { Files.isDirectory(state.resolve(it), NOFOLLOW_LINKS) }) {
        "The current plans and board must be local directories. The export is in $staging"
    }
    val previous = staging.resolve("previous")
    privateDirectory(previous)
    val saved = mutableListOf<String>()
    val installed = mutableListOf<String>()
    try {
        for (name in originals) {
            move(state.resolve(name), previous.resolve(name))
            saved.add(name)
        }
        for (name in names) {
            move(staging.resolve(name), state.resolve(name))
            installed.add(name)
        }
    } catch (_: IOException) {
        val revert = installed.asReversed().map { state.resolve(it) to staging.resolve(it) } +
            saved.asReversed().map { previous.resolve(it) to state.resolve(it) }
        var restored = true
        for ((from, to) in revert) {
            if (runCatching {
                    check(!Files.exists(to, NOFOLLOW_LINKS))
                    move(from, to)
                }.isFailure
            ) {
                restored = false
            }
        }
        val result = if (restored) "The previous directories are restored." else "Inspect the workspace and the preserved directories before restarting."
        throw IllegalArgumentException("Could not replace the legacy files. $result Export: $staging. Backup: $previous")
    }
    return previous
}
