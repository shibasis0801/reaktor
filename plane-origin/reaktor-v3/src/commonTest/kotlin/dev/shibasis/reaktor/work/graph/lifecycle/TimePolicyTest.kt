@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.DAY
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.capability
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.percentPlanComplete
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.retrospective
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.transact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimePolicyTest {
    private var now = 1L
    private val journal = MemoryJournal()
    private val project = Project(journal = journal, clock = { now })
    private val owner = project.actor("owner")
    private val worker = project.actor("worker")
    private val done = project.flag("done")
    private val work = Terms(worker.actor, owner.actor, done.second, deadline = 10)

    @Test
    fun engineTimeRejectsInventedFutureAndBackdatedGrantUse() {
        val expiring = project.actor("short", expiry = 8)
        val id = owner.agree(work, worker, NEVER)
        worker.report(id, "progress", NEVER).admitted()
        assertEquals(1L, project.snapshot.all<Record>().single().second.at)
        assertEquals(1L, project.graph.store.observedTime)
        now = 8
        assertEquals(Clause.AUTHORITY, expiring.set(done.first, true, 0).refusal().clause)
        project.graph.tick(NEVER)
        assertEquals(State.ACTIVE, project.state(id))
        val restored = Store(initial = Store.replay(journal.entries()), clock = { now })
        now = 0
        assertEquals(8L, restored.clock())
        assertEquals(8L, restored.view(NEVER).now)
        assertEquals(Clause.AUTHORITY, WorkGraph(restored).party(expiring.actor, expiring.grant)
            .set(done.first, true, 0).refusal().clause)
    }

    @Test
    fun untrustedPartiesCannotMoveTheLogicalClockWithoutAScheduler() {
        val graph = Project(clock = null)
        val party = graph.actor("writer")
        val target = graph.element("value", 0)
        graph.graph.tick(4)
        party.set(target, 1, NEVER).admitted()
        assertEquals(4L, graph.graph.store.observedTime)
        assertEquals(4L, graph.snapshot.transitions().last().at)
    }

    @Test
    fun expiringAuthorityWakesExactlyOnceIncludingAcrossRestart() {
        val expiring = project.actor("expiring", expiry = 4)
        val id = owner.agree(work.copy(debtor = expiring.actor), expiring)
        assertEquals(4L, project.graph.nextDue(1))
        now = 4
        project.graph.tick(1)
        assertTrue(project.commitment(id).atRisk)
        val restored = WorkGraph(Store(initial = Store.replay(journal.entries()), clock = { now }))
        assertEquals(11L, restored.nextDue(4))
        assertEquals(project.graph.nextDue(4), restored.nextDue(4))
    }

    @Test
    fun proposalsBlockedAndActiveWorkExpireOnlyAfterTheInclusiveDeadline() {
        val pending = owner.propose(work, 1).admitted()
        val blocked = owner.agree(work.copy(antecedent = project.flag("gate").second), worker)
        val active = owner.agree(work, worker)
        assertEquals(11L, project.graph.nextDue(1))
        now = 10
        project.graph.tick(10)
        assertEquals(State.CONDITIONAL, project.state(blocked))
        assertEquals(State.PROPOSED, project.state(pending))
        val restarted = WorkGraph(Store(initial = Snapshot.of(project.snapshot.image()), clock = { now }))
        now = 11
        worker.commit(pending, 1).refusal()
        project.graph.tick(0)
        restarted.tick(0)
        assertEquals(State.DECLINED, project.state(pending))
        assertEquals(State.VIOLATED, project.state(blocked))
        assertEquals(State.VIOLATED, project.state(active))
        assertEquals(project.snapshot.digest(), restarted.store.snapshot().digest())
        assertNull(project.graph.nextDue(11))
    }

    @Test
    fun maintenanceRequiresPositiveEvidenceEvenOnRelease() {
        val unknown = project.proposition("safe", query = QueryExpr.Const(Truth.UNKNOWN))
        val terms = work.copy(temporal = Temporal.MAINTAIN, consequent = unknown)
        val standing = owner.agree(terms.copy(deadline = NEVER), worker)
        val finite = owner.agree(terms, worker)
        now = 10
        project.graph.tick(10)
        assertTrue(project.commitment(finite).atRisk)
        assertEquals(setOf(owner.actor), project.commitment(finite).escalation?.to)
        assertNull(project.graph.nextDue(10))
        owner.release(standing, 10).admitted()
        assertEquals(State.RELEASED, project.state(standing))
    }

    @Test
    fun reviewPausesHeartbeatAndUsesANonzeroSaturatingWindow() {
        val terms = work.copy(heartbeat = 2, review = 0, creditorDecides = true, deemedAccepted = true)
        val id = owner.agree(terms, worker)
        now = 2
        worker.report(id, "delivery", 0).admitted()
        worker.heartbeat(id, 2).refusal()
        assertEquals(3 + DAY, project.graph.nextDue(2))
        now = 2 + DAY
        project.graph.tick(0)
        assertFalse(project.commitment(id).atRisk)
        assertTrue(project.commitment(id).inReview)
        now++
        project.graph.tick(0)
        assertEquals(State.DISCHARGED, project.state(id))
        val paused = Commits(terms.copy(deadline = NEVER - 1), worker.grant, owner.actor, project.scope,
            inReview = true, reviewSince = 1)
        assertEquals(NEVER, paused.resumeAfterReview(10).terms.deadline)
    }

    @Test
    fun onlyJournaledRenewalsChangeLivenessWithoutInvalidatingContent() {
        val id = owner.agree(work.copy(heartbeat = 3, deadline = NEVER), worker)
        val written = project.snapshot.lastWrite(id.predicate)
        var wakes = 0
        project.graph.store.watch(setOf(id)) { _, _ -> wakes++ }
        now = 3
        owner.heartbeat(id, 3).refusal()
        val weak = project.engine.grant(worker.actor, setOf(Right.RESERVE), project.scope, 3).admitted()
        project.graph.party(worker.actor, weak).heartbeat(id, 3).refusal()
        worker.heartbeat(id, NEVER).admitted()
        assertEquals(0, wakes)
        assertEquals(written, project.snapshot.lastWrite(id.predicate))
        assertTrue(journal.entries().last().writes.isEmpty())
        assertEquals(listOf(id), journal.entries().last().renewed)
        now = 6
        owner.submit(6) { Patch("heartbeat", commitment = id) }.admitted()
        assertEquals(3L, project.graph.liveness.lastReport(id))
        val restarted = WorkGraph(Store(initial = Store.replay(journal.entries()), clock = { now }))
        assertEquals(7L, restarted.nextDue(6))
        project.graph.liveness.renew(id, NEVER)
        now = 7
        project.graph.tick(7)
        restarted.tick(7)
        assertTrue(project.commitment(id).atRisk)
        assertEquals(project.snapshot.digest(), restarted.store.snapshot().digest())
    }

    @Test
    fun relinquishingALeasePreservesDomainDataAndInvalidatesEarlierProofs() {
        val wall = project.element("wall", listOf(12, 34))
        val id = owner.agree(work.copy(lease = setOf(wall)), worker)
        val extent = project.extent(wall)
        val revision = project.snapshot.lastWrite(wall.predicate)
        now = 5
        project.engine.lapseClaim(id, 5, 0).admitted()
        assertEquals(extent, project.extent(wall))
        assertTrue(project.snapshot.lastWrite(wall.predicate) > revision)
        assertNull(project.snapshot.leaseHolder(wall))
        assertEquals(State.PROPOSED, project.state(id))
    }

    @Test
    fun aLateCancellationCannotEraseAMissFromTheScore() {
        val early = owner.agree(work, worker)
        val late = owner.agree(work, worker)
        worker.cancel(early, "rescheduled", 1).admitted()
        now = 11
        worker.transact("cancel", 0) { cancel(late, "late") }.second.admitted()
        assertEquals(1.0 / 3, project.snapshot.capability(worker.actor, setOf(owner.actor)))
        assertEquals(listOf(late), project.snapshot.retrospective(project.scope, 11).violated)
        assertEquals(0.0, project.snapshot.percentPlanComplete(0, 12).values.single())
    }
}
