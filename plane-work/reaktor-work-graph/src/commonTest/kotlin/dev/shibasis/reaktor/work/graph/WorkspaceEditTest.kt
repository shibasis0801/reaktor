@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceEditTest {
    @Test fun concurrentEditsRetryWithoutInterleavingAndPublishOnceEach() = runTest {
        val database = WorkspaceTestDatabase()
        val first = WorkspaceGraph.open(database)
        val second = WorkspaceGraph.open(database)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var attempts = 0
        database.beforeCompareAndSet = {
            if (++attempts == 1) {
                entered.complete(Unit)
                resume.await()
            }
        }

        val losing = async {
            first.editInTransaction { _ ->
                val winner = snapshot.all<Scope>().any { it.second.name == "winner:first" }
                add(Scope("loser:first", ROOT))
                add(Scope(if (winner) "loser:saw-winner" else "loser:stale", ROOT))
            }
        }
        entered.await()
        val observer = async { second.changes.first { it.revision > 0 } }
        second.editInTransaction { _ ->
            add(Scope("winner:first", ROOT))
            add(Scope("winner:second", ROOT))
        }
        val winning = observer.await()
        assertEquals(1L, winning.revision)
        assertEquals(listOf("winner:first", "winner:second"), winning.all<Scope>().map { it.second.name }.filter { it != "root" }.toList())
        resume.complete(Unit)
        assertEquals(Scope("loser:saw-winner", ROOT), first.snapshotAfter(losing.await()))
        assertEquals(3, attempts)

        val reopened = WorkspaceGraph.open(database).snapshot()
        assertEquals(2L, reopened.revision)
        assertEquals(listOf("winner:first", "winner:second", "loser:first", "loser:saw-winner"),
            reopened.all<Scope>().map { it.second.name }.filter { it != "root" }.toList())
        assertEquals(listOf(1L, 1L, 2L, 2L), reopened.transitions().mapNotNull(Transition::publication).toList())
        assertEquals(setOf(DatabaseJournal.key(1), DatabaseJournal.key(2)), database.keys("work-graph/workspace/frames"))
        assertEquals(first.snapshot().digest(), reopened.digest())
    }

    private fun WorkspaceGraph.snapshotAfter(id: WorkId): Element? = snapshot()[id]

    @Test fun aSingleWorkspaceEditWritesOnePublicationFrame() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val before = graph.snapshot()
        graph.editInTransaction { _ ->
            val parent = add(Scope("parent", ROOT))
            add(Scope("child", parent))
        }
        val published = graph.changes.value
        assertEquals(1L, published.revision)
        assertEquals(2L, published.sequence)
        assertEquals(listOf(1L, 1L), published.transitions().filter { it.revision > before.sequence }.map(Transition::publication).toList())
        assertEquals(setOf(DatabaseJournal.key(1)), database.keys("work-graph/workspace/frames"))
        assertEquals(published.digest(), WorkspaceGraph.open(database).snapshot().digest())
    }

    @Test fun retirementAndAnIndependentWriteShareOnePublicationAndArchiveFrame() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val retired = graph.editInTransaction { _ -> add(Proposition("unused", ROOT, query = QueryExpr.Const(Truth.UNKNOWN))) }
        val live = graph.editInTransaction { _ ->
            retire(setOf(retired))
            add(Scope("kept", ROOT))
        }
        assertEquals(2L, graph.snapshot().revision)
        assertNull(graph.snapshot()[retired])
        assertEquals(Scope("kept", ROOT), graph.snapshot()[live])
        assertEquals(setOf(DatabaseJournal.key(1), DatabaseJournal.key(2)), database.keys("work-graph/workspace/frames"))
        graph.checkpoint()
        assertEquals(setOf(DatabaseJournal.key(1), DatabaseJournal.key(2)), database.keys("work-graph/workspace/frame-archive"))
        val first = graph.archived(after = 1, limit = 1).single()
        val last = graph.archived(after = first.revision, limit = 1).single()
        assertEquals(listOf(retired), first.retired)
        assertTrue(first.writes.isEmpty())
        assertEquals(listOf(live), last.writes.map(Write::id))
        assertEquals(listOf(2L, 2L), listOf(first, last).map { it.transition.publication })
        assertEquals(graph.snapshot().digest(), WorkspaceGraph.open(database).snapshot().digest())
    }

    @Test fun anIgnoredLateRefusalLeavesNoFrameOrPublishedChange() = runTest {
        val database = WorkspaceTestDatabase()
        val workspace = WorkspaceGraph.open(database)
        val base = workspace.snapshot()
        assertFailsWith<Refusal> {
            workspace.edit { graph ->
                graph.engine.add(Scope("unpublished", ROOT), 1).second.requireAdmitted()
                val refusal = graph.engine.write(WorkId(500), 1) { it }
                assertIs<Outcome.Refused>(refusal)
            }
        }
        assertEquals(base.digest(), workspace.snapshot().digest())
        assertEquals(base.digest(), WorkspaceGraph.open(database).snapshot().digest())
        assertTrue(database.keys("work-graph/workspace/frames").isEmpty())
    }

    @Test fun aSavepointRollsBackTheAbandonedBranchAndItsRefusal() = runTest {
        val database = WorkspaceTestDatabase()
        val workspace = WorkspaceGraph.open(database)
        val kept = workspace.editInTransaction { graph ->
            orElse({
                add(Scope("discarded", ROOT))
                graph.engine.write(WorkId(500), 1) { it }.requireAdmitted()
                error("unreachable")
            }, { add(Scope("kept", ROOT)) })
        }
        val at = workspace.snapshot()
        assertEquals(1L, at.revision)
        assertEquals(Scope("kept", ROOT), at[kept])
        assertEquals(listOf("root", "kept"), at.all<Scope>().map { it.second.name }.toList())
        assertEquals(1, database.keys("work-graph/workspace/frames").size)
    }

    @Serializable
    private data class OldFrame(val entries: List<JournalEntry>)

    @Test fun aLegacyFrameAndItsCheckpointKeepVerbOrderAfterUpgrade() = runTest {
        val database = WorkspaceTestDatabase()
        val journal = MemoryJournal()
        val legacy = WorkGraph(Store(journal = journal))
        val (root, made) = legacy.engine.add(Scope("legacy", ROOT), 1)
        made.requireAdmitted()
        legacy.engine.add(Scope("old-child", root), 1).second.requireAdmitted()
        database.put("work-graph/workspace/frames", DatabaseJournal.key(1), OldFrame(journal.entries()), OldFrame.serializer())
        val workspace = WorkspaceGraph.open(database, checkpointEvery = 1)
        assertEquals(legacy.store.snapshot().digest(), workspace.snapshot().digest())
        val child = workspace.editInTransaction { _ ->
            val parent = add(Scope("new-parent", root))
            assertNotNull(read(parent))
            add(Scope("new-child", parent))
        }
        val reopened = WorkspaceGraph.open(database)
        assertEquals(3L, reopened.snapshot().revision)
        assertEquals(4L, reopened.snapshot().sequence)
        assertEquals(4L, reopened.snapshot().createdAt(child))
        assertEquals(Store.ENGINE, reopened.snapshot().creator(child))
        assertNull(reopened.snapshot().transition(2)?.publication)
        assertEquals(workspace.snapshot().digest(), reopened.snapshot().digest())
        assertEquals(setOf(DatabaseJournal.key(1), DatabaseJournal.key(3)), database.keys("work-graph/workspace/frames"))
    }
}
