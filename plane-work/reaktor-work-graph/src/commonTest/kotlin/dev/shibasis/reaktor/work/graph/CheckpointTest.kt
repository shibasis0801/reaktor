package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.journal.CheckpointConflict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(InternalV3Api::class)
class CheckpointTest {
    @Test
    fun checkpointChunksAreReusedAndReopeningContinuesThePersistedCadence() = runTest {
        val database = WorkspaceTestDatabase()
        val first = WorkspaceGraph.open(database, name = "chunks", clock = { 1 })
        first.editInTransaction {
            repeat(520) { row ->
                add(Subject(Kind.STATE, "row $row", Files, "Subject", null, ROOT, address = "row:$row"))
            }
        }
        first.checkpoint()
        val chunks = "work-graph/chunks/snapshot-chunks/elements"
        val heads = "work-graph/chunks/snapshot-heads"
        val baseChunks = database.keys(chunks)
        assertEquals(2, baseChunks.size)
        val firstDigest = first.snapshot().digest()
        first.scope("tail")
        val resumed = WorkspaceGraph.open(database, name = "chunks", checkpointEvery = 2, clock = { 1 })
        assertEquals(setOf(DatabaseJournal.key(1)), database.keys(heads))
        resumed.scope("checkpoint due")
        assertEquals(setOf(DatabaseJournal.key(1), DatabaseJournal.key(3)), database.keys(heads))
        val all = database.keys(chunks)
        assertEquals(3, all.size)
        assertTrue(all.containsAll(baseChunks))
        assertEquals(firstDigest, resumed.atRevision(1)?.digest())
        val latest = WorkspaceGraph.open(database, name = "chunks").snapshot()
        assertEquals(resumed.snapshot().digest(), latest.digest())
        assertEquals(520, latest.subjectsIn("row").count())
        assertEquals("row 519", latest.subjectsAt("row:519").single().second.name)
    }

    @Test
    fun aBlockedCheckpointLeavesTheWriterFreeAndReportsACasConflict() = runTest {
        val database = WorkspaceTestDatabase()
        val failures = mutableListOf<Exception>()
        val first = WorkspaceGraph.open(database, name = "race", checkpointEvery = 1, clock = {
            1
        }, checkpointFailure = failures::add)
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        database.beforeWrite = { store, key ->
            if (store.endsWith("/snapshot-head") && key == "current" && paused.complete(Unit)) resume.await()
        }
        val writing = async { first.scope("first") }
        paused.await()
        first.scope("second")
        assertEquals(2, first.snapshot().revision)
        val other = WorkspaceGraph.open(database, name = "race")
        other.checkpoint()
        resume.complete(Unit)
        writing.await()
        assertIs<CheckpointConflict>(failures.single())
        assertEquals(other.snapshot().digest(), WorkspaceGraph.open(database, name = "race").snapshot().digest())
    }

    @Test
    fun pruningObsoleteCheckpointsSweepsUnreferencedChunksAndLegacyRow() = runTest {
        val database = WorkspaceTestDatabase()
        val workspace = WorkspaceGraph.open(database, name = "gc", clock = { 1 })
        workspace.scope("legacy")
        database.put(
            "work-graph/gc/frame-checkpoints",
            "latest",
            workspace.snapshot().image(),
            SnapshotImage.serializer(),
        )
        workspace.editInTransaction {
            repeat(520) { row ->
                add(Subject(Kind.STATE, "row $row", Files, "Subject", null, ROOT, address = "gc:$row"))
            }
        }
        workspace.checkpoint()
        workspace.scope("second")
        workspace.checkpoint()
        workspace.scope("third")
        workspace.checkpoint()

        val heads = "work-graph/gc/snapshot-heads"
        val chunks = "work-graph/gc/snapshot-chunks/elements"
        assertEquals(3, database.keys(heads).size)
        val chunksBefore = database.keys(chunks).size
        assertTrue(chunksBefore >= 4)

        assertEquals(2, workspace.pruneCheckpoints(keepLatest = 1))
        assertEquals(setOf(DatabaseJournal.key(4)), database.keys(heads))
        assertEquals(2, database.keys(chunks).size)
        assertEquals(emptySet(), database.keys("work-graph/gc/frame-checkpoints").intersect(setOf("latest")))
        assertEquals(
            workspace.snapshot().digest(),
            WorkspaceGraph.open(database, name = "gc").snapshot().digest(),
        )
    }

    @Test
    fun staleWriterRefreshCatchesUpAndSyncsCheckpointedCadence() = runTest {
        val database = WorkspaceTestDatabase()
        val first = WorkspaceGraph.open(database, name = "sync", checkpointEvery = 2, clock = { 1 })
        val second = WorkspaceGraph.open(database, name = "sync", checkpointEvery = 2, clock = { 1 })
        first.scope("one")
        first.scope("two")
        val heads = "work-graph/sync/snapshot-heads"
        assertEquals(setOf(DatabaseJournal.key(2)), database.keys(heads))

        second.scope("three")
        assertEquals(3L, second.snapshot().revision)
        assertEquals(setOf(DatabaseJournal.key(2)), database.keys(heads))
        second.scope("four")
        assertEquals(setOf(DatabaseJournal.key(2), DatabaseJournal.key(4)), database.keys(heads))
    }
}
