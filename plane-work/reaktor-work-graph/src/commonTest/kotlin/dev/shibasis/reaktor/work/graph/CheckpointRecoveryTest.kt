@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.journal.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CheckpointRecoveryTest {
    private val prefix = "work-graph/workspace"
    private val frames = "$prefix/frames"
    private val archive = "$prefix/frame-archive"
    private val heads = "$prefix/snapshot-heads"

    @Test
    fun everyInterruptedCutoverResumesFromTheLastDurablePrefix() = runTest {
        for (cut in listOf("elements", "snapshot-heads", "snapshot-head", "frame-archive", "stub", "archived", "delete", "retired")) {
            val database = WorkspaceTestDatabase()
            val graph = WorkspaceGraph.open(database, clock = { 1 })
            graph.scope("one")
            val first = graph.snapshot().digest()
            graph.checkpoint()
            graph.scope("two")
            val second = graph.snapshot().digest()
            database.beforeWrite = { store, key ->
                if (store.endsWith("/$cut") || store.endsWith("/frame-checkpoints") && key == cut) error(cut)
                if (store == frames && cut == "stub") error(cut)
            }
            database.beforeDelete = { store, _ -> if (store == frames && cut == "delete") error(cut) }
            assertEquals(cut, assertFailsWith<IllegalStateException> { graph.checkpoint() }.message)
            database.beforeWrite = { _, _ -> }
            database.beforeDelete = { _, _ -> }
            val resumed = WorkspaceGraph.open(database)
            assertEquals(second, resumed.snapshot().digest(), cut)
            if (cut in setOf("frame-archive", "stub", "archived", "delete", "retired")) {
                assertEquals(listOf(1L, 2L), resumed.archived().map { it.revision }, cut)
            }
            resumed.checkpoint()
            assertEquals(setOf(DatabaseJournal.key(2)), database.keys(frames), cut)
            assertEquals(listOf(1L, 2L), resumed.archived().map { it.revision }, cut)
            assertEquals(1, resumed.pruneCheckpoints(1))
            assertEquals(first, resumed.atRevision(1)?.digest(), cut)
            assertEquals(second, WorkspaceGraph.open(database).snapshot().digest(), cut)
        }
    }

    @Test
    fun sweepResumesEvenWhenTheObsoleteManifestWasAlreadyDeleted() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        repeat(3) {
            graph.scope("generation $it")
            graph.checkpoint()
        }
        database.beforeDelete = { store, _ -> if (store.contains("/snapshot-chunks/")) error("interrupted") }
        assertFailsWith<IllegalStateException> { graph.pruneCheckpoints(2) }
        assertEquals(2, database.keys(heads).size)
        database.beforeDelete = { _, _ -> }
        val reopened = WorkspaceGraph.open(database)
        assertEquals(graph.snapshot().digest(), reopened.snapshot().digest())
        assertTrue(database.keys("$prefix/snapshot-retiring").isEmpty())
        assertEquals(2, database.keys("$prefix/snapshot-chunks/elements").size)
        assertEquals(1L, reopened.atRevision(1)?.revision)
    }

    @Test
    fun aPausedArchiverCannotRestoreARetiredStub() = runTest {
        val database = WorkspaceTestDatabase()
        val slow = WorkspaceGraph.open(database)
        val winner = WorkspaceGraph.open(database, checkpointEvery = 1)
        slow.scope("first")
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        database.beforeWrite = { store, _ ->
            if (store == frames && entered.complete(Unit)) resume.await()
        }
        val delayed = async { slow.checkpoint() }
        entered.await()
        winner.checkpoint()
        winner.scope("second")
        assertEquals(setOf(DatabaseJournal.key(2)), database.keys(frames))
        resume.complete(Unit)
        delayed.await()
        assertEquals(setOf(DatabaseJournal.key(2)), database.keys(frames))
        assertEquals(slow.snapshot().digest(), winner.atRevision(1)?.digest())
    }

    @Test
    fun aWriterSuspendedBeforeCasCannotRecreateARetiredPublication() = runTest {
        val database = WorkspaceTestDatabase()
        val slow = WorkspaceGraph.open(database)
        val winner = WorkspaceGraph.open(database, checkpointEvery = 1)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        database.beforeWrite = { store, _ ->
            if (store == frames && entered.complete(Unit)) resume.await()
        }
        val delayed = async { slow.scope("delayed") }
        entered.await()
        winner.scope("first")
        winner.scope("second")
        assertEquals(setOf(DatabaseJournal.key(2)), database.keys(frames))
        resume.complete(Unit)
        delayed.await()
        assertEquals(3L, slow.snapshot().revision)
        assertEquals(setOf(DatabaseJournal.key(2), DatabaseJournal.key(3)), database.keys(frames))
        assertEquals(slow.snapshot().digest(), WorkspaceGraph.open(database).snapshot().digest())
    }

    @Test
    fun onlyDirtyPagesAreWrittenAndTheArchiveIsVerifiedBeforeHistoryIsReturned() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database, clock = { 1 })
        graph.editInTransaction { repeat(530) { add(Scope("row $it", ROOT)) } }
        graph.checkpoint()
        var writes = 0
        database.beforeWrite = { store, _ -> if (store.endsWith("/snapshot-chunks/elements")) writes++ }
        graph.scope("tail")
        graph.checkpoint()
        assertEquals(1, writes)
        assertEquals(2, database.keys(heads).size)
        val key = DatabaseJournal.key(1)
        val stored = assertNotNull(database.get(archive, key, Frame::class, Frame.serializer())).value
        val compressed = assertNotNull(stored.compressed)
        assertTrue(compressed.deflate.length < compressed.size)
        database.put(archive, key, stored.copy(compressed = compressed.copy(digest = "bad")), Frame.serializer())
        assertFailsWith<IllegalStateException> { graph.archived() }
        graph.pruneCheckpoints(1)
        assertFailsWith<IllegalStateException> { graph.atRevision(1) }
        assertEquals(graph.snapshot().digest(), WorkspaceGraph.open(database).snapshot().digest())
    }
}
