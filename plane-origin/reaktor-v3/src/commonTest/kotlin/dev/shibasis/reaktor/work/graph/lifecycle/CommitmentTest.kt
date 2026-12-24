package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.hash.contentDigest
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommitmentTest {
    private val project = Project()
    private val client = project.actor("client")
    private val builder = project.actor("builder")
    private val done = project.flag("done")
    private val work = Terms(debtor = builder.actor, creditor = client.actor, consequent = done.second, deadline = 100)

    @Test
    fun aRequestFromTheCreditorBecomesActiveWhenTheDebtorCommits() {
        val c = client.agree(work, builder)
        assertEquals(State.ACTIVE, project.state(c))
        assertEquals(builder.grant, project.commitment(c).authority)
    }

    @Test
    fun anOfferNeedsTheCreditorsConsentBeforeTheDebtorCommits() {
        val offer = builder.propose(work, 1).admitted()
        assertEquals(Clause.VALIDITY, builder.commit(offer, 2).refusal().clause)
        client.decide(offer, Stance.ADOPT, 3).admitted()
        builder.commit(offer, 4).admitted()
        assertEquals(State.ACTIVE, project.state(offer))
    }

    @Test
    fun onlyTheDebtorCommits() {
        val c = client.propose(work, 1).admitted()
        assertEquals(Clause.VALIDITY, client.commit(c, 2).refusal().clause)
    }

    @Test
    fun aConditionalCommitmentActivatesWhenItsAntecedentHolds() {
        val (permit, issued) = project.flag("permit issued")
        val c = client.agree(work.copy(antecedent = issued), builder)
        assertEquals(State.CONDITIONAL, project.state(c))
        project.engine.set(permit, true, 5).admitted()
        assertEquals(State.ACTIVE, project.state(c))
    }

    @Test
    fun anAchievementDischargesWhenItsAcceptanceQueryHolds() {
        val c = client.agree(work, builder)
        project.engine.set(done.first, true, 5).admitted()
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun aReportRecordsEvidenceAndTheWorkDischargesWhenItsQueryHolds() {
        val c = client.agree(work, builder)
        builder.report(c, "progress", 3).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        assertTrue(project.snapshot.all<Attests>().any { it.second.proposition == done.second && it.second.verdict == Truth.FAILS })
        project.engine.set(done.first, true, 4).admitted()
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun creditorOwnedAcceptanceKeepsTheDebtorFromGradingItsOwnWork() {
        val c = client.agree(work.copy(creditorDecides = true, review = 10), builder)
        project.engine.set(done.first, true, 2).admitted()
        builder.report(c, "delivered", 3).admitted()
        assertTrue(project.commitment(c).inReview)
        assertEquals(State.ACTIVE, project.state(c))
        assertEquals(Clause.VALIDITY, builder.decide(c, Stance.ADOPT, 4).refusal().clause)
        client.decide(c, Stance.ADOPT, 5).admitted()
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun aRejectionCitesDefectsAndGivesBackTheReviewTime() {
        val c = client.agree(work.copy(creditorDecides = true, review = 10), builder)
        builder.report(c, "delivered", 30).admitted()
        assertEquals(Clause.VALIDITY, client.decide(c, Stance.REJECT, 36).refusal().clause)
        val defect = client.add(Record(contentDigest("crack in bay 3"), client.actor, 36, "crack in bay 3", project.scope), 36).admitted()
        client.decide(c, Stance.REJECT, 36, considered = listOf(defect)).admitted()
        assertEquals(106, project.commitment(c).terms.deadline)
        assertTrue(!project.commitment(c).inReview)
    }

    @Test
    fun declineCancelAndReleaseCloseCommitments() {
        val declined = client.propose(work, 1).admitted()
        builder.decline(declined, "booked that week", 2).admitted()
        assertEquals(State.DECLINED, project.state(declined))
        val cancelled = client.agree(work, builder)
        builder.cancel(cancelled, "notice given", 3).admitted()
        assertEquals(State.CANCELLED, project.state(cancelled))
        val released = client.agree(work, builder)
        client.release(released, 4).admitted()
        assertEquals(State.RELEASED, project.state(released))
        val standing = client.agree(work.copy(temporal = Temporal.MAINTAIN, deadline = NEVER, consequent = project.flag("safe", true).second), builder)
        client.release(standing, 5).admitted()
        assertEquals(State.DISCHARGED, project.state(standing))
    }

    @Test
    fun anAmendmentNeedsTheConsentOfEveryBoundParty() {
        val c = client.agree(work, builder)
        val later = work.copy(deadline = 200)
        client.amend(c, later, 2).admitted()
        assertEquals(100, project.commitment(c).terms.deadline)
        builder.amend(c, later, 3).admitted()
        assertEquals(200, project.commitment(c).terms.deadline)
        assertNull(project.commitment(c).pending)
    }

    @Test
    fun novationAlsoNeedsTheIncomingDebtor() {
        val c = client.agree(work, builder)
        val successor = project.actor("successor")
        val handover = work.copy(debtor = successor.actor)
        client.amend(c, handover, 2).admitted()
        builder.amend(c, handover, 3).admitted()
        assertEquals(builder.actor, project.commitment(c).debtor)
        successor.amend(c, handover, 4).admitted()
        assertEquals(successor.actor, project.commitment(c).debtor)
    }

    @Test
    fun aDelegateWorksInsideTheParentsLease() {
        val wall = project.element("wall", Box(0, 0, 1, 1))
        val parent = client.agree(work.copy(lease = setOf(wall)), builder)
        val agent = project.actor("agent", ActorRole.AGENT)
        val paintedQuery = project.flag("painted").second
        val child = builder.delegate(parent, Terms(debtor = agent.actor, creditor = builder.actor, consequent = paintedQuery, lease = setOf(wall)), 2).admitted()
        assertEquals(Clause.LEASE, agent.set(wall, Box(0, 0, 2, 2), 3).refusal().clause)
        agent.commit(child, 4).admitted()
        agent.set(wall, Box(0, 0, 2, 2), 5).admitted()
        assertTrue(project.snapshot.all<Contributes>().any { it.second.part == paintedQuery && it.second.whole == done.second })
        assertEquals(setOf(child), project.commitment(parent).delegates)
    }

    @Test
    fun anEscalationNamesItsTargetAndWitness() {
        val c = client.agree(work, builder)
        val arbiter = project.actor("arbiter")
        builder.escalate(c, arbiter.actor, "zoning clause is ambiguous", 5).admitted()
        assertEquals(setOf(arbiter.actor), project.commitment(c).escalation?.to)
    }
}
