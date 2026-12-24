@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.plan.PlanCommands
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.requireAdmitted
import dev.shibasis.reaktor.work.graph.standing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanLedgerTest {
    private val owner = BoardActor(BoardActorKind.Person, "Owner")
    private val first = BoardActor(BoardActorKind.Agent, "First", session = "claude:one")
    private val second = BoardActor(BoardActorKind.Agent, "Second", session = "codex:two")
    private val now = 10L

    private fun plan(thread: String, vararg items: PlanItem) =
        WorkPlan(thread, "Release", items = items.toList(), createdBy = owner, createdAt = now, updatedAt = now)

    @Test fun everyItemKeepsItsStatusHolderLinksAndClaimAcrossPlans() {
        val claim = PlanCompletion("Built and checked", listOf("src/schema.kt"), first.copy(name = "First seat"), now)
        val release = plan("hangar:release",
            PlanItem("store", "Store", kind = PlanKind.Component),
            PlanItem("schema", "Schema", status = PlanStatus.Done, parent = "store", by = first, completion = claim),
            PlanItem("writes", "Writes", status = PlanStatus.Doing, parent = "store", after = listOf("schema"),
                by = second, lease = PlanLease(second, now, now + PlanLease.DurationMillis)),
            PlanItem("reads", "Reads", parent = "store"),
            PlanItem("docs", "Docs", after = listOf("store")),
            PlanItem("legacy", "Legacy", status = PlanStatus.Dropped, reason = "Superseded"),
        )
        val probe = plan("claude:one", PlanItem("probe", "Probe", status = PlanStatus.Doing, by = first))
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(release, probe), now)
        val at = graph.store.snapshot()
        val (record, people) = requireNotNull(PlanData.document(at, release.thread)).third to PlanData.people(at)
        val projected = record.project(at)
        val projectedProbe = assertNotNull(PlanData.document(at, probe.thread)).third
        assertEquals(release, projected)
        assertEquals(probe, projectedProbe.project(at))
        assertEquals(PlanStatus.Done, projected.item("schema")?.status)
        assertEquals("store", projected.item("writes")?.parent)
        assertEquals(listOf("schema"), projected.item("writes")?.after)
        val view = graph.store.view(now)
        val ready = record.entries.filterValues { value ->
            (at[value.commitment] as Commits).state == State.PROPOSED && view.evaluate(QueryExpr.Holds(value.ready)) == Truth.HOLDS
        }
        assertEquals(setOf("store", "reads"), ready.keys)
        assertEquals(PlanStatus.Dropped, projected.item("legacy")?.status)
        val probeEntry = projectedProbe.entries.getValue("probe")
        assertEquals(first, people[(at[probeEntry.commitment] as Commits).debtor])
        val entry = record.entries.getValue("writes")
        assertEquals(entry.commitment, at.leaseHolder(entry.subject))
        assertEquals(second, people[(at[entry.commitment] as Commits).debtor])
        assertEquals(State.DISCHARGED, (at[record.entries.getValue("schema").commitment] as Commits).state)
        assertEquals(Truth.UNKNOWN, view.truth(record.entries.getValue("schema").delivered))
    }

    @Test fun aParentIsDoneOnlyOnceEveryOpenPartIs() {
        val cases = listOf(
            Triple(PlanStatus.Todo, PlanStatus.Done, PlanStatus.Done) to true,
            Triple(PlanStatus.Todo, PlanStatus.Done, PlanStatus.Dropped) to true,
            Triple(PlanStatus.Todo, PlanStatus.Dropped, PlanStatus.Dropped) to false,
            Triple(PlanStatus.Dropped, PlanStatus.Done, PlanStatus.Done) to false,
            Triple(PlanStatus.Done, PlanStatus.Todo, PlanStatus.Todo) to true,
            Triple(PlanStatus.Todo, PlanStatus.Done, PlanStatus.Todo) to false,
        )
        cases.forEach { (states, done) ->
            val input = plan("claude:one",
                PlanItem("area", "Area", status = states.first),
                PlanItem("one", "One", parent = "area", status = states.second),
                PlanItem("two", "Two", parent = "area", status = states.third))
            val graph = WorkGraph(Store(journal = StagedJournal()))
            PlanLedger.import(graph, listOf(input), now)
            val area = requireNotNull(PlanData.document(graph.store.snapshot(), input.thread)).third.entries.getValue("area")
            assertEquals(done, graph.store.view(now).truth(area.done) == Truth.HOLDS)
        }
    }

    @Test fun aWaitingItemStartsByItselfOnceThePersonAcceptsItsPrerequisite() {
        val input = plan("claude:one", PlanItem("build", "Build", status = PlanStatus.Doing, by = first),
            PlanItem("ship", "Ship", status = PlanStatus.Doing, after = listOf("build"), by = second))
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(input), now)
        val at = graph.store.snapshot()
        val entries = requireNotNull(PlanData.document(at, input.thread)).third.entries
        val build = entries.getValue("build")
        val ship = entries.getValue("ship")
        assertEquals(State.CONDITIONAL, (at[ship.commitment] as Commits).state)
        assertFalse(at.leaseHolder(ship.subject) == ship.commitment)
        val parties = PlanData.members(at).associateBy { it.actor }
        val worker = parties.getValue(first).let { graph.party(it.id, it.grant) }
        val creditor = parties.getValue(owner).let { graph.party(it.id, it.grant) }
        val own = worker.attest(build.delivered, "Built and checked", Truth.HOLDS, now + 1, setOf(build.subject))
        assertTrue(own.second is Outcome.Refused)
        val report = worker.recordReport(build.commitment, "Built and checked", now + 1, setOf(build.subject))
        report.second.requireAdmitted()
        assertEquals(Truth.UNKNOWN, graph.store.view(now + 1).truth(build.delivered))
        graph.engine.attest(build.delivered, "Received", Truth.HOLDS, now + 1, setOf(build.subject, report.first))
            .second.requireAdmitted()
        assertEquals(State.ACTIVE, (graph.store.snapshot()[build.commitment] as Commits).state)
        assertTrue((graph.store.snapshot()[build.commitment] as Commits).inReview)
        assertEquals(State.CONDITIONAL, (graph.store.snapshot()[ship.commitment] as Commits).state)
        creditor.decide(build.commitment, dev.shibasis.reaktor.work.graph.Stance.ADOPT, now + 2).second.requireAdmitted()
        assertEquals(State.DISCHARGED, (graph.store.snapshot()[build.commitment] as Commits).state)
        assertEquals(State.ACTIVE, (graph.store.snapshot()[ship.commitment] as Commits).state)
        assertEquals(ship.commitment, graph.store.snapshot().leaseHolder(ship.subject))
    }

    @Test fun aReopenedItemKeepsItsOldClaimButNoLongerCountsAsDelivered() {
        val old = PlanCompletion("Fixed", listOf("a.kt"), first, now)
        val input = plan("claude:one", PlanItem("fix", "Fix", completion = old),
            PlanItem("keep", "Keep", status = PlanStatus.Done, completion = old))
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(input), now)
        val at = graph.store.snapshot()
        val document = assertNotNull(PlanData.document(at, input.thread)).third
        assertEquals(old, document.project(at).item("fix")?.completion)
        assertEquals(listOf("a.kt"), document.project(at).item("fix")?.completion?.files)
        assertFalse(graph.store.view(now).truth(document.entries.getValue("fix").delivered) == Truth.HOLDS)
        assertEquals(Truth.UNKNOWN, graph.store.view(now).truth(document.entries.getValue("keep").delivered))
    }

    @Test fun anAgentsOwnPlanClosesOnAReceiptWithoutClaimingIndependentVerification() {
        val initial = plan("claude:one").copy(createdBy = first)
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, emptyList(), now)
        val added = PlanCommands.writePlan(graph, initial, PlanPatch(ops = listOf(PlanOp.Add("Probe", key = "probe"))),
            first, now, create = true)
        assertEquals(emptyList(), added.refused)
        val working = PlanCommands.writePlan(graph, added.plan, PlanPatch(ops = listOf(PlanOp.Status("probe", PlanStatus.Doing))), first, now + 1)
        assertEquals(emptyList(), working.refused)
        val closed = PlanCommands.writePlan(graph, working.plan, PlanPatch(ops = listOf(
            PlanOp.Status("probe", PlanStatus.Done, result = PlanCompletionReport("Probe answers")),
        )), first, now + 2)
        assertEquals(emptyList(), closed.refused)
        assertEquals(PlanStatus.Done, closed.plan.item("probe")?.status)
        val closedAt = graph.store.snapshot()
        val entry = assertNotNull(PlanData.document(closedAt, initial.thread)).third.entries.getValue("probe")
        assertEquals(State.DISCHARGED, (closedAt[entry.commitment] as Commits).state)
        val receipt = closedAt[closedAt.attestations(entry).single()] as Attests
        assertEquals(Store.ENGINE, receipt.verifier)
        assertEquals(EvidenceKind.RECEIPT, receipt.provenance?.policy?.kind)
        assertEquals(Truth.UNKNOWN, closedAt.standing(entry.delivered, Independence.INDEPENDENT, now + 2))
        val retired = PlanCommands.writePlan(graph, closed.plan, PlanPatch(ops = listOf(
            PlanOp.Status("probe", PlanStatus.Dropped, reason = "Changed my mind"),
        )), first, now + 3)
        assertEquals(emptyList(), retired.refused)
        assertEquals(PlanStatus.Dropped, retired.plan.item("probe")?.status)
        val at = graph.store.snapshot()
        val replacement = assertNotNull(PlanData.document(at, initial.thread)).third.entries.getValue("probe").commitment
        assertEquals(State.DISCHARGED, (at[entry.commitment] as Commits).state)
        assertEquals(State.RELEASED, (at[replacement] as Commits).state)
    }

    @Test fun itemsAnAgentClosedOnAPersonsPlanStillAwaitThatPerson() {
        val input = plan("hangar:review", PlanItem("fix", "Fix"), PlanItem("note", "Note"))
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(input), now)
        val report = PlanCommands.writePlan(graph, input, PlanPatch(ops = listOf(
            PlanOp.Status("fix", PlanStatus.Done, result = PlanCompletionReport("Fixed")),
        )), first, now + 1)
        assertEquals(emptyList(), report.refused)
        val finished = PlanCommands.writePlan(graph, report.plan, PlanPatch(ops = listOf(
            PlanOp.Status("note", PlanStatus.Done),
        )), owner, now + 2)
        assertEquals(emptyList(), finished.refused)
        val at = graph.store.snapshot()
        val entries = assertNotNull(PlanData.document(at, input.thread)).third.entries
        assertEquals(listOf("hangar:review#fix"), entries.filterValues { (at[it.commitment] as Commits).inReview }
            .keys.map { "${input.thread}#$it" })
        assertEquals(PlanStatus.Doing, finished.plan.item("fix")?.status)
        assertEquals(PlanStatus.Done, finished.plan.item("note")?.status)
    }

    @Test fun theLedgerFollowsEveryWriteAndNamesWhereTheEnginesRulesDiffer() {
        val initial = plan("claude:one").copy(createdBy = first)
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, emptyList(), now)
        var moment = now
        var current = initial
        fun write(by: BoardActor, vararg ops: PlanOp, expired: Map<String, Long> = emptyMap()) {
            val result = PlanCommands.writePlan(graph, current, PlanPatch(ops.toList()), by, ++moment,
                create = current.revision == 0L, expired = expired)
            assertEquals(emptyList(), result.refused)
            assertEquals(current.revision + 1, result.plan.revision)
            current = result.plan
        }
        write(first, PlanOp.Add("Probe", key = "probe"), PlanOp.Add("Ship", key = "ship", after = listOf("probe")))
        write(first, PlanOp.Status("probe", PlanStatus.Doing))
        write(first, PlanOp.Status("probe", PlanStatus.Done, result = PlanCompletionReport("Probe answers")))
        write(owner, PlanOp.Add("Polish", key = "polish"))
        write(first, PlanOp.Status("polish", PlanStatus.Doing))
        write(first, PlanOp.Status("polish", PlanStatus.Done, result = PlanCompletionReport("Polished")))
        assertEquals(PlanStatus.Doing, current.item("polish")?.status)
        write(second, PlanOp.Status("ship", PlanStatus.Doing))
        val before = graph.store.snapshot()
        val ship = assertNotNull(PlanData.document(before, current.thread)).third.entries.getValue("ship").commitment
        val due = assertNotNull(current.item("ship")?.lease).expiresAt
        moment = due
        write(BoardActor(BoardActorKind.Person, "Scheduler"), PlanOp.Status("ship", PlanStatus.Todo, reason = "Lease expired"), expired = mapOf("ship" to due))
        assertEquals(State.PROPOSED, (graph.store.snapshot()[ship] as Commits).state)
        write(first, PlanOp.Status("ship", PlanStatus.Done))
        write(owner, PlanOp.Status("probe", PlanStatus.Todo))

        val at = graph.store.snapshot()
        val entries = assertNotNull(PlanData.document(at, current.thread)).third.entries
        assertEquals(listOf("claude:one#polish"), entries.filterValues { (at[it.commitment] as Commits).inReview }
            .keys.map { "${current.thread}#$it" })
        assertEquals(State.DISCHARGED, (at[entries.getValue("ship").commitment] as Commits).state)
        assertFalse(graph.store.view(moment).truth(entries.getValue("probe").delivered) == Truth.HOLDS)
    }

    @Test fun startingEarlyWaitsAndGivingWorkUpNeedsItsCreditor() {
        val initial = plan("claude:one").copy(createdBy = first)
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, emptyList(), now)
        var current = initial
        var moment = now
        fun write(by: BoardActor, vararg ops: PlanOp) {
            val result = PlanCommands.writePlan(graph, current, PlanPatch(ops.toList()), by, ++moment,
                create = current.revision == 0L)
            assertEquals(emptyList(), result.refused)
            current = result.plan
        }
        write(first, PlanOp.Add("Probe", key = "probe"), PlanOp.Add("Ship", key = "ship", after = listOf("probe")))
        write(second, PlanOp.Status("probe", PlanStatus.Doing))
        write(second, PlanOp.Status("probe", PlanStatus.Todo))
        assertEquals(PlanStatus.Todo, current.item("probe")?.status)
        write(first, PlanOp.Status("ship", PlanStatus.Doing))
        val before = graph.store.snapshot()
        val ship = assertNotNull(PlanData.document(before, current.thread)).third.entries.getValue("ship").commitment
        assertEquals(State.CONDITIONAL, (before[ship] as Commits).state)
        write(owner, PlanOp.Status("ship", PlanStatus.Dropped, reason = "Cut"))
        val at = graph.store.snapshot()
        val released = at[ship] as Commits
        assertEquals(State.RELEASED, released.state)
        assertEquals("Cut", released.reason)
        assertEquals(first, PlanData.people(at)[released.creditor])
        assertEquals(owner, PlanData.people(at)[at.transitions().last { it.commitment == ship }.actor])
    }

    @Test fun removingAnItemReleasesItsOpenWorkAndDropsItFromThePlan() {
        val input = plan("claude:one", PlanItem("keep", "Keep"), PlanItem("stray", "Stray"))
        val graph = WorkGraph(Store(journal = StagedJournal()))
        PlanLedger.import(graph, listOf(input), now)
        val before = graph.store.snapshot()
        val stray = assertNotNull(PlanData.document(before, input.thread)).third.entries.getValue("stray")
        val edited = PlanCommands.writePlan(graph, input, PlanPatch(ops = listOf(PlanOp.Remove("stray"))), owner, now + 1)
        assertEquals(emptyList(), edited.refused)
        assertEquals(listOf("keep"), edited.plan.items.map { it.id })
        val after = graph.store.snapshot()
        assertNull(assertNotNull(PlanData.document(after, input.thread)).third.entries["stray"])
        assertEquals(State.RELEASED, (after[stray.commitment] as Commits).state)
    }
}
