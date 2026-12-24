package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.measureTime

@OptIn(InternalWorkGraphApi::class)
class WorkspaceImportParityTest {
    @Test fun copiedWorkspacesReadAndReopenWithIdenticalWireRecords() {
        val scratch = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve(".scratch/legacy-agents") }.firstOrNull(Files::isDirectory) ?: return
        verify(scratch)
    }

    private fun verify(scratch: Path) {
        val stores = Files.list(scratch).use { it.filter(Files::isDirectory).sorted().toList() }
        require(stores.isNotEmpty()) { "No copied workspace stores found" }
        val differences = sortedMapOf<String, Int>()
        var replayedWrites = 0
        var planCount = 0
        var graphCount = 0
        var taskCount = 0
        var itemCount = 0
        var largest = 0
        var coldMs = 0L
        var replayMs = 0L
        var checkpointMs = 0L
        for (source in stores) {
            val plans = source.resolve("plans")
            val board = source.resolve("board")
            val active = read(plans, WorkPlan.serializer()) { it.endsWith(".json") }
            val archives = read(plans.resolve("archive"), WorkPlan.serializer()) { it.endsWith(".json") }
            val expectedGraphs = read(board.resolve("graphs"), TaskGraph.serializer(), GraphFile::matches)
            val archivedGraphs = read(board.resolve("archive/graphs"), TaskGraph.serializer(), GraphFile::matches)
            val expectedTasks = read(board.resolve("tasks"), BoardTask.serializer(), TaskFile::matches)
            val archivedTasks = read(board.resolve("archive/tasks"), BoardTask.serializer(), TaskFile::matches)
            planCount += active.size
            graphCount += expectedGraphs.size + archivedGraphs.size
            taskCount += expectedTasks.size + archivedTasks.size
            val count = active.sumOf { it.items.size }
            itemCount += count
            val directory = Files.createTempDirectory(scratch.parent, "work-import-")
            try {
                lateinit var owner: WorkspaceGraphOwner
                val cold = measureTime { owner = WorkspaceGraphOwner.open(directory, plans, { 0L }, board, checkpointImport = false) }
                var revision = 0L
                owner.use {
                    val view = owner.graph.snapshot()
                    revision = view.revision
                    val rows = PlanData.documents(view).associate { it.third.metadata.thread to it.third }
                    val timeline = WorkspacePlans(plans, clock = { 0L }, workGraph = owner.graph)
                    compare("plan.list.size", active.size == timeline.list().size, differences)
                    for (plan in active) {
                        compare("plan.read", PlanRead(legacyRead(plan), emptyList()), timeline.read(plan.thread), PlanRead.serializer(), differences)
                    }
                    for (archived in archives) {
                        val imported = rows[archived.thread]?.archive
                        compare("plan.archive", archived, imported, WorkPlan.serializer(), differences)
                    }
                    timeline.close()
                    val actualGraphs = TaskGraphLedger.graphs(view).associate { it.third.graph.id to it.third }
                    WorkspaceTasks(board, { 0L }, { seat -> ResolvedTaskSeat(seat) }, workGraph = owner.graph).use { adapter ->
                        val actual = adapter.graphs()
                        compare("taskgraph.list.size", expectedGraphs.size == actual.size, differences)
                        for (graph in expectedGraphs) {
                            val projected = adapter.view(graph.id)
                            val expected = expectedTasks.filter { it.graph?.id == graph.id }.sortedBy { it.number }
                            compare("taskgraph.read.members.size", expected.size == projected.tasks.size, differences)
                            expected.zip(projected.tasks).forEach { (task, read) ->
                                compare("taskgraph.read.members", task, read, BoardTask.serializer(), differences)
                            }
                        }
                        val expected = expectedTasks.sortedByDescending { it.number }
                        val actualTasks = adapter.tasks()
                        compare("taskboard.list.size", expected.size == actualTasks.size, differences)
                        expected.zip(actualTasks).forEach { (task, read) ->
                            compare("taskboard.list", task, read, BoardTask.serializer(), differences)
                        }
                    }
                    val actualTasks = TaskGraphLedger.tasks(view).associate { it.third.metadata.id to it.third }
                    for (graph in expectedGraphs + archivedGraphs) {
                        val activeGraph = graph.id in expectedGraphs.map { it.id }
                        val folder = if (activeGraph) board.resolve("graphs") else board.resolve("archive/graphs")
                        val expectedRecords = read(folder, TaskCoordination.serializer()) { it == "${graph.id}-coordination.json" }
                            .singleOrNull() ?: TaskCoordination()
                        val record = actualGraphs[graph.id]
                        compare("taskgraph.read.graph", graph, record?.graph, TaskGraph.serializer(), differences)
                        compare("taskgraph.read.coordination", expectedRecords, record?.coordination, TaskCoordination.serializer(), differences)
                    }
                    for (task in expectedTasks + archivedTasks) {
                        compare("taskgraph.read.task", task, actualTasks[task.id]?.project(view), BoardTask.serializer(), differences)
                    }
                }
                val replay = measureTime { owner = WorkspaceGraphOwner.open(directory, plans, { 0L }, board, checkpointImport = false) }
                owner.use {
                    compare("replay.revision", owner.graph.snapshot().revision == revision, differences)
                    runBlocking { owner.graph.checkpoint() }
                }
                val checkpoint = measureTime { owner = WorkspaceGraphOwner.open(directory, plans, { 0L }, board, checkpointImport = false) }
                owner.use { compare("checkpoint.revision", owner.graph.snapshot().revision == revision, differences) }
                if (count > largest) {
                    largest = count
                    coldMs = cold.inWholeMilliseconds
                    replayMs = replay.inWholeMilliseconds
                    checkpointMs = checkpoint.inWholeMilliseconds
                }
            } finally {
                directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
            }
            for (plan in active) replayedWrites += replayHistory(plan, scratch.parent, differences)
        }
        println("historical write replay: $replayedWrites recorded add or message writes")
        println("import parity: ${stores.size} workspaces; $planCount plans; $itemCount items; $graphCount graphs; $taskCount tasks")
        println("largest import: $largest items; first open $coldMs ms; journal replay $replayMs ms; checkpoint reopen $checkpointMs ms")
        println("import field differences: $differences")
        assertTrue(differences.isEmpty(), "Field difference counts: $differences")
    }

    private fun replayHistory(plan: WorkPlan, scratch: Path, differences: MutableMap<String, Int>): Int {
        val finalChange = plan.changes.lastOrNull() ?: return 0
        if (finalChange.revision != plan.revision || finalChange.at != plan.updatedAt ||
            plan.items.any { it.lease != null } || plan.approval == PlanApproval.Approved) return 0
        var seed = plan
        val tail = mutableListOf<Pair<PlanChange, PlanPatch>>()
        for ((previous, change) in plan.changes.zipWithNext().asReversed()) {
            if (change.revision != previous.revision + 1) break
            val recovered = reverseWrite(seed, previous, change) ?: break
            seed = recovered.first
            tail += change to recovered.second
        }
        if (tail.isEmpty()) return 0
        val directory = Files.createTempDirectory(scratch, "work-write-replay-")
        try {
            val legacy = Files.createDirectory(directory.resolve("plans"))
            Files.writeString(legacy.resolve("seed.json"), ConductorJson.encodeToString(WorkPlan.serializer(), seed))
            var now = seed.updatedAt
            WorkspacePlans(legacy, clock = { now }).use { adapter ->
                for ((change, patch) in tail.asReversed()) {
                    now = change.at
                    val applied = adapter.write(plan.thread, patch, change.by)
                    compare("plan.write.refusals", applied.refused.isEmpty(), differences)
                    compare("plan.write.revision", applied.plan.revision == change.revision, differences)
                    compare("plan.write.change", change, applied.plan.changes.lastOrNull(), PlanChange.serializer(), differences)
                }
                compare("plan.write.final", legacyRead(plan), adapter.read(plan.thread).plan, WorkPlan.serializer(), differences)
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
        return tail.size
    }

    private fun reverseWrite(plan: WorkPlan, previous: PlanChange, change: PlanChange): Pair<WorkPlan, PlanPatch>? {
        var before = plan
        val ops = mutableListOf<PlanOp>()
        val message = change.summary.lastOrNull()?.takeIf { it.startsWith("Says: ") }?.removePrefix("Says: ")
        val edits = if (message == null) change.summary else change.summary.dropLast(1)
        for (summary in edits.asReversed()) {
            val item = before.items.lastOrNull() ?: return null
            if (summary != "Added ${item.id} “${item.title}”" ||
                item.revision != change.revision || item.createdAt != change.at || item.changedAt != change.at ||
                item.by?.same(change.by) != true || Regex("p[0-9]+").matches(item.id) ||
                item.status != PlanStatus.Todo || item.seat != null ||
                item.completion != null || item.workLogs.isNotEmpty() || item.relations.isNotEmpty() ||
                (before.order.isNotEmpty() && before.order.last() != item.id) ||
                before.items.any { it.parent == item.id || it.replacement == item.id || item.id in it.after ||
                    it.relations.any { relation -> relation.to == item.id } } ||
                before.seats.any { item.id in it.items }) return null
            before = before.copy(items = before.items.dropLast(1), order = before.order - item.id)
            ops += PlanOp.Add(item.title, key = item.id, detail = item.detail, parent = item.parent, after = item.after,
                refs = item.refs, previews = item.previews, at = item.at, kind = item.kind, priority = item.priority,
                reason = item.reason, replacement = item.replacement, effort = item.effort,
                startDate = item.startDate, dueDate = item.dueDate)
        }
        if (ops.isEmpty() && message == null) return null
        return before.copy(revision = previous.revision, updatedAt = previous.at, changes = plan.changes.dropLast(1)) to
            PlanPatch(ops = ops.asReversed(), base = previous.revision, requestId = change.requestId, message = message)
    }

    private fun legacyRead(plan: WorkPlan) = plan.copy(items = plan.items.map { item ->
        val lease = item.lease ?: return@map item
        val end = lease.expiresAt
        val logs = item.workLogs.toMutableList()
        lease.by.session?.let { session ->
            logs.removeAll { it.session == session && it.startedAt == lease.takenAt }
            if (end > lease.takenAt) logs += PlanWorkLog(session, lease.takenAt, end)
        }
        item.copy(lease = lease.copy(expiresAt = end), workLogs = logs.sortedBy { it.startedAt }.takeLast(32))
    })

    private fun compare(path: String, matches: Boolean, out: MutableMap<String, Int>) {
        if (!matches) out[path] = (out[path] ?: 0) + 1
    }

    private fun <T : Any> compare(path: String, expected: T, actual: T?, serializer: KSerializer<T>, out: MutableMap<String, Int>) {
        compare(path, ConductorJson.encodeToJsonElement(serializer, expected), actual?.let { ConductorJson.encodeToJsonElement(serializer, it) }, out)
    }

    private fun compare(path: String, expected: JsonElement?, actual: JsonElement?, out: MutableMap<String, Int>) {
        when {
            expected == actual -> Unit
            expected is JsonObject && actual is JsonObject ->
                (expected.keys + actual.keys).forEach { key ->
                    val field = if (path.substringAfterLast('.') in KeyedFields) "*" else key
                    compare("$path.$field", expected[key], actual[key], out)
                }
            expected is JsonArray && actual is JsonArray -> {
                compare("$path.size", expected.size == actual.size, out)
                expected.zip(actual).forEach { (left, right) -> compare("$path[]", left, right, out) }
            }
            else -> compare(path, false, out)
        }
    }

    private fun <T> read(directory: Path, serializer: KSerializer<T>, matches: (String) -> Boolean): List<T> {
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { files ->
            files.filter { matches(it.fileName.toString()) }.sorted().map { file ->
                ConductorJson.decodeFromString(serializer, Files.readString(file))
            }.toList()
        }
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) = WorkspaceImportParityTest().verify(Path.of(args.single()))
        private val KeyedFields = setOf("choices", "inputs", "workAttempts")
        private val GraphFile = Regex("""G[0-9]+\.json""")
        private val TaskFile = Regex("""T[0-9]+\.json""")
    }
}
