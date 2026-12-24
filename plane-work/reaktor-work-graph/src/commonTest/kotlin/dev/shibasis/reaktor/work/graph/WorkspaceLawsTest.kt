@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.work.graph.hash.seal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceLawsTest {
    @Test
    fun queuedEditsShareAtMost64SavepointsAndOneRefusalCannotLeak() = runTest {
        val database = WorkspaceTestDatabase()
        val workspace = WorkspaceGraph.open(database, clock = { 1 })
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        database.beforeWrite = { store, _ ->
            if (store.endsWith("/frames") && entered.complete(Unit)) resume.await()
        }
        val leader = async { workspace.scope("leader") }
        entered.await()
        val queued = List(66) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    workspace.editInTransaction { graph ->
                        val id = add(Scope("edit $index", ROOT))
                        if (index == 1) graph.engine.write(WorkId(500), 1) { it }
                        id
                    }
                }
            }
        }
        resume.complete(Unit)
        leader.await()
        val receipts = queued.awaitAll()
        assertIs<Refusal>(receipts[1].exceptionOrNull())
        assertEquals(65, receipts.count { it.isSuccess })
        val at = workspace.snapshot()
        assertEquals(3L, at.revision)
        assertEquals(66L, at.sequence)
        assertEquals(listOf(1, 63, 2), at.transitions().mapNotNull { it.publication }.groupingBy { it }.eachCount().values.toList())
        assertTrue(at.all<Scope>().none { it.second.name == "edit 1" })
        assertEquals(at.digest(), WorkspaceGraph.open(database).snapshot().digest())
    }

    @Test
    fun mountedLawsRejectCyclesAndCustomViolationsBeforePublication() = runTest {
        val database = WorkspaceTestDatabase()
        val law = Law { patch, _, _ ->
            if (Scope("blocked", ROOT) in patch.writes.values) Witness(Clause.VALIDITY, reason = "blocked") else null
        }
        val workspace = WorkspaceGraph.open(database, lawSet = LawSet(law))
        assertFailsWith<Refusal> {
            workspace.editInTransaction {
                add(Scope("discard", ROOT))
                add(Scope("blocked", ROOT))
            }
        }
        assertFailsWith<Refusal> {
            workspace.edit { graph ->
                val first = graph.store.allocate()
                val second = graph.store.allocate()
                graph.engine.submit(1) {
                    Patch("cycle", mapOf(
                        first to Proposition("a", ROOT, query = QueryExpr.Holds(second)),
                        second to Proposition("b", ROOT, query = QueryExpr.Holds(first)),
                    ))
                }.requireAdmitted()
            }
        }
        assertEquals(0L, workspace.snapshot().revision)
        assertTrue(database.keys("work-graph/workspace/frames").isEmpty())
    }

    @Test
    fun aValidSealCannotExcuseHistoricalDriftOrAnUnmetPredicate() = runTest {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val goal = project.flag("goal").second
        val id = owner.agree(Terms(worker.actor, owner.actor, goal), worker)
        val before = project.snapshot
        val original = project.commitment(id)
        val workspace = WorkspaceGraph.open(WorkspaceTestDatabase())
        for ((verb, state) in listOf("report" to State.DISCHARGED, "commit" to State.PROPOSED)) {
            val changed = JournalEntry(
                Transition(before.sequence + 1, verb, Store.ENGINE, id, emptyList(), 3),
                listOf(Write(id, original.copy(state = state))),
            ).seal(before.journalDigest)
            val history = journal.entries() + changed
            val findings = LawSet.Workspace.shadow(history)
            assertEquals(setOf(before.sequence + 1), findings.map { it.sequence }.toSet())
            assertEquals(setOf(verb), findings.map { it.verb }.toSet())
            assertFailsWith<Refusal> { workspace.edit { it.store.loadHistory(history) } }
            assertEquals(0L, workspace.snapshot().sequence)
        }
        assertTrue(LawSet.Workspace.shadow(journal.entries()).isEmpty())
        workspace.edit { it.store.loadHistory(journal.entries()) }
        assertEquals(original, workspace.snapshot()[id])
    }

    @Test
    fun replayIdentifiesTheCompetingClaimBeforeItCanReplaceTheLeaseHolder() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val (slot, goal) = project.flag("slot")
        val terms = Terms(worker.actor, owner.actor, goal, lease = setOf(slot))
        owner.agree(terms, worker)
        val next = owner.propose(terms, 2).admitted()
        val before = project.snapshot
        val competing = project.commitment(next).copy(state = State.ACTIVE, authority = worker.grant)
        val forged = JournalEntry(
            Transition(before.sequence + 1, "commit", worker.actor, next, emptyList(), 3),
            listOf(Write(next, competing)),
        ).seal(before.journalDigest)
        val history = journal.entries() + forged
        assertEquals(Clause.LEASE, LawSet.Workspace.shadow(history).single().witness.clause)
        assertFailsWith<Refusal> { Store.replay(history, laws = LawSet.Workspace.laws) }
    }

    @Test
    fun aRefusedReportRollsBackItsSubjectSignalsAndEvidence() {
        var refuse = true
        val mounted = LawSet(Law { patch, _, _ ->
            if (refuse && patch.verb == "report") Witness(Clause.VALIDITY, reason = "rejected report") else null
        })
        val step = planStep("build", PlanKind.Task, null, emptyList()).copy(signals = setOf("changed"))
        val run = PlaybookRun.instantiate(
            WorkGraph(Store(laws = mounted.laws)), planTemplate("project", listOf(step)), emptyMap(), 1,
        )
        val before = run.snapshot()
        val receipt = PlaybookReceipt("result", true, signals = setOf("changed"))
        assertFailsWith<Refusal> { run.report("build", receipt, 2) }
        assertEquals(before.digest(), run.snapshot().digest())
        assertNull(run.receipt("build"))
        refuse = false
        run.report("build", receipt, 3)
        assertEquals(before.sequence + 1, run.snapshot().sequence)
        assertEquals(receipt, run.receipt("build"))
        assertEquals(State.DISCHARGED, run.state("build").state)
    }

    @Test
    fun fileAndRuntimeTemplatesInheritParentPrerequisites() {
        val file = PlanPlaybookFile("project", items = listOf(
            PlanPlaybookItem("child", "Child", parent = "parent"),
            PlanPlaybookItem("parent", "Parent", after = listOf("gate")),
            PlanPlaybookItem("gate", "Gate"),
        ))
        val run = PlaybookRun.instantiate(WorkGraph(), file.template(), emptyMap(), 1)
        assertEquals(listOf("gate"), run.dependencies("child"))
        assertEquals(State.CONDITIONAL, run.state("child").state)
        run.report("gate", PlaybookReceipt("accepted", true), 2)
        assertEquals(State.ACTIVE, run.state("child").state)
        val cycle = file.items[1].copy(after = listOf("child"))
        assertFailsWith<IllegalArgumentException> { file.copy(items = listOf(file.items[0], cycle)).template() }
    }
}
