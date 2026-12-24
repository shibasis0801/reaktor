@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentKind
import dev.shibasis.reaktor.conductor.WorkflowContract
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskAlternatives
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphCaller
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Decides
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.evidencePolicy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceTasksEngineTest {
    private val person = BoardActor(BoardActorKind.Person, "Owner")

    @Test fun prerequisitesUseBothRequiredEdgesAndAnOptionalPath() = fixture { board, _ ->
        val draft = board.propose(TaskGraphDraft("Dependencies", tasks = listOf(
            TaskGraphOp.Add("Required", key = "required"),
            TaskGraphOp.Add("One option", key = "one"),
            TaskGraphOp.Add("Other option", key = "other"),
            TaskGraphOp.Add("Next", dependsOn = listOf(
                TaskDependency("required"), TaskDependency("one", required = false), TaskDependency("other", required = false),
            )),
        )), person)
        val (required, one, other, next) = draft.tasks
        val id = draft.graph.id
        board.start(id, person)
        board.state(id, required, TaskState.Succeeded)
        board.state(id, one, TaskState.Failed)
        assertTrue(board.ready(id).none { it.id == next.id })
        board.state(id, other, TaskState.Succeeded)
        assertEquals(listOf(next.id), board.ready(id).map { it.id })
    }

    @Test fun taskReceiptsRemainBoundToTheirOwnSeatAndSubject() = fixture { board, owner ->
        val draft = board.propose(TaskGraphDraft("Delivery", tasks = listOf(
            TaskGraphOp.Add("First"), TaskGraphOp.Add("Second"),
        )), person)
        board.start(draft.graph.id, person)
        board.state(draft.graph.id, draft.tasks.first(), TaskState.Succeeded)
        val at = owner.graph.snapshot()
        val rows = TaskGraphLedger.tasks(at).associate { it.third.metadata.id to it.third }
        val first = rows.getValue(draft.tasks.first().id)
        val second = rows.getValue(draft.tasks.last().id)
        val entry = assertNotNull(first.obligation)
        val other = assertNotNull(second.obligation)
        val policy = assertNotNull((at[entry.delivered] as Proposition).evidencePolicy)
        assertEquals(entry.creditor, policy.verifier)
        assertEquals(entry.subject, policy.subject)
        assertEquals(first.metadata.id, policy.candidate)
        val proof = at.all<Attests>().single { (_, claim) ->
            claim.proposition == entry.delivered && claim.verifier == entry.creditor
        }.second
        assertEquals(policy, assertNotNull(proof.provenance).policy)
        assertTrue(proof.verifier != entry.seat)
        val swapped = first.copy(obligation = entry.copy(commitment = other.commitment))
        assertFailsWith<IllegalStateException> { swapped.project(at) }
    }

    @Test fun splittingDelegatesEveryNewChildAndReleasesTheLeaseAfterSettlement() = fixture { board, owner ->
        val draft = board.propose(TaskGraphDraft("Split", tasks = listOf(TaskGraphOp.Add("Whole"))), person)
        val id = draft.graph.id
        val root = draft.tasks.single()
        val result = board.patch(id, TaskGraphPatch(listOf(TaskGraphOp.Split(root.id,
            listOf(TaskGraphOp.Add("Left"), TaskGraphOp.Add("Right")))), "Divide"), TaskGraphCaller(person))
        val children = result.tasks.filter { it.parent == root.id }
        assertEquals(2, children.size)
        val first = owner.graph.snapshot()
        val obligations = TaskGraphLedger.tasks(first).mapNotNull { (_, _, row) ->
            row.obligation?.takeIf { row.metadata.id in children.map { it.id } }
        }.toList()
        val parent = assertNotNull(obligations.map { (first[it.commitment] as Commits).parent }.distinct().single())
        assertTrue(obligations.all { first.leaseHolder(it.subject) == parent })
        board.start(id, person)
        children.forEach { board.state(id, it, TaskState.Succeeded) }
        val finished = owner.graph.snapshot()
        assertEquals(State.DISCHARGED, (finished[parent] as Commits).state)
        assertTrue(obligations.all { finished.leaseHolder(it.subject) == null })
    }

    @Test fun aSelectionWaitsForThePanelQuorumAndPersistsOneCreditorDecision() = fixture { board, owner ->
        val writers = listOf(TaskSeat(AgentKind("Codex"), access = TaskAccess.Write), TaskSeat(AgentKind("ClaudeCode"), access = TaskAccess.Write))
        val panel = TaskSeat(AgentKind("Codex"), access = TaskAccess.Read, lenses = listOf("peer", "reviewer"))
        val draft = board.propose(TaskGraphDraft("Selection", tasks = listOf(
            TaskGraphOp.Add("Build", alternatives = TaskAlternatives(writers, "compile", panel)),
        )), person)
        val id = draft.graph.id
        val selector = draft.tasks.single { it.graph?.choices?.isNotEmpty() == true }
        val choices = requireNotNull(selector.graph).choices
        board.start(id, person)
        val ordered = choices.entries.map { (writer, review) ->
            val verification = draft.tasks.single { it.parent == writer && it.graph?.kind == TaskKind.Check }
            listOf(board.get(writer), verification, board.get(review))
        }
        ordered.first().forEach { board.state(id, it, TaskState.Succeeded) }
        assertTrue(board.ready(id).none { it.id == selector.id })
        ordered.last().forEach { board.state(id, it, TaskState.Succeeded) }
        assertEquals(listOf(selector.id), board.ready(id).map { it.id })
        val winner = choices.keys.first()
        board.state(id, selector, TaskState.Succeeded, TaskOutcome(selectedTask = winner, verdict = "selected"))
        val at = owner.graph.snapshot()
        val rows = TaskGraphLedger.tasks(at).associate { it.third.metadata.id to requireNotNull(it.third.obligation) }
        val seat = rows.getValue(winner).seat
        val selection = rows.getValue(selector.id)
        val decision = at.all<Decides>().single { it.second.choice == selection.delivered }.second
        val receipt = at[decision.considered.first()] as Attests
        val policy = assertNotNull(receipt.provenance).policy
        assertEquals(selection.creditor, receipt.verifier)
        assertEquals(selection.subject, policy.subject)
        assertEquals(selector.id, policy.candidate)
        assertEquals(EvidenceKind.RECEIPT, policy.kind)
        assertTrue(receipt.verifier != selection.seat)
        assertEquals(Stance.ADOPT, decision.stance)
        assertEquals(seat, decision.party)
    }

    @Test fun aRejectionAuthorizesOneRepairInTheApprovedEnvelope() = fixture { board, owner ->
        val draft = board.propose(TaskGraphDraft("Repair", tasks = listOf(
            TaskGraphOp.Add("Writer", key = "writer"),
            TaskGraphOp.Add("Review", contract = WorkflowContract.Decision, dependsOn = listOf(TaskDependency("writer"))),
        ), envelope = TaskEnvelope(repairRounds = 1)), person)
        val id = draft.graph.id
        val (writer, review) = draft.tasks
        board.start(id, person)
        board.state(id, writer, TaskState.Succeeded)
        board.state(id, review, TaskState.Succeeded, TaskOutcome(verdict = "repair"))
        val before = owner.graph.snapshot()
        val old = TaskGraphLedger.tasks(before).single { it.third.metadata.id == review.id }.third.obligation!!
        assertTrue(before.all<Decides>().any { it.second.choice == old.commitment && it.second.stance == Stance.REJECT })
        board.advance(id, writer.id) { value, plan -> value.copy(graph = plan.copy(state = TaskState.Pending, repairOf = review.id)) }
        val after = owner.graph.snapshot()
        val repaired = TaskGraphLedger.tasks(after).single { it.third.metadata.id == writer.id }.third.obligation!!
        assertEquals(old.commitment, repaired.rejected)
        assertNotNull((after[repaired.commitment] as Commits).parent)
        val antecedent = assertIs<QueryExpr.All>((after[repaired.ready] as dev.shibasis.reaktor.work.graph.Proposition).query)
        assertTrue(QueryExpr.Decided(old.commitment, Stance.REJECT) in antecedent.items)
        val failed = board.advance(id, writer.id) { value, plan -> value.copy(graph = plan.copy(state = TaskState.Failed, repairOf = null)) }
        assertEquals(TaskState.Failed, failed.graph?.state)
        assertFailsWith<IllegalArgumentException> {
            board.advance(id, writer.id) { value, plan -> value.copy(graph = plan.copy(state = TaskState.Pending, repairOf = review.id)) }
        }
        assertEquals(TaskState.Failed, board.get(writer.id).graph?.state)
    }

    @Test fun eachAttemptReservesTokensWithoutOverbookingTheGraph() = fixture { board, _ ->
        val seat = TaskSeat(AgentKind("Codex"), budget = AgentBudget(maxTokens = 60))
        val draft = board.propose(TaskGraphDraft("Budget", tasks = listOf(
            TaskGraphOp.Add("First", seat = seat), TaskGraphOp.Add("Second", seat = seat),
        ), envelope = TaskEnvelope(tokens = 100)), person)
        val id = draft.graph.id
        val (first, second) = draft.tasks
        board.start(id, person)
        board.state(id, first, TaskState.Running)
        assertNull(board.budgetRefusal(first, null))
        assertTrue(assertNotNull(board.budgetRefusal(second, null)).contains("40 tokens available"))
        assertFailsWith<IllegalArgumentException> { board.state(id, second, TaskState.Running) }
        assertEquals(TaskState.Pending, board.get(second.id).graph?.state)
        board.state(id, first, TaskState.Succeeded, TaskOutcome(tokens = 25))
        assertNull(board.budgetRefusal(second, null))
        board.state(id, first, TaskState.Pending)
        board.state(id, first, TaskState.Running)
        board.state(id, first, TaskState.Succeeded, TaskOutcome(tokens = 40))
        assertTrue(assertNotNull(board.budgetRefusal(second, null)).contains("35 tokens available"))
    }

    private fun WorkspaceTasks.state(id: String, task: BoardTask, state: TaskState, outcome: TaskOutcome? = null) =
        advance(id, task.id) { value, plan -> value.copy(graph = plan.copy(state = state, outcome = outcome)) }

    private fun fixture(run: (WorkspaceTasks, WorkspaceGraphOwner) -> Unit) {
        val directory = Files.createTempDirectory("workspace-tasks-engine")
        try {
            val board = directory.resolve("board")
            WorkspaceGraphOwner.open(directory.resolve("graph"), directory.resolve("plans"), { 100L }, board).use { owner ->
                WorkspaceTasks(board, { 100L }, { seat -> ResolvedTaskSeat(seat) }, workGraph = owner.graph).use { run(it, owner) }
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }
}
