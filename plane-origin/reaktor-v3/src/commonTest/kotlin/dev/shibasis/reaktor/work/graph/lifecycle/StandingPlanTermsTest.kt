@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.award
import dev.shibasis.reaktor.work.graph.offer
import dev.shibasis.reaktor.work.graph.post
import dev.shibasis.reaktor.work.graph.refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandingPlanTermsTest {
    private val project = Project()
    private val creditor = project.actor("Creditor")
    private val writer = project.actor("Writer", ActorRole.AGENT)
    private val stewardId = project.engine.add(Actor("Steward", ActorRole.SERVICE, project.scope), 0).admitted()
    private val standing = creditor.grant(stewardId, setOf(Right.DECIDE), project.scope, 0).admitted()
    private val steward = project.graph.party(stewardId, standing)
    private val delivered = project.proposition("Delivered", query = QueryExpr.Const(Truth.UNKNOWN)).also { id ->
        project.engine.write(id, 0) { (it as Proposition).copy(query = QueryExpr.Attested(id, Independence.SELF)) }.admitted()
    }

    @Test fun aStandingAwardBindsTheTermsAndNeverActsForTheCreditor() {
        val terms = Terms(null, creditor.actor, delivered, creditorDecides = true, standingAward = standing)
        val call = creditor.post(terms, 1).admitted()
        val changed = writer.offer(call, terms.copy(deadline = 10), 2).admitted()
        assertEquals(Clause.VALIDITY, steward.award(changed, listOf(changed), 3).refusal().clause)
        val matching = writer.offer(call, terms, 2).admitted()
        steward.award(matching, listOf(changed, matching), 3).admitted()
        writer.commit(matching, 4).admitted()
        assertFalse(View(project.snapshot, 4).actsFor(steward.actor, creditor.actor))
        assertEquals(State.DECLINED, project.state(call))
        assertEquals(State.ACTIVE, project.state(matching))
    }

    @Test fun standingReleaseAndRepostRecordTheWriterAndRetainTheCreditor() {
        val plain = creditor.post(Terms(null, creditor.actor, delivered), 1).admitted()
        assertEquals(Clause.VALIDITY, writer.releaseUnderStandingTerms(plain, "Unneeded", 2).refusal().clause)
        creditor.release(plain, 3).admitted()
        assertEquals(Clause.VALIDITY, writer.repost(plain, 4).refusal().clause)
        val call = creditor.post(Terms(null, creditor.actor, delivered, standingAward = standing), 5).admitted()
        val offered = writer.offer(call, project.commitment(call).terms, 6).admitted()
        steward.award(offered, listOf(offered), 7).admitted()
        writer.commit(offered, 8).admitted()
        assertEquals(Clause.VALIDITY, steward.releaseUnderStandingTerms(offered, "Unneeded", 9).refusal().clause)
        writer.releaseUnderStandingTerms(offered, "Unneeded", 9).admitted()
        assertEquals("Unneeded", project.commitment(offered).reason)
        assertEquals(writer.actor, project.snapshot.transitions().last().actor)
        val reopened = writer.repost(offered, 10).admitted()
        assertEquals(State.RELEASED, project.state(offered))
        assertEquals(State.PROPOSED, project.state(reopened))
        assertEquals(creditor.actor, project.commitment(reopened).creditor)
        assertEquals(writer.actor, project.commitment(reopened).proposer)
    }

    @Test fun aStandingReportRecordsItsAuthorButOnlyThePersonSettlesIt() {
        val blocked = project.proposition("Ready", query = QueryExpr.Const(Truth.FAILS))
        val terms = Terms(null, creditor.actor, delivered, blocked, creditorDecides = true, standingAward = standing)
        val call = creditor.post(terms, 1).admitted()
        val offered = writer.offer(call, terms, 2).admitted()
        steward.award(offered, listOf(offered), 3).admitted()
        writer.commit(offered, 4).admitted()
        assertEquals(State.CONDITIONAL, project.state(offered))
        assertEquals(Clause.VALIDITY, writer.report(offered, "Delivered", 5).refusal().clause)
        writer.reportDelivery(offered, "Delivered", 5, emptySet()).admitted()
        assertTrue(project.commitment(offered).inReview)
        val report = project.snapshot.transitions().last { it.verb == "report" }
        assertEquals(writer.actor, (project.snapshot[report.cites.single()] as Record).source)
        assertEquals(Clause.VALIDITY, steward.decide(offered, Stance.ADOPT, 6).refusal().clause)
        creditor.decide(offered, Stance.ADOPT, 6).admitted()
        assertEquals(State.DISCHARGED, project.state(offered))
    }
}
