package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCompletionReview
import dev.shibasis.reaktor.conductor.workspace.plan.PlanHistory
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewDecision
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewResolution
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewState
import dev.shibasis.reaktor.conductor.workspace.plan.decidePlanCompletion
import dev.shibasis.reaktor.conductor.workspace.plan.importPlanHistory
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Decides
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.WorkspaceTestDatabase
import dev.shibasis.reaktor.work.graph.WorkspaceWriteConflict
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.predicate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanCompletionReviewTest {
    private val owner = BoardActor(BoardActorKind.Person, "Owner", principal = "owner")
    private val adder = BoardActor(BoardActorKind.Person, "Teammate", principal = "first-person")
    private val stranger = adder.copy(principal = "second-person")
    private val agent = BoardActor(BoardActorKind.Agent, "Worker", session = "claude:worker")
    private val thread = "release"

    private suspend fun WorkspaceGraph.write(by: BoardActor, vararg ops: PlanOp, owner: BoardActor? = this@PlanCompletionReviewTest.owner,
        request: String? = null, payload: JsonObject? = null, expiresAt: Long? = null): PlanApplied =
        writePlan(thread, PlanPatch(ops.toList(), "Release", requestId = request), by, snapshot().revision, snapshot().revision + 100,
            PlanPolicy.ContextOwnerOrAdder, owner, payload, reviewExpiresAt = expiresAt).also { assertEquals(emptyList(), it.refused) }

    private suspend fun WorkspaceGraph.createReport(): PlanCompletionReview {
        write(adder, PlanOp.Add("Ship", "ship"))
        write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Ready", listOf("src/work.kt"))))
        return assertNotNull(readPlans().pendingCompletion(thread, "ship"))
    }

    private suspend fun WorkspaceGraph.decide(id: String, by: BoardActor, context: BoardActor = owner,
        decision: PlanReviewDecision = PlanReviewDecision.Approve, note: String = "") =
        decidePlanCompletion(thread, id, decision, by, snapshot().revision, 200, context, note)

    @Test fun receiptsAndItemAddersUseAuthenticatedPrincipals() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.write(adder, PlanOp.Add("First", "first"), request = "one")
        graph.write(stranger, PlanOp.Add("Second", "second"), request = "one")
        val revision = graph.snapshot().revision
        graph.write(adder.copy(name = "Renamed"), PlanOp.Add("Duplicate", "duplicate"), request = "one")
        val read = graph.readPlans()
        assertEquals(revision, read.revision)
        assertEquals(listOf("first", "second"), read.plan(thread)?.items?.map { it.id })
        assertEquals(adder, read.adder(thread, "first"))
        assertEquals(stranger, read.adder(thread, "second"))
        assertEquals(2, PlanData.members(read.snapshot).count { it.actor.name == "Teammate" })
        assertFalse(adder.same(stranger))
    }

    @Test fun aDesktopOwnerClosesTheirLegacyCliItemWithTheSameActor() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val cli = owner.copy(principal = null)
        graph.write(cli, PlanOp.Add("Ship", "ship"), owner = null, request = "add")
        val recorded = PlanData.members(graph.snapshot()).single { it.actor == cli }
        graph.write(owner, PlanOp.Add("Duplicate", "duplicate"), owner = null, request = "add")
        assertNull(graph.readPlans().plan(thread)?.item("duplicate"))
        val reopened = WorkspaceGraph.open(database)
        assertEquals(owner.principal, PlanData.members(reopened.snapshot()).single { it.id == recorded.id }.principal)
        reopened.write(owner, PlanOp.Status("ship", PlanStatus.Done), owner = null)
        val read = reopened.readPlans()
        assertEquals(PlanStatus.Done, read.plan(thread)?.item("ship")?.status)
        assertNull(read.pendingCompletion(thread, "ship"))
        assertEquals(cli, read.adder(thread, "ship"))
        assertEquals(owner, read.plan(thread)?.item("ship")?.completion?.by)
        assertEquals(recorded.id, PlanData.members(read.snapshot).single { it.actor.name == owner.name }.id)
    }

    @Test fun aCliAgentFinishesItsDoorClaimAndSharesTheRequestReceipt() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val door = agent.copy(name = "Door name", principal = agent.session)
        graph.write(owner, PlanOp.Add("Ship", "ship"))
        graph.write(door, PlanOp.Status("ship", PlanStatus.Doing), request = "claim")
        val before = graph.readPlans()
        graph.write(agent, PlanOp.Add("Duplicate", "duplicate"), request = "claim")
        assertEquals(before.revision, graph.snapshot().revision)
        assertEquals(door, before.plan(thread)?.item("ship")?.lease?.by)
        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Ready")))
        val read = graph.readPlans()
        val pending = assertNotNull(read.pendingCompletion(thread, "ship"))
        assertEquals(agent, pending.report.by)
        assertEquals(before.items.getValue(thread to "ship").commitment, read.items.getValue(thread to "ship").commitment)
        assertEquals(door, PlanData.members(read.snapshot).single { it.actor.session == agent.session }.actor)
    }

    @Test fun aResumedLegacyAgentKeepsItsActorAndReceiptsAcrossRuns() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val first = agent.copy(session = "run:first", agent = "agent:claude:conversation")
        val resumed = first.copy(session = "run:resumed")
        graph.write(owner, PlanOp.Add("Ship", "ship"))
        graph.write(first, PlanOp.Status("ship", PlanStatus.Doing), request = "claim")
        val reopened = WorkspaceGraph.open(database)
        val before = reopened.readPlans()
        reopened.write(resumed, PlanOp.Add("Duplicate", "duplicate"), request = "claim")
        assertEquals(before.revision, reopened.snapshot().revision)
        val refused = reopened.writePlan(thread, PlanPatch(ops = listOf(PlanOp.Status("ship", PlanStatus.Done))),
            resumed.copy(principal = "different"), before.revision, 156, PlanPolicy.ContextOwnerOrAdder, owner)
        assertEquals(1, refused.refused.size)
        assertEquals(before.revision, reopened.snapshot().revision)
        reopened.write(resumed, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Ready")))
        val after = reopened.readPlans()
        assertEquals(resumed, after.pendingCompletion(thread, "ship")?.report?.by)
        assertEquals(before.items.getValue(thread to "ship").commitment, after.items.getValue(thread to "ship").commitment)
        assertEquals(first, PlanData.members(after.snapshot).single { it.actor.agent == first.agent }.actor)
    }

    @Test fun aPrincipalLessWriteCannotUseAnAmbiguousNameOrReceipt() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.write(adder, PlanOp.Add("First", "first"), request = "once")
        graph.write(stranger, PlanOp.Add("Second", "second"), request = "once")
        val read = graph.readPlans()
        assertEquals(adder, read.adder(thread, "first"))
        assertEquals(stranger, read.adder(thread, "second"))
        val refused = assertFailsWith<IllegalArgumentException> {
            graph.write(adder.copy(principal = null), PlanOp.Status("second", PlanStatus.Done), request = "once")
        }
        assertTrue(refused.message.orEmpty().contains("ambiguous"))
        assertEquals(read.revision, graph.snapshot().revision)
        assertEquals(PlanStatus.Todo, graph.readPlans().plan(thread)?.item("second")?.status)
    }

    @Test fun aSameNameCannotDecideAndTheOriginalAdderCan() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val pending = graph.createReport()
        graph.write(owner, PlanOp.Update("ship", detail = "Edited by the owner"))
        val revision = graph.snapshot().revision
        assertFailsWith<IllegalArgumentException> { graph.decide(pending.id, stranger) }
        assertEquals(revision, graph.snapshot().revision)
        graph.decide(pending.id, adder.copy(name = "Renamed"))
        val read = graph.readPlans()
        val commitment = read.items.getValue(thread to "ship").commitment
        val decision = read.snapshot.all<Decides>().map { it.second }.single {
            it.choice == commitment && it.stance == Stance.ADOPT && (read.snapshot[it.authority] as? Grants)?.review == commitment
        }
        val actors = PlanData.people(read.snapshot)
        assertEquals(adder, actors[decision.decider])
        val authority = read.snapshot[decision.authority] as Grants
        assertEquals(setOf(Right.DECIDE), authority.rights)
        assertEquals(commitment, authority.review)
        assertEquals(State.DISCHARGED, (read.snapshot[commitment] as Commits).state)
        assertEquals(agent, actors[(read.snapshot[decision.considered.single()] as Record).source])
        assertEquals(agent, read.plan(thread)?.item("ship")?.completion?.by)
    }

    @Test fun theCurrentOwnerCanDecideAfterTheContextChanges() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val pending = graph.createReport()
        val replacement = owner.copy(principal = "other-owner")
        assertFailsWith<IllegalArgumentException> { graph.decide(pending.id, owner, replacement) }
        graph.decide(pending.id, replacement, replacement)
        val approved = graph.readPlans().reviews(thread).single()
        assertEquals(PlanReviewState.Approved, approved.state)
        assertEquals(replacement, approved.resolution?.by)
    }

    @Test fun anAgentAddingDoneGetsAStablePendingReportWithNoCreditedCompletion() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val payload = JsonObject(mapOf("tag" to JsonPrimitive("synthetic")))
        val result = graph.write(agent, PlanOp.Add("Ship", "ship", status = PlanStatus.Done, refs = listOf("unit:build")), payload = payload)
        assertEquals(PlanStatus.Doing, result.plan.item("ship")?.status)
        assertNull(result.plan.item("ship")?.completion)
        val first = assertNotNull(graph.readPlans().pendingCompletion(thread, "ship"))
        assertEquals(agent, first.report.by)
        assertEquals(payload, first.payload)
        assertEquals(listOf("unit:build"), first.creditRefs)
        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("New result", listOf("src/work.kt"))))
        val revised = assertNotNull(graph.readPlans().pendingCompletion(thread, "ship"))
        assertEquals(first.id, revised.id)
        assertEquals("New result", revised.report.summary)
        assertNull(graph.readPlans().plan(thread)?.item("ship")?.completion)
        graph.decide(revised.id, owner)
        assertEquals(revised.report, graph.readPlans().plan(thread)?.item("ship")?.completion)
    }

    @Test fun aRequiredCheckIsVerifiedInsideApproval() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        graph.write(adder, PlanOp.Add("Ship", "ship"), PlanOp.Add("Verify", "verify", kind = PlanKind.Check),
            PlanOp.Relate("verify", "ship", "verifies"))
        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Ready")))
        val pending = assertNotNull(graph.readPlans().pendingCompletion(thread, "ship"))
        val revision = graph.snapshot().revision
        val failure = assertFailsWith<IllegalArgumentException> { graph.decide(pending.id, owner) }
        assertTrue(failure.message.orEmpty().contains("Verify"))
        assertEquals(revision, graph.snapshot().revision)
        graph.write(owner, PlanOp.Status("verify", PlanStatus.Done))
        graph.decide(pending.id, owner)
        assertEquals(PlanStatus.Done, graph.readPlans().plan(thread)?.item("ship")?.status)
    }

    @Test fun checkLabelsIgnoreCaseAndRefusalsNameAtMostThreeTitles() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val checks = (1..4).flatMap { n ->
            listOf(PlanOp.Add("Proof $n", "proof-$n", kind = PlanKind.Check), PlanOp.Relate("proof-$n", "ship", "Verifies"))
        }
        graph.write(adder, PlanOp.Add("Ship", "ship"), *checks.toTypedArray())
        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Ready")))
        val held = graph.readPlans()
        val report = assertNotNull(held.pendingCompletion(thread, "ship"))
        val reason = "This item has checks that have not passed yet: Proof 1, Proof 2, Proof 3 and 1 more"

        val failure = assertFailsWith<IllegalArgumentException> { graph.decide(report.id, owner) }
        assertEquals(reason, failure.message)
        val patch = PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Direct"))))
        val applied = graph.writePlan(thread, patch, owner, held.revision, 200, contextOwner = owner)
        assertEquals(reason, applied.refused.single().reason)
        assertEquals(held.snapshot.digest(), graph.snapshot().digest())
        assertEquals(report, graph.readPlans().pendingCompletion(thread, "ship"))
    }

    @Test fun returnRecordsTheReviewerAndRequiresANewReport() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val pending = graph.createReport()
        graph.decide(pending.id, owner, decision = PlanReviewDecision.Return, note = "Show the check")
        val read = graph.readPlans()
        val returned = read.reviews(thread).single()
        assertEquals(PlanReviewState.Returned, returned.state)
        assertEquals(owner, returned.resolution?.by)
        assertEquals("Show the check", returned.resolution?.note)
        assertNull(read.pendingCompletion(thread, "ship"))
        assertEquals(PlanStatus.Doing, read.plan(thread)?.item("ship")?.status)
        assertNull(read.plan(thread)?.item("ship")?.completion)
        val rejection = read.snapshot.all<Decides>().map { it.second }.single { it.stance == Stance.REJECT }
        val defect = read.snapshot[rejection.considered.single()] as Record
        assertEquals(owner, PlanData.people(read.snapshot)[defect.source])
        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Here is the check")))
        assertNotEquals(pending.id, graph.readPlans().pendingCompletion(thread, "ship")?.id)
    }

    @Test fun anUnrelatedWriteInvalidatesTheGraphRevisionForReportsAndDecisions() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val pending = graph.createReport()
        val before = graph.readPlans()
        graph.scope("unrelated")
        assertEquals(before.plan(thread), graph.readPlans().plan(thread))
        assertFailsWith<IllegalArgumentException> {
            graph.decidePlanCompletion(thread, pending.id, PlanReviewDecision.Approve, owner, before.revision, 200, owner)
        }
        assertFailsWith<IllegalArgumentException> {
            graph.writePlan(thread, PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("New")))),
                agent, before.revision, 200, contextOwner = owner)
        }
        assertEquals(pending, graph.readPlans().pendingCompletion(thread, "ship"))
    }

    @Test fun importingHistoricalReviewsPreservesOpenAndClosedAttributionAcrossReopen() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        graph.write(owner, PlanOp.Add("Other", "other"))
        val plan = WorkPlan("restored", "Imported", createdBy = owner, createdAt = 1L, updatedAt = 4L, items = listOf(
            PlanItem("ship", "Ship", status = PlanStatus.Doing, by = agent),
        ))
        val report = PlanCompletion("Ready", listOf("src/work.kt"), agent, 2)
        val returned = PlanCompletionReview("old", "ship", report, PlanReviewState.Returned, PlanReviewResolution(adder, 3, "Check the result"))
        val pending = PlanCompletionReview("open", "ship", report.copy(at = 4))
        val row = PlanHistory(plan, PlanPolicy.ContextOwnerOrAdder, owner, mapOf("ship" to adder), listOf(returned, pending))
        graph.importPlanHistory(listOf(row), graph.snapshot().revision, 100)
        val reopened = WorkspaceGraph.open(database)
        val read = reopened.readPlans()
        assertEquals(listOf(returned, pending), read.reviews(plan.thread))
        assertEquals(adder, read.adder(plan.thread, "ship"))
        assertEquals(pending, read.pendingCompletion(plan.thread, "ship"))
        assertNull(read.plan(plan.thread)?.item("ship")?.completion)
        reopened.importPlanHistory(listOf(row), read.revision, 101)
        assertEquals(read.revision, reopened.snapshot().revision)
        reopened.decidePlanCompletion(plan.thread, pending.id, PlanReviewDecision.Approve, adder, read.revision, 102, owner)
        assertEquals(pending.report, reopened.readPlans().plan(plan.thread)?.item("ship")?.completion)
    }

    private val firstCredit = JsonObject(mapOf("credit" to JsonPrimitive("worker")))
    private val nextCredit = JsonObject(mapOf("credit" to JsonPrimitive("next")))
    private val expiry = 1_000L

    private suspend fun WorkspaceGraph.expiringReport(): PlanCompletionReview {
        write(adder, PlanOp.Add("Ship", "ship", refs = listOf("skill:first")))
        write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("First")),
            payload = firstCredit, expiresAt = expiry)
        return assertNotNull(readPlans().pendingCompletion(thread, "ship"))
    }

    @Test fun anExpiredReportCanBeSupersededWithNewCreditOnTheSameCommitment() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val original = graph.expiringReport()
        val reopened = WorkspaceGraph.open(database)
        val held = reopened.readPlans()
        val commitment = held.items.getValue(thread to "ship").commitment
        val replacement = agent.copy(principal = "new-principal", session = "native:new")
        val patch = PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Second"))))
        val applied = reopened.writePlan(thread, patch, replacement, held.revision, expiry, contextOwner = owner,
            reviewPayload = nextCredit, reviewExpiresAt = 2 * expiry, expectedItemRevision = held.plan(thread)?.item("ship")?.revision)
        assertEquals(emptyList(), applied.refused)
        val observed = WorkspaceGraph.open(database).readPlans()
        val next = assertNotNull(observed.pendingCompletion(thread, "ship"))
        assertNotEquals(original.id, next.id)
        assertEquals(expiry, original.expiresAt)
        assertEquals(2 * expiry, next.expiresAt)
        val retired = observed.reviews(thread).first { it.id == original.id }
        assertEquals(PlanReviewState.Superseded, retired.state)
        assertEquals(original, retired.copy(state = PlanReviewState.Pending, resolution = null))
        assertEquals(PlanReviewResolution(replacement, expiry), retired.resolution)
        assertEquals("Second", next.report.summary)
        assertEquals(replacement, next.report.by)
        assertEquals(nextCredit, next.payload)
        assertNull(observed.plan(thread)?.item("ship")?.completion)
        assertEquals(commitment, observed.items.getValue(thread to "ship").commitment)
        val author = PlanData.members(observed.snapshot).single { it.principal == replacement.principal }
        assertEquals(author.id, observed.snapshot.all<Record>().single { it.second.content == "Second" }.second.source)
        val approved = assertNotNull(reopened.decidePlanCompletion(
            thread, next.id, PlanReviewDecision.Approve, owner, observed.revision, expiry + 1, owner).completionReview)
        assertEquals(next.copy(state = PlanReviewState.Approved, resolution = approved.resolution), approved)
    }

    @Test fun aDifferentReportIsRefusedBeforeExpiryAndTheOriginalCanRefresh() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val original = graph.expiringReport()
        val held = graph.readPlans()
        val patch = PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Revised"))))
        val refused = graph.writePlan(thread, patch, stranger, held.revision, expiry - 1, contextOwner = owner,
            reviewPayload = nextCredit, reviewExpiresAt = 2 * expiry)
        assertTrue(refused.refused.single().reason.contains("unexpired"))
        assertEquals(held.snapshot.digest(), graph.snapshot().digest())
        val revisedPayload = JsonObject(firstCredit + ("detail" to JsonPrimitive("revised")))
        val updated = graph.writePlan(thread, patch, agent.copy(name = "Renamed"), held.revision, expiry - 1,
            contextOwner = owner, reviewPayload = revisedPayload, reviewExpiresAt = 2 * expiry)
        assertEquals(emptyList(), updated.refused)
        val read = graph.readPlans()
        val refreshed = assertNotNull(read.pendingCompletion(thread, "ship"))
        assertEquals(original.copy(report = original.report.copy(summary = "Revised", at = expiry - 1),
            payload = revisedPayload, expiresAt = 2 * expiry), refreshed)
        val again = graph.writePlan(thread, patch, agent, read.revision, expiry, contextOwner = owner)
        assertEquals(emptyList(), again.refused)
        assertEquals(refreshed.copy(report = refreshed.report.copy(at = expiry)), graph.readPlans().pendingCompletion(thread, "ship"))
    }

    @Test fun twoSupersedesAtOneHeldItemRevisionAdmitExactlyOneReplacement() = runTest {
        val database = WorkspaceTestDatabase()
        val firstWriter = WorkspaceGraph.open(database)
        val original = firstWriter.expiringReport()
        val held = firstWriter.readPlans()
        val secondWriter = WorkspaceGraph.open(database)
        val itemRevision = assertNotNull(held.plan(thread)?.item("ship")).revision
        val ready = CompletableDeferred<Unit>()
        var arrivals = 0
        database.beforeCompareAndSet = {
            if (++arrivals == 2) ready.complete(Unit)
            ready.await()
        }
        val patch = PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("New"))))
        val actors = listOf(stranger, stranger.copy(principal = "third-person"))
        val answers = listOf(firstWriter, secondWriter).zip(actors).map { (workspace, reporter) ->
            async {
                runCatching {
                    workspace.writePlan(thread, patch, reporter, held.revision, expiry, contextOwner = owner,
                        reviewExpiresAt = 2 * expiry, expectedItemRevision = itemRevision)
                }
            }
        }.awaitAll()
        val winner = answers.single { it.isSuccess }.getOrThrow()
        assertEquals(emptyList(), winner.refused)
        val conflict = answers.single { it.isFailure }.exceptionOrNull()
        assertTrue(conflict is WorkspaceWriteConflict ||
            conflict is IllegalArgumentException && conflict.message.orEmpty().contains("workspace graph changed"))
        val reopened = WorkspaceGraph.open(database)
        val after = reopened.readPlans()
        val next = assertNotNull(after.pendingCompletion(thread, "ship"))
        assertEquals(actors[answers.indexOfFirst { it.isSuccess }], next.report.by)
        assertEquals(listOf(PlanReviewState.Superseded, PlanReviewState.Pending), after.reviews(thread).map { it.state })
        assertEquals(original.id, after.reviews(thread).first().id)
        val stale = assertFailsWith<IllegalArgumentException> {
            reopened.writePlan(thread, patch, actors[answers.indexOfFirst { it.isFailure }], after.revision, 2 * expiry,
                contextOwner = owner, expectedItemRevision = itemRevision)
        }
        assertTrue(stale.message.orEmpty().contains("item revision changed"))
        assertEquals(after.snapshot.digest(), reopened.snapshot().digest())
    }

    @Test fun leavingDoingSupersedesTheReportOnBothWritePaths() = runTest {
        val changes = listOf(PlanOp.Status("ship", PlanStatus.Todo), PlanOp.Status("ship", PlanStatus.Dropped, reason = "Stop"),
            PlanOp.Remove("ship"))
        for (submitReport in listOf(false, true)) for (change in changes) {
            val database = WorkspaceTestDatabase()
            val graph = WorkspaceGraph.open(database)
            val original = graph.expiringReport()
            val held = graph.readPlans()
            val commitment = held.items.getValue(thread to "ship").commitment
            val itemRevision = assertNotNull(held.plan(thread)?.item("ship")).revision
            val applied = graph.writePlan(thread, PlanPatch(listOf(change)), owner, held.revision, expiry - 1, contextOwner = owner,
                reviewPayload = nextCredit.takeIf { submitReport }, reviewExpiresAt = (2 * expiry).takeIf { submitReport },
                expectedItemRevision = itemRevision.takeIf { submitReport })
            assertEquals(emptyList(), applied.refused)
            val after = WorkspaceGraph.open(database).readPlans()
            assertNull(after.pendingCompletion(thread, "ship"))
            val closed = after.reviews(thread).single()
            assertEquals(original.copy(state = PlanReviewState.Superseded, resolution = PlanReviewResolution(owner, expiry - 1)), closed)
            val item = after.plan(thread)?.item("ship")
            val requested = (change as? PlanOp.Status)?.status
            assertEquals(requested, item?.status)
            assertNull(item?.completion)
            if (requested != null) assertEquals(commitment, after.items.getValue(thread to "ship").commitment)
            val owed = after.snapshot[commitment] as Commits
            assertEquals(if (requested == PlanStatus.Todo) State.PROPOSED else State.RELEASED, owed.state)
            assertFalse(owed.inReview)
            fun approvals(snapshot: Snapshot) = snapshot.all<Decides>()
                .filter { it.second.choice == commitment && it.second.stance == Stance.ADOPT }.toSet()
            assertEquals(approvals(held.snapshot), approvals(after.snapshot))
            if (requested == PlanStatus.Todo) {
                assertNull(owed.debtor)
                val oldClaim = held.snapshot.all<Attests>().single { it.second.proposition == owed.terms.consequent }.second
                assertTrue(oldClaim.about.any { after.snapshot.lastWrite(it.predicate) > oldClaim.atRevision })
            }
        }
    }

    @Test fun anUnauthorizedWithdrawalDoesNotChangeTheReportOrTheItem() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val original = graph.expiringReport()
        val held = graph.readPlans()
        for (by in listOf(stranger, agent.copy(principal = "new-principal", session = "native:new"))) {
            for (status in listOf(PlanStatus.Todo, PlanStatus.Dropped)) {
                val patch = PlanPatch(listOf(PlanOp.Status("ship", status, reason = "Stop")))
                val refused = graph.writePlan(thread, patch, by, held.revision, expiry - 1, contextOwner = owner)
                assertTrue(refused.refused.single().reason.contains("reporter or a decider"))
                assertEquals(held.snapshot.digest(), graph.snapshot().digest())
            }
        }
        assertEquals(original, graph.readPlans().pendingCompletion(thread, "ship"))
    }

    @Test fun directDoneSupersedesTheReportWithoutGivingTheReporterCreditOnBothWritePaths() = runTest {
        for (decider in listOf(owner, adder)) for (submitReport in listOf(false, true)) {
            val database = WorkspaceTestDatabase()
            val graph = WorkspaceGraph.open(database)
            val original = graph.expiringReport()
            val held = graph.readPlans()
            val commitment = held.items.getValue(thread to "ship").commitment
            val current = assertNotNull(held.plan(thread)?.item("ship"))
            val file = "src/reviewed.kt"
            val patch = PlanPatch(listOf(PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Direct result", listOf(file)))))
            val applied = graph.writePlan(thread, patch, decider, held.revision, expiry - 1, contextOwner = owner,
                reviewPayload = nextCredit.takeIf { submitReport }, reviewExpiresAt = (2 * expiry).takeIf { submitReport },
                expectedItemRevision = current.revision.takeIf { submitReport })
            assertEquals(emptyList(), applied.refused)
            assertNull(applied.completionReview)

            val after = WorkspaceGraph.open(database).readPlans()
            val reviewed = after.reviews(thread).single()
            assertEquals(original.copy(state = PlanReviewState.Superseded, resolution = PlanReviewResolution(decider, expiry - 1)), reviewed)
            assertNull(after.pendingCompletion(thread, "ship"))
            assertEquals(commitment, after.items.getValue(thread to "ship").commitment)
            val item = after.plan(thread)?.item("ship")
            assertEquals(PlanStatus.Done, item?.status)
            assertEquals(PlanCompletion("Direct result", listOf(file), decider, expiry - 1), item?.completion)

            val decision = after.snapshot.all<Decides>().single { (id, decision) ->
                held.snapshot[id] == null && decision.choice == commitment && decision.stance == Stance.ADOPT
            }.second
            val record = after.snapshot[decision.considered.single()] as Record
            assertEquals("Direct result", record.content)
            assertEquals(decider, PlanData.people(after.snapshot)[record.source])
        }
    }

    private fun importedReport(context: BoardActor?): PlanHistory {
        val plan = WorkPlan(thread, "Release", items = listOf(PlanItem("ship", "Ship", status = PlanStatus.Doing, by = agent)),
            createdBy = adder, createdAt = 10, updatedAt = 20)
        val review = PlanCompletionReview("open", "ship", PlanCompletion("Ready", emptyList(), agent, 20))
        return PlanHistory(plan, PlanPolicy.ContextOwnerOrAdder, context, reviews = listOf(review))
    }

    @Test fun aGovernedImportWithAnUnknownAdderReservesApprovalForTheCurrentOwner() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val row = importedReport(owner)
        graph.importPlanHistory(listOf(row), graph.snapshot().revision, 100)
        val reopened = WorkspaceGraph.open(database)
        val read = reopened.readPlans()
        val document = assertNotNull(PlanData.document(read.snapshot, thread)).third
        assertTrue("ship" in document.adders)
        assertNull(read.adder(thread, "ship"))
        val creditor = (read.snapshot[read.items.getValue(thread to "ship").commitment] as Commits).creditor
        assertEquals(owner, PlanData.members(read.snapshot).single { it.id == creditor }.actor)
        assertFailsWith<IllegalArgumentException> { reopened.decide("open", adder) }
        val newOwner = owner.copy(name = "Next owner", principal = "next-owner")
        assertEquals(PlanReviewState.Approved, reopened.decide("open", newOwner, context = newOwner).completionReview?.state)
    }

    @Test fun aLaterExactImportCanSupplyAnUnknownAdderAndCannotReplaceKnownAttribution() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val row = importedReport(null)
        graph.importPlanHistory(listOf(row), graph.snapshot().revision, 100)
        val before = graph.readPlans()
        val commitment = before.items.getValue(thread to "ship").commitment
        val owed = before.snapshot[commitment] as Commits
        assertEquals(Store.ENGINE, owed.creditor)
        val added = adder.copy(name = "Named adder", principal = "named-adder")
        assertFailsWith<IllegalArgumentException> {
            graph.decidePlanCompletion(thread, "open", PlanReviewDecision.Approve, added, before.revision, 200)
        }
        val attributed = row.copy(adders = mapOf("ship" to added))
        graph.importPlanHistory(listOf(attributed), before.revision, 101)
        val reopened = WorkspaceGraph.open(database)
        val current = reopened.readPlans()
        assertEquals(added, current.adder(thread, "ship"))
        assertEquals(before.reviews(thread), current.reviews(thread))
        assertEquals(commitment, current.items.getValue(thread to "ship").commitment)
        assertEquals(owed, current.snapshot[commitment])
        reopened.importPlanHistory(listOf(attributed), current.revision, 102)
        assertFailsWith<IllegalArgumentException> {
            reopened.importPlanHistory(listOf(attributed.copy(adders = mapOf("ship" to stranger))), current.revision, 103)
        }
        assertEquals(current.snapshot.digest(), reopened.snapshot().digest())
        val approved = reopened.decidePlanCompletion(thread, "open", PlanReviewDecision.Approve, added, current.revision, 200)
        assertEquals(PlanReviewState.Approved, approved.completionReview?.state)
        assertEquals(agent, approved.completionReview?.report?.by)
    }

    @Test fun aDefaultPolicyImportKeepsTheCreatorAsTheCreditorWhenHistoryHasNoAdder() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val row = importedReport(null).copy(policy = PlanPolicy.Default, reviews = emptyList())
        graph.importPlanHistory(listOf(row), graph.snapshot().revision, 100)
        val read = graph.readPlans()
        val commitment = read.items.getValue(thread to "ship").commitment
        val creditor = (read.snapshot[commitment] as Commits).creditor
        assertEquals(adder, PlanData.members(read.snapshot).single { it.id == creditor }.actor)
        assertFalse("ship" in assertNotNull(PlanData.document(read.snapshot, thread)).third.adders)
    }

    @Test fun terminalDecisionsReplayForAuthorizedCallersWithoutWriting() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        val first = graph.createReport()
        val returned = graph.decide(first.id, owner, decision = PlanReviewDecision.Return, note = "Add a check")
        val returnRevision = graph.snapshot().revision
        assertEquals(PlanReviewState.Returned, returned.completionReview?.state)
        assertEquals(returned, graph.decide(first.id, owner, decision = PlanReviewDecision.Return, note = "Add a check"))
        assertFailsWith<IllegalArgumentException> { graph.decide(first.id, owner, decision = PlanReviewDecision.Return, note = "Different") }
        assertFailsWith<IllegalArgumentException> { graph.decide(first.id, owner) }
        assertEquals(returnRevision, graph.snapshot().revision)

        graph.write(agent, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Revised")))
        val second = assertNotNull(graph.readPlans().pendingCompletion(thread, "ship"))
        val expected = graph.snapshot().revision
        val accepted = graph.decide(second.id, owner)
        assertEquals(PlanReviewState.Approved, accepted.completionReview?.state)
        assertEquals(accepted, graph.decide(second.id, owner))
        graph.write(owner, PlanOp.Add("Later", "later"))
        val reopened = WorkspaceGraph.open(database)
        val after = reopened.snapshot().revision
        assertFailsWith<IllegalArgumentException> { reopened.decide(second.id, stranger) }
        assertFailsWith<IllegalArgumentException> {
            reopened.decide(second.id, owner, decision = PlanReviewDecision.Return, note = "Too late")
        }
        val newOwner = owner.copy(name = "New owner", principal = "new-owner")
        val replay = reopened.decidePlanCompletion(thread, second.id, PlanReviewDecision.Approve, newOwner, expected, 300, newOwner)
        assertEquals(accepted.completionReview, replay.completionReview)
        assertNotNull(replay.plan.item("later"))
        assertEquals(after, reopened.snapshot().revision)
        assertTrue(PlanData.members(reopened.snapshot()).none { it.principal == newOwner.principal })
    }

    @Test fun editingAPendingReportKeepsTheFirstReportersCredit() = runTest {
        val graph = WorkspaceGraph.open(WorkspaceTestDatabase())
        val reporter = agent.copy(principal = agent.session)
        val attribution = JsonObject(mapOf("credit" to JsonPrimitive("first")))
        val revisedPayload = JsonObject(attribution + ("detail" to JsonPrimitive("revised")))
        graph.write(adder, PlanOp.Add("Ship", "ship", refs = listOf("skill:first")))
        graph.write(reporter, PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("First")), payload = attribution)
        val first = assertNotNull(graph.readPlans().pendingCompletion(thread, "ship"))
        graph.write(owner, PlanOp.Update("ship", refs = listOf("skill:another")))
        graph.write(reporter.copy(name = "Renamed"), PlanOp.Status("ship", PlanStatus.Done, result = PlanCompletionReport("Revised")),
            payload = revisedPayload)
        val read = graph.readPlans()
        val replacement = assertNotNull(read.pendingCompletion(thread, "ship"))
        assertEquals(first.id, replacement.id)
        assertEquals(reporter, replacement.report.by)
        assertEquals("Revised", replacement.report.summary)
        assertEquals(first.creditRefs, replacement.creditRefs)
        assertEquals(listOf("skill:first"), replacement.creditRefs)
        assertEquals(revisedPayload, replacement.payload)
        assertEquals(first.workLogs, replacement.workLogs)
        assertNull(read.plan(thread)?.item("ship")?.completion)
        val approved = assertNotNull(graph.decide(first.id, owner).completionReview)
        assertEquals(owner, approved.resolution?.by)
        assertEquals(reporter, approved.report.by)
        assertEquals(replacement.creditRefs, approved.creditRefs)
        assertEquals(replacement.payload, approved.payload)
        assertEquals(approved.report, graph.readPlans().plan(thread)?.item("ship")?.completion)
    }

    @Test fun aRefusedOpLeavesNoTraceWhileTheOtherOpsOfAnExistingPlanApply() = runTest {
        val database = WorkspaceTestDatabase()
        val graph = WorkspaceGraph.open(database)
        graph.write(owner, PlanOp.Add("Existing", "existing"))
        val before = graph.readPlans()
        val applied = graph.writePlan(thread, PlanPatch(listOf(
            PlanOp.Add("Still applies", "applied"), PlanOp.Status("missing", PlanStatus.Done),
        )), owner, before.revision, 200, contextOwner = owner)
        assertEquals("missing", applied.refused.single().item)
        assertNotNull(applied.plan.item("applied"))
        assertNotEquals(before.revision, graph.snapshot().revision)
        val reopened = assertNotNull(WorkspaceGraph.open(database).readPlans().plan(thread))
        assertEquals(setOf("existing", "applied"), reopened.items.map { it.id }.toSet())

        val held = graph.readPlans()
        val refused = graph.writePlan(thread, PlanPatch(listOf(PlanOp.Status("missing", PlanStatus.Done)), requestId = "retry"),
            owner, held.revision, 300, contextOwner = owner)
        assertEquals("missing", refused.refused.single().item)
        assertEquals(held.plan(thread), refused.plan)
        assertEquals(held.revision, graph.snapshot().revision)
        assertNotNull(graph.write(owner, PlanOp.Add("Retry", "published"), request = "retry").plan.item("published"))

        val unborn = graph.snapshot().revision
        val fresh = graph.writePlan("fresh-plan", PlanPatch(listOf(
            PlanOp.Add("Never created", "unpublished"), PlanOp.Status("missing", PlanStatus.Done),
        ), "Fresh"), owner, unborn, 400, PlanPolicy.ContextOwnerOrAdder, owner)
        assertEquals("missing", fresh.refused.single().item)
        assertEquals(unborn, graph.snapshot().revision)
        assertNull(WorkspaceGraph.open(database).readPlans().plan("fresh-plan"))
    }
}
