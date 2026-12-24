package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.nio.file.Files as PathFiles

class WorkspaceGraphPersistenceTest {
    @Test fun closingAndDeletingImmediatelyLeavesNoUncaughtWakeFailures() = runTest {
        repeat(100) {
            val directory = PathFiles.createTempDirectory("workspace-wake-close")
            try {
                WorkspaceGraphOwner.openWorkspace(directory).close()
            } finally {
                assertTrue(directory.toFile().deleteTreeSafely(within = directory.parent.toFile()))
            }
        }
    }

    @Test fun anOverdueCommitmentWakesOnReopenAndItsResultPersists() = fixture { path ->
        val directory = java.nio.file.Path.of(path)
        val deadline = 60_000L
        val commitment = WorkspaceGraphOwner.openWorkspace(directory, { 0 }).use { owner ->
            val scope = owner.graph.scope("work")
            owner.graph.edit { graph ->
                val client = graph.engine.add(Actor("client", ActorRole.PERSON, scope.id), 0).admitted()
                val worker = graph.engine.add(Actor("worker", ActorRole.SERVICE, scope.id), 0).admitted()
                val clientGrant = graph.engine.grant(client, setOf(Right.WRITE), scope.id, 0).admitted()
                val workerGrant = graph.engine.grant(worker, setOf(Right.WRITE), scope.id, 0).admitted()
                val result = graph.engine.add(Proposition("delivered", scope.id, query = QueryExpr.Const(Truth.UNKNOWN)), 0).admitted()
                graph.party(client, clientGrant).agree(Terms(worker, client, result, deadline = deadline), graph.party(worker, workerGrant))
            }.also { assertEquals(deadline + 1, owner.graph.nextDue(0)) }
        }
        val revision = WorkspaceGraphOwner.openWorkspace(directory, { deadline + 1 }).use { owner ->
            val settled = withTimeout(5_000) {
                owner.graph.changes.first { (it[commitment] as Commits).state == State.VIOLATED }
            }
            assertNull(owner.graph.nextDue(deadline + 1))
            settled.revision
        }
        WorkspaceGraphOwner.openWorkspace(directory, { deadline + 1 }).use { owner ->
            assertEquals(revision, owner.graph.snapshot().revision)
            assertEquals(State.VIOLATED, (owner.graph.snapshot()[commitment] as Commits).state)
        }
    }

    @Test fun checkpointsAndTailRestoreTheSameSnapshot() = fixture { path ->
        val driver = createCachingSqliteDriver("jdbc:sqlite:$path")
        val database = SqliteObjectDatabase(driver, "work")
        try {
            val live = WorkspaceGraph.open(database, checkpointEvery = 2)
            val plans = live.scope("plans")
            val tasks = live.scope("tasks")
            assertEquals(plans, live.scope("plans"))
            val later = live.scope("approvals")
            val reopened = WorkspaceGraph.open(database)
            assertEquals(live.snapshot().digest(), reopened.snapshot().digest())
            assertEquals(tasks, reopened.scope("tasks"))
            assertNotNull(reopened.snapshot()[later.id])
        } finally {
            driver.close()
        }
    }

    @Test fun failedTransactionLeavesNeitherTheHeadNorTheJournalChanged() = fixture { path ->
        val driver = createCachingSqliteDriver("jdbc:sqlite:$path")
        val database = SqliteObjectDatabase(driver, "work")
        try {
            val live = WorkspaceGraph.open(database)
            val before = live.snapshot().digest()
            var id: WorkId? = null
            assertFailsWith<IllegalArgumentException> {
                live.edit { graph ->
                    id = graph.engine.add(Scope("unpublished", ROOT), 1).first
                    throw IllegalArgumentException("abort")
                }
            }
            assertEquals(before, live.snapshot().digest())
            val reopened = WorkspaceGraph.open(database)
            assertEquals(before, reopened.snapshot().digest())
            assertNull(reopened.snapshot()[requireNotNull(id)])
        } finally {
            driver.close()
        }
    }

    @Test fun staleWriterRetriesAfterTheWinningFrame() = fixture { path ->
        val firstDriver = createCachingSqliteDriver("jdbc:sqlite:$path")
        val secondDriver = createCachingSqliteDriver("jdbc:sqlite:$path")
        val first = SqliteObjectDatabase(firstDriver, "work")
        val second = SqliteObjectDatabase(secondDriver, "work")
        try {
            val winner = WorkspaceGraph.open(first)
            val stale = WorkspaceGraph.open(second)
            val plans = winner.scope("plans")
            val other = stale.scope("other")
            assertEquals(winner.snapshot().revision + 1, stale.snapshot().revision)
            assertEquals(plans, stale.scope("plans"))
            assertNotNull(WorkspaceGraph.open(first).snapshot()[other.id])
        } finally {
            secondDriver.close()
            firstDriver.close()
        }
    }

    @Test fun archivedFramesCanBePagedAndStillFenceAStaleWriter() = fixture { path ->
        val firstDriver = createCachingSqliteDriver("jdbc:sqlite:$path")
        val secondDriver = createCachingSqliteDriver("jdbc:sqlite:$path")
        try {
            val first = WorkspaceGraph.open(SqliteObjectDatabase(firstDriver, "work"))
            val second = WorkspaceGraph.open(SqliteObjectDatabase(secondDriver, "work"))
            val id = first.edit { graph ->
                graph.engine.add(Scope("owner", ROOT), 1).admitted()
                graph.engine.add(Proposition("old", ROOT, query = QueryExpr.Const(Truth.UNKNOWN)), 2).admitted()
            }
            assertEquals(1L, first.snapshot().revision)
            first.retire(setOf(id), 3)
            assertEquals(2L, first.snapshot().revision)
            first.checkpoint()
            assertEquals(listOf(1L), first.archived(limit = 1).map { it.revision })
            assertEquals(listOf(2L, 3L), first.archived(after = 1, limit = 2).map { it.revision })
            assertEquals(listOf(id), first.archived(after = 2).single().retired)
            val scope = second.scope("retried")
            assertEquals(3L, second.snapshot().revision)
            assertNull(second.snapshot()[id])
            assertNotNull(second.snapshot()[scope.id])
            assertEquals(second.snapshot().digest(), WorkspaceGraph.open(SqliteObjectDatabase(firstDriver, "work")).snapshot().digest())
        } finally {
            secondDriver.close()
            firstDriver.close()
        }
    }

    private fun fixture(block: suspend (String) -> Unit) = runBlocking {
        val directory = PathFiles.createTempDirectory("durable-work-graph")
        try {
            block(directory.resolve("work").toString())
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }
}
