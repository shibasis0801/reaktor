package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.isSet
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LivenessTest {
    private val project = Project()
    private val client = project.actor("client")
    private val agent = project.actor("agent", ActorRole.AGENT)
    private val arbiter = project.actor("arbiter")
    private val done = project.flag("done")
    private val work = Terms(debtor = agent.actor, creditor = client.actor, consequent = done.second, deadline = 50, heartbeat = 10)
    private val reactor = project.graph.reactor

    @Test
    fun aLapsedHeartbeatFlagsTheCommitmentAndAReportClearsIt() {
        val c = client.agree(work, agent)
        reactor.tick(15)
        assertTrue(project.commitment(c).atRisk)
        agent.report(c, "halfway", 16).admitted()
        assertFalse(project.commitment(c).atRisk)
        reactor.tick(20)
        assertFalse(project.commitment(c).atRisk)
    }

    @Test
    fun aMissedDeadlineViolatesAndEscalatesToTheCreditor() {
        val c = client.agree(work.copy(heartbeat = NEVER), agent)
        reactor.tick(51)
        assertEquals(State.VIOLATED, project.state(c))
        assertEquals(setOf(client.actor), project.commitment(c).escalation?.to)
    }

    @Test
    fun reviewPausesTheDebtorsClockAndALapsedReviewGoesToTheArbiter() {
        val c = client.agree(work.copy(heartbeat = NEVER, creditorDecides = true, review = 20, arbiter = arbiter.actor), agent)
        agent.report(c, "delivered", 40).admitted()
        reactor.tick(55)
        assertEquals(State.ACTIVE, project.state(c))
        assertNull(project.commitment(c).escalation)
        reactor.tick(61)
        assertEquals(State.ACTIVE, project.state(c))
        assertEquals(setOf(arbiter.actor), project.commitment(c).escalation?.to)
    }

    @Test
    fun deemedAcceptanceDischargesAfterTheReviewWindow() {
        val c = client.agree(work.copy(heartbeat = NEVER, creditorDecides = true, review = 5, deemedAccepted = true), agent)
        agent.report(c, "delivered", 40).admitted()
        reactor.tick(46)
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun anUnbrokenStandingCommitmentDischargesAtItsHorizon() {
        val safe = project.flag("site is safe", true).second
        val c = client.agree(Terms(debtor = agent.actor, creditor = client.actor, consequent = safe, temporal = Temporal.MAINTAIN, deadline = 30), agent)
        reactor.tick(29)
        assertEquals(State.ACTIVE, project.state(c))
        reactor.tick(30)
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun anUndecidedHorizonArmsNoTimerUntilEvidenceArrives() {
        val (flag, _) = project.flag("inspected")
        val safe = project.proposition("site is safe", query = QueryExpr.AnyOf(listOf(QueryExpr.Const(Truth.UNKNOWN), isSet(flag))))
        val c = client.agree(Terms(debtor = agent.actor, creditor = client.actor, consequent = safe, temporal = Temporal.MAINTAIN, deadline = 30), agent)
        assertEquals(30L, reactor.nextDue(29))
        reactor.tick(30)
        assertEquals(State.ACTIVE, project.state(c))
        assertNull(reactor.nextDue(31))
    }

    @Test
    fun evidenceAfterTheHorizonDischargesTheStandingCommitment() {
        val (flag, _) = project.flag("inspected")
        val safe = project.proposition("site is safe", query = QueryExpr.AnyOf(listOf(QueryExpr.Const(Truth.UNKNOWN), isSet(flag))))
        val c = client.agree(Terms(debtor = agent.actor, creditor = client.actor, consequent = safe, temporal = Temporal.MAINTAIN, deadline = 30), agent)
        reactor.tick(30)
        project.engine.set(flag, true, 40).admitted()
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun revokingAGrantPutsItsCommitmentsAtRiskAndTellsGrantorAndCreditor() {
        val c = client.agree(work, agent)
        project.engine.revoke(agent.grant, 5).admitted()
        assertTrue(project.commitment(c).atRisk)
        assertEquals(setOf(Store.ENGINE, client.actor), project.commitment(c).escalation?.to)
    }

    @Test
    fun aWatchWakesOnlyWhenAWatchedPredicateChanges() {
        val woken = mutableListOf<Set<WorkId>>()
        val (permit, _) = project.flag("permit")
        val other = project.element("other", 0, Files, "Subject")
        project.graph.store.watch(setOf(permit)) { _, touched -> woken += touched }
        project.engine.set(other, 1, 2).admitted()
        project.engine.set(permit, true, 3).admitted()
        assertEquals(listOf(setOf(permit)), woken)
    }

    @OptIn(InternalV3Api::class)
    @Test
    fun simultaneousGrantExpiryAndHeartbeatLapseSettledWithoutStaleRefusal() {
        val staged = StagedJournal(publication = 1L)
        val project = Project(journal = staged)
        val owner = project.actor("owner")
        val expiring = project.actor("expiring", ActorRole.AGENT, expiry = 12)
        val goal = project.flag("goal").second
        val commitment = owner.agree(
            Terms(debtor = expiring.actor, creditor = owner.actor, consequent = goal, deadline = 100, heartbeat = 10),
            expiring,
        )
        project.graph.tick(12)
        assertNull(staged.refusal)
        assertTrue(project.commitment(commitment).atRisk)
    }

    @OptIn(InternalV3Api::class)
    @Test
    fun aJournaledHeartbeatAdvancesNextDueInsteadOfSpinningInThePast() {
        val c = client.agree(work, agent)
        assertEquals(12L, reactor.nextDue(0))
        agent.heartbeat(c, 8L).admitted()
        reactor.tick(12)
        assertFalse(project.commitment(c).atRisk)
        assertEquals(19L, reactor.nextDue(12))
    }
}
