package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceLegacyExport
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.board.replaceLegacyFolders
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardLedger
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.KSerializer
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceLegacyExportTest {
    private val person = BoardActor(BoardActorKind.Person, "Owner")
    private val thread = "claude:export"
    private val planName = "claude-export.json"

    @Test fun aCopiedLegacyStoreExportsTheCommittedPlansBoardAndArchives() = fixture { root, state ->
        val saved = Files.createDirectory(root.resolve("original"))
        val seed = WorkPlan(thread, "Plan", items = listOf(PlanItem("seed", "Seed")), createdBy = person, createdAt = 1, updatedAt = 1)
        val prior = seed.copy(items = listOf(PlanItem("earlier", "Earlier", status = PlanStatus.Done)))
        val graph = TaskGraph("G1", "Work", createdBy = person, createdAt = 1, updatedAt = 1)
        val archivedGraph = graph.copy(id = "G0000000002", status = TaskGraphStatus.Finished)
        val task = BoardTask("T1", "Work", createdBy = person, createdAt = 1, updatedAt = 1, stageChangedAt = 1, graph = TaskPlan("G1"))
        val archivedTask = task.copy(id = "T0000000002", graph = TaskPlan(archivedGraph.id, state = TaskState.Succeeded))
        val archivedCoordination = TaskCoordination(next = 3, messages = listOf(
            AgentMessage(archivedGraph.id, AgentRecipient(task = archivedTask.id), AgentMessageKind.Finding, "Previous evidence", id = "M1"),
        ))
        write(saved.resolve("plans/$planName"), WorkPlan.serializer(), seed)
        write(saved.resolve("plans/archive/$planName"), WorkPlan.serializer(), prior)
        write(saved.resolve("board/board.json"), BoardLedger.serializer(), BoardLedger(7, next = 12, graphs = 22))
        write(saved.resolve("board/graphs/G1.json"), TaskGraph.serializer(), graph)
        write(saved.resolve("board/tasks/T1.json"), BoardTask.serializer(), task)
        write(saved.resolve("board/archive/graphs/${archivedGraph.id}.json"), TaskGraph.serializer(), archivedGraph)
        write(saved.resolve("board/archive/graphs/${archivedGraph.id}-coordination.json"), TaskCoordination.serializer(), archivedCoordination)
        write(saved.resolve("board/archive/tasks/${archivedTask.id}.json"), BoardTask.serializer(), archivedTask)
        assertTrue(saved.toFile().copyRecursively(state.toFile(), overwrite = true))

        lateinit var expectedPlan: WorkPlan
        lateinit var expectedArchive: WorkPlan
        lateinit var expectedGraph: TaskGraphView
        lateinit var expectedLedger: BoardLedger
        lateinit var expectedCoordination: TaskCoordination
        lateinit var standalone: BoardTask
        var revision = 0L
        WorkspaceGraphOwner.openWorkspace(state) { 10L }.use { owner ->
            WorkspacePlans(state.resolve("plans"), clock = { 10L }, workGraph = owner.graph).use { plans ->
                assertEquals(seed, plans.read(thread).plan)
                val written = plans.write(thread, PlanPatch(ops = listOf(
                    PlanOp.Add("Later", key = "later", after = listOf("seed")),
                    PlanOp.Add("Closed", key = "closed"),
                )), person)
                assertTrue(written.refused.isEmpty())
                assertTrue(plans.write(thread, PlanPatch(ops = listOf(PlanOp.Status("closed", PlanStatus.Done))), person).refused.isEmpty())
                assertEquals(listOf("closed"), plans.archive(thread, person))
                expectedPlan = plans.read(thread).plan
            }
            WorkspaceTasks(state.resolve("board"), { 10L }, { seat -> ResolvedTaskSeat(seat) }, workGraph = owner.graph).use { board ->
                assertEquals(task, board.view(graph.id).tasks.single())
                board.start(graph.id, person)
                board.advance(graph.id, task.id) { value, plan ->
                    value.copy(graph = plan.copy(state = TaskState.Succeeded, outcome = TaskOutcome("New evidence")))
                }
                board.appendMessage(AgentMessage(graph.id, AgentRecipient(task = task.id), AgentMessageKind.Finding, "Current evidence"), person)
                standalone = board.create(BoardDraft("Independent task"), person)
                expectedGraph = board.view(graph.id)
                expectedCoordination = board.coordination(graph.id)
            }
            val at = owner.graph.snapshot()
            expectedArchive = requireNotNull(PlanData.document(at, thread)?.third?.archive)
            expectedLedger = TaskGraphLedger.board(at).second
            revision = at.revision
        }

        val database = state.resolve("workgraph/workspace.db")
        val before = Files.readAllBytes(database)
        val exported = WorkspaceLegacyExport.write(state, root)
        assertEquals(revision, exported.revision)
        assertNull(exported.previous)
        assertNotEquals(exported.directory, WorkspaceLegacyExport.write(state, root).directory)
        assertOldBytes(saved, state)
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(exported.directory))
        val plans = exported.directory.resolve("plans")
        val board = exported.directory.resolve("board")
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(plans.resolve(planName)))
        assertEquals(expectedPlan, read(plans.resolve(planName), WorkPlan.serializer()))
        assertEquals(expectedArchive, read(plans.resolve("archive/$planName"), WorkPlan.serializer()))
        assertEquals(listOf("earlier", "closed"), expectedArchive.items.map { it.id })
        assertEquals(expectedGraph.graph, read(board.resolve("graphs/G1.json"), TaskGraph.serializer()))
        assertEquals(expectedGraph.tasks.single(), read(board.resolve("tasks/T1.json"), BoardTask.serializer()))
        assertEquals(TaskState.Succeeded, expectedGraph.tasks.single().graph?.state)
        assertEquals(expectedCoordination, read(board.resolve("graphs/G1-coordination.json"), TaskCoordination.serializer()))
        assertEquals(archivedGraph, read(board.resolve("archive/graphs/${archivedGraph.id}.json"), TaskGraph.serializer()))
        assertEquals(archivedTask, read(board.resolve("archive/tasks/${archivedTask.id}.json"), BoardTask.serializer()))
        assertEquals(archivedCoordination, read(board.resolve("archive/graphs/${archivedGraph.id}-coordination.json"), TaskCoordination.serializer()))
        assertEquals(standalone, read(board.resolve("tasks/T12.json"), BoardTask.serializer()))
        assertEquals(expectedLedger, read(board.resolve("board.json"), BoardLedger.serializer()))
        WorkspaceGraphOwner.openWorkspace(exported.directory) { 10L }.use { owner ->
            WorkspacePlans(plans, clock = { 10L }, workGraph = owner.graph).use { assertEquals(expectedPlan, it.read(thread).plan) }
            WorkspaceTasks(board, { 10L }, { seat -> ResolvedTaskSeat(seat) }, workGraph = owner.graph).use { assertEquals(expectedGraph, it.view(graph.id)) }
        }

        val replaced = WorkspaceLegacyExport.write(state, root, replace = true)
        assertEquals(revision, replaced.revision)
        assertOldBytes(saved, requireNotNull(replaced.previous))
        assertOldBytes(plans, state.resolve("plans"))
        assertOldBytes(board, state.resolve("board"))
        assertContentEquals(before, Files.readAllBytes(database))
    }

    @Test fun aFailedSecondInstallRestoresBothOriginalDirectories() = fixture { _, state ->
        val staging = Files.createDirectory(state.resolve("staging"))
        for (name in listOf("plans", "board")) {
            Files.writeString(Files.createDirectory(state.resolve(name)).resolve("record"), "original")
            Files.writeString(Files.createDirectory(staging.resolve(name)).resolve("record"), "export")
        }
        val refusal = assertFailsWith<IllegalArgumentException> {
            replaceLegacyFolders(state, staging) { from, to ->
                if (from == staging.resolve("board")) throw IOException("Fixture install failure")
                Files.move(from, to, ATOMIC_MOVE)
            }
        }
        assertContains(refusal.message.orEmpty(), "The previous directories are restored.")
        for (name in listOf("plans", "board")) {
            assertEquals("original", Files.readString(state.resolve("$name/record")))
            assertEquals("export", Files.readString(staging.resolve("$name/record")))
        }
    }

    @Test fun exportRefusesLiveOwnersAndUnboundOrUninitializedStores() = fixture { root, state ->
        FileChannel.open(state.resolve("owner.lock"), CREATE_NEW, WRITE).use { channel ->
            channel.lock().use {
                val refusal = assertFailsWith<IllegalArgumentException> { WorkspaceLegacyExport.write(state, root, replace = true) }
                assertContains(refusal.message.orEmpty(), "Stop the workspace kernel")
            }
        }
        val mismatched = assertFailsWith<IllegalArgumentException> { WorkspaceLegacyExport.write(state, state) }
        assertContains(mismatched.message.orEmpty(), "workspace binding")
        val absent = assertFailsWith<IllegalArgumentException> { WorkspaceLegacyExport.write(state, root) }
        assertContains(absent.message.orEmpty(), "no durable work graph")
        assertFalse(Files.exists(state.resolve("workgraph")))
        WorkspaceGraphOwner.open(state.resolve("workgraph"), state.resolve("plans")).close()
        val incomplete = assertFailsWith<IllegalArgumentException> { WorkspaceLegacyExport.write(state, root) }
        assertContains(incomplete.message.orEmpty(), "initialized plans and task graphs")
        assertTrue(Files.list(state).use { files -> files.noneMatch { it.fileName.toString().startsWith("legacy-export-") } })
    }

    @Test fun replaceRefusesSymlinkedLegacyDirectoriesBeforeMovingEitherOne() = fixture { root, state ->
        WorkspaceGraphOwner.openWorkspace(state).close()
        val target = Files.createDirectory(root.resolve("outside"))
        Files.writeString(target.resolve("record"), "untouched")
        Files.createSymbolicLink(state.resolve("board"), target)
        Files.writeString(Files.createDirectory(state.resolve("plans")).resolve("original"), "kept")
        val refusal = assertFailsWith<IllegalArgumentException> { WorkspaceLegacyExport.write(state, root, replace = true) }
        assertContains(refusal.message.orEmpty(), "must be local directories")
        assertEquals("kept", Files.readString(state.resolve("plans/original")))
        assertEquals("untouched", Files.readString(target.resolve("record")))
        assertTrue(Files.isSymbolicLink(state.resolve("board")))
    }

    private fun <T> write(path: Path, codec: KSerializer<T>, value: T) {
        Files.createDirectories(path.parent)
        Files.writeString(path, ConductorJson.encodeToString(codec, value))
    }

    private fun <T> read(path: Path, codec: KSerializer<T>): T = ConductorJson.decodeFromString(codec, Files.readString(path))

    private fun assertOldBytes(original: Path, target: Path) {
        Files.walk(original).use { paths ->
            paths.filter(Files::isRegularFile).forEach { path ->
                assertContentEquals(Files.readAllBytes(path), Files.readAllBytes(target.resolve(original.relativize(path))))
            }
        }
    }

    private fun fixture(run: (Path, Path) -> Unit) {
        val root = Files.createTempDirectory("legacy-export").toRealPath()
        try {
            val state = Files.createDirectory(root.resolve("state"))
            Files.writeString(state.resolve("workspace-root"), root.toString())
            run(root, state)
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }
}
