@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Decides
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.offer
import dev.shibasis.reaktor.work.graph.requireAdmitted
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class WorkspacePlansEngineTest {
    private val origin = BoardActor(BoardActorKind.Person, "Owner")
    private val worker = BoardActor(BoardActorKind.Agent, "Worker", session = "codex:worker", agent = "agent:codex:worker")
    private val other = BoardActor(BoardActorKind.Agent, "Other", session = "codex:other", agent = "agent:codex:other")
    private val thread = "claude:plan"

    private fun WorkGraph.assertVerbRefused(verb: () -> Outcome) {
        assertFailsWith<Refusal> { savepoint { verb().requireAdmitted() } }
    }

    @Test fun aPlanIndexReadsOnlyItsCapturedRevisionAndKeysItemsByThread() = fixture { directory ->
        WorkspaceGraphOwner.openWorkspace(directory).use { owner ->
            WorkspacePlans(directory.resolve("plans"), workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "First plan", ops = listOf(
                    PlanOp.Add("Area", key = "area", kind = PlanKind.Component),
                    PlanOp.Add("Start", key = "start", parent = "area"),
                    PlanOp.Add("Finish", key = "finish", parent = "area", after = listOf("start")),
                )), origin).accepted()
                val otherThread = "codex:plan"
                store.write(otherThread, PlanPatch(title = "Other plan", ops = listOf(
                    PlanOp.Add("Finish", key = "finish"),
                )), origin).accepted()

                val before = owner.graph.readPlans()
                store.write(thread, PlanPatch(ops = listOf(PlanOp.Disconnect("start", "finish"))), origin).accepted()
                val after = owner.graph.readPlans()

                assertTrue(after.revision > before.revision)
                assertEquals(after.revision, owner.graph.changes.value.revision)
                val first = before.items.getValue(thread to "finish")
                val second = before.items.getValue(otherThread to "finish")
                assertEquals("area", first.parent)
                assertEquals(listOf("start"), first.prerequisites)
                assertNull(second.parent)
                assertTrue(second.prerequisites.isEmpty())
                assertTrue(first.commitment != second.commitment)
                assertIs<Commits>(before.snapshot[first.commitment])
                assertEquals(first.copy(prerequisites = emptyList()), after.items.getValue(thread to "finish"))
            }
        }
    }

    @Test fun aBlockedClaimIsConditionalAndActivatesAfterThePrerequisite() = fixture { directory ->
        val plans = directory.resolve("plans")
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(
                    PlanOp.Add("First", key = "first"), PlanOp.Add("Second", key = "second", after = listOf("first")),
                )), origin).accepted()
                assertEquals(PlanStatus.Doing, store.write(thread, patch("second", PlanStatus.Doing), worker).accepted().item("second")?.status)
                val snapshot = owner.graph.snapshot()
                val id = PlanData.document(snapshot, thread)!!.third.entries.getValue("second").commitment
                assertEquals(State.CONDITIONAL, (snapshot[id] as Commits).state)
                store.write(thread, patch("first", PlanStatus.Done), origin).accepted()
                assertEquals(State.ACTIVE, (owner.graph.snapshot()[id] as Commits).state)
            }
        }
    }

    @Test fun anAwardedDebtorReportsAndTheCreditorDecides() = fixture { directory ->
        val plans = directory.resolve("plans")
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("First", key = "first"))), origin).accepted()
                val claim = store.write(thread, patch("first", PlanStatus.Doing), worker).accepted()
                assertEquals(PlanStatus.Doing, claim.item("first")?.status)
                assertEquals(worker, claim.item("first")?.holder)
                assertContains(store.write(thread, patch("first", PlanStatus.Doing), other).refused.single().reason, "in progress by Worker")
                val before = owner.graph.snapshot()
                val entry = PlanData.document(before, thread)!!.third.entries.getValue("first")
                val id = entry.commitment
                val owed = before[id] as Commits
                val authority = assertNotNull(owed.terms.standingAward)
                val grant = assertIs<Grants>(before[authority])
                val award = before.all<Decides>().single { (_, decision) -> decision.choice == id }.second
                assertEquals(owed.creditor, grant.grantor)
                assertEquals(setOf(Right.DECIDE), grant.rights)
                assertEquals(grant.grantee, award.decider)
                assertEquals(Stance.ADOPT, award.stance)
                assertEquals(State.DECLINED, (before[assertNotNull(owed.respondsTo)] as Commits).state)
                assertEquals(listOf("propose", "decide", "commit"), before.transitions().filter { it.commitment == id }.map { it.verb }.toList())
                assertTrue(store.write(thread, patch("first", PlanStatus.Done), other).refused.isNotEmpty())
                val review = store.write(thread, patch("first", PlanStatus.Done), worker).accepted().item("first")!!
                assertEquals(PlanStatus.Doing, review.status)
                assertNull(review.completion)
                val reported = owner.graph.snapshot()
                assertTrue((reported[id] as Commits).inReview)
                val report = reported.transitions().single { it.commitment == id && it.verb == "report" }
                val evidence = assertIs<Record>(reported[report.cites.single()])
                assertEquals("marked Done by Worker", evidence.content)
                assertEquals(owed.debtor, evidence.source)
                assertFalse(dev.shibasis.reaktor.work.graph.View(reported, evidence.at).actsFor(grant.grantee, owed.creditor))
                assertEquals(PlanStatus.Done, store.write(thread, patch("first", PlanStatus.Done), origin).accepted().item("first")?.status)
                val done = owner.graph.snapshot()
                assertEquals(State.DISCHARGED, (done[id] as Commits).state)
                assertTrue(done.all<Decides>().any { (_, decision) -> decision.choice == id && decision.decider == owed.creditor })
            }
        }
    }

    @Test fun deliveryClosesTheWorkWindowAndLeavesTheReviewForItsCreditor() = fixture { directory ->
        val plans = directory.resolve("plans")
        var now = 10L
        WorkspacePlans(plans, clock = { now }).use { store ->
            store.write(thread, PlanPatch(title = "Work", ops = listOf(
                PlanOp.Add("First", key = "first", refs = listOf("file:shared.kt")),
                PlanOp.Add("Second", key = "second", refs = listOf("file:shared.kt")),
            )), origin).accepted()
            store.write(thread, patch("first", PlanStatus.Doing), worker).accepted()
            now = 20
            val report = store.write(thread, patch("first", PlanStatus.Done), worker).accepted().item("first")!!
            assertEquals(PlanStatus.Doing, report.status)
            assertNull(report.lease)
            assertEquals(listOf(PlanWorkLog("codex:worker", 10, 20)), report.workLogs)
            store.write(thread, PlanPatch(ops = listOf(PlanOp.Update("first", title = "In review"))), origin).accepted()
            assertContains(store.write(thread, patch("first", PlanStatus.Dropped), other).refused.single().reason, "in progress by Worker")
            assertEquals(emptyList(), store.release(worker.agent!!, "Session ended"))
            assertEquals("second", store.next(thread, other) { error("No profile is configured") }.candidate?.item?.id)
        }
        now += PlanLease.DurationMillis * 2
        WorkspacePlans(plans, clock = { now }).use { reopened ->
            val pending = reopened.read(thread).plan.item("first")!!
            assertEquals(PlanStatus.Doing, pending.status)
            assertEquals(listOf(PlanWorkLog("codex:worker", 10, 20)), pending.workLogs)
            assertEquals(PlanStatus.Done, reopened.write(thread, patch("first", PlanStatus.Done), origin).accepted().item("first")?.status)
        }
    }

    @Test fun aStandingAwardCannotChangeTheTermsOrAcceptAReportForACreditor() = fixture { directory ->
        val plans = directory.resolve("plans")
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("First", key = "first"))), origin).accepted()
                store.write(thread, PlanPatch(message = "Joined"), worker).accepted()
                kotlinx.coroutines.runBlocking {
                    owner.graph.edit { graph ->
                        val at = graph.store.snapshot()
                        val call = PlanData.document(at, thread)!!.third.entries.getValue("first").commitment
                        val owed = at[call] as Commits
                        val grantId = assertNotNull(owed.terms.standingAward)
                        val grant = at[grantId] as Grants
                        val steward = graph.party(grant.grantee, grantId)
                        val member = PlanData.members(at).single { it.actor == worker }
                        val access = graph.engine.grant(member.id, setOf(Right.WRITE), owed.scope, 10)
                        assertIs<Outcome.Admitted>(access.second)
                        val debtor = graph.party(member.id, access.first)
                        val bad = debtor.offer(call, owed.terms.copy(deadline = 100), 10)
                        assertIs<Outcome.Admitted>(bad.second)
                        graph.assertVerbRefused { steward.decide(bad.first, Stance.ADOPT, 10).second }
                        graph.assertVerbRefused { steward.commit(bad.first, 10) }
                        graph.assertVerbRefused { steward.decide(call, Stance.PERMIT, 10, party = member.id).second }
                        assertEquals(State.PROPOSED, (graph.store.snapshot()[call] as Commits).state)
                    }
                }
                store.write(thread, patch("first", PlanStatus.Doing), worker).accepted()
                store.write(thread, patch("first", PlanStatus.Done), worker).accepted()
                kotlinx.coroutines.runBlocking {
                    owner.graph.edit { graph ->
                        val at = graph.store.snapshot()
                        val claim = PlanData.document(at, thread)!!.third.entries.getValue("first").commitment
                        val owed = at[claim] as Commits
                        val grantId = assertNotNull(owed.terms.standingAward)
                        val grant = at[grantId] as Grants
                        val steward = graph.party(grant.grantee, grantId)
                        graph.assertVerbRefused { steward.decide(claim, Stance.ADOPT, 11).second }
                        graph.assertVerbRefused { steward.releaseUnderStandingTerms(claim, "Unneeded", 11) }
                        assertTrue((graph.store.snapshot()[claim] as Commits).inReview)
                    }
                }
            }
        }
    }

    @Test fun anExpiredClaimReturnsTheSameObligationToTheCreditorsQueue() = fixture { directory ->
        val plans = directory.resolve("plans")
        var now = 100L
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans, { now }).use { owner ->
            WorkspacePlans(plans, clock = { now }, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("First", key = "first"))), origin).accepted()
                val taken = store.write(thread, patch("first", PlanStatus.Doing), worker).accepted().item("first")!!
                val snapshot = owner.graph.snapshot()
                val id = PlanData.document(snapshot, thread)!!.third.entries.getValue("first").commitment
                now = assertNotNull(taken.lease).expiresAt
                val expired = store.read(thread).plan.item("first")!!
                assertEquals(PlanStatus.Todo, expired.status)
                assertNull(expired.lease)
                val current = owner.graph.snapshot()
                assertEquals(id, PlanData.document(current, thread)!!.third.entries.getValue("first").commitment)
                assertEquals(State.PROPOSED, (current[id] as Commits).state)
                assertNull((current[id] as Commits).debtor)
            }
        }
    }

    @Test fun aRepostPreservesTheCreditorAndRequiresFreshEvidence() = fixture { directory ->
        val plans = directory.resolve("plans")
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("First", key = "first"))), origin).accepted()
                val report = PlanOp.Status("first", PlanStatus.Done, result = PlanCompletionReport("Delivered once"))
                store.write(thread, PlanPatch(ops = listOf(report)), origin).accepted()
                val initial = owner.graph.snapshot()
                val closed = PlanData.document(initial, thread)!!.third.entries.getValue("first").commitment
                assertEquals(State.DISCHARGED, (initial[closed] as Commits).state)
                store.write(thread, patch("first", PlanStatus.Todo), worker).accepted()
                val reposted = owner.graph.snapshot()
                val next = PlanData.document(reposted, thread)!!.third.entries.getValue("first").commitment
                assertNotEquals(closed, next)
                assertEquals(State.DISCHARGED, (reposted[closed] as Commits).state)
                assertEquals((reposted[closed] as Commits).creditor, (reposted[next] as Commits).creditor)
                assertEquals(worker, PlanData.people(reposted)[(reposted[next] as Commits).proposer])
                val entry = PlanData.document(reposted, thread)!!.third.entries.getValue("first")
                assertEquals(Truth.UNKNOWN, dev.shibasis.reaktor.work.graph.View(reposted, 1L).truth(entry.delivered))
                assertEquals(PlanStatus.Todo, store.read(thread).plan.item("first")!!.status)
                val finished = store.write(thread, patch("first", PlanStatus.Done), origin).accepted().item("first")!!
                assertEquals(PlanStatus.Done, finished.status)
                assertEquals("Delivered once", finished.completion?.summary)
            }
        }
    }

    @Test fun aPermittedWriterDropsAnActiveClaimAndKeepsItsReason() = fixture { directory ->
        val plans = directory.resolve("plans")
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, workGraph = owner.graph).use { store ->
                store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("First", key = "first"))), origin).accepted()
                store.write(thread, patch("first", PlanStatus.Doing), worker).accepted()
                val drop = PlanPatch(ops = listOf(PlanOp.Status("first", PlanStatus.Dropped, reason = "Unneeded")))
                assertContains(store.write(thread, drop, other).refused.single().reason, "in progress by Worker")
                val item = store.write(thread, drop, worker).accepted().item("first")!!
                assertEquals(PlanStatus.Dropped, item.status)
                assertEquals("Unneeded", item.reason)
                val at = owner.graph.snapshot()
                val id = PlanData.document(at, thread)!!.third.entries.getValue("first").commitment
                assertEquals(State.RELEASED, (at[id] as Commits).state)
                assertEquals("Unneeded", (at[id] as Commits).reason)
                val release = at.transitions().last { it.commitment == id }
                assertEquals("release", release.verb)
                assertEquals(worker, PlanData.people(at)[release.actor])
            }
        }
    }

    @Test fun competingWritersRefuseStaleItemsAndIdenticalRequestsReturnTheRecordedRevision() = fixture { directory ->
        WorkspacePlans(directory.resolve("plans")).use { store ->
            val start = store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("One", key = "one"))), origin).accepted()
            val writers = Executors.newFixedThreadPool(2)
            val go = CountDownLatch(1)
            try {
                val ready = CountDownLatch(2)
                val futures = listOf(worker, other).map { by ->
                    val patch = PlanPatch(ops = listOf(PlanOp.Update("one", title = by.name)), base = start.revision, requestId = "write-once")
                    writers.submit<Triple<BoardActor, PlanPatch, PlanApplied>> {
                        ready.countDown()
                        check(go.await(10, TimeUnit.SECONDS))
                        Triple(by, patch, store.write(thread, patch, by))
                    }
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS))
                go.countDown()
                val results = futures.map { it.get(10, TimeUnit.SECONDS) }
                val (by, patch, result) = results.single { it.third.refused.isEmpty() }
                assertEquals(start.revision + 1, result.plan.revision)
                assertTrue(results.single { it.third.refused.isNotEmpty() }.third.refused.single().reason.contains("after the revision"))
                assertEquals(result.plan, store.write(thread, patch, by).accepted())
            } finally {
                go.countDown()
                writers.shutdownNow()
            }
        }
    }

    @Test fun aCommittedMessagePublishesTheSameRevisionOnce() = fixture { directory ->
        val plans = directory.resolve("plans")
        val deliveries = mutableListOf<Pair<Long, BoardActor>>()
        WorkspaceGraphOwner.open(directory.resolve("graph"), plans).use { owner ->
            WorkspacePlans(plans, messages = { current, _, writer ->
                val snapshot = owner.graph.snapshot()
                assertEquals(current.revision, PlanData.document(snapshot, thread)?.third?.metadata?.revision)
                deliveries += current.revision to writer
            }, workGraph = owner.graph).use { store ->
                val initial = store.write(thread, PlanPatch(title = "Work", ops = listOf(PlanOp.Add("One"))), origin).accepted()
                val published = store.changes.value
                deliveries.clear()
                val message = PlanPatch(base = initial.revision, requestId = "message-once", message = "Review is ready")
                val result = store.write(thread, message, worker).accepted()
                assertEquals(result, store.write(thread, message, worker).accepted())
                assertEquals(published + 1, store.changes.value)
                assertEquals(listOf(result.revision to worker), deliveries)
            }
        }
    }

    private fun patch(item: String, status: PlanStatus) = PlanPatch(ops = listOf(PlanOp.Status(item, status)))

    private fun PlanApplied.accepted(): WorkPlan {
        assertTrue(refused.isEmpty(), refused.joinToString { it.reason })
        return plan
    }

    private fun fixture(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("workspace-plans-engine")
        try {
            block(directory)
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }
}
