package dev.shibasis.reaktor.work.graph.authority

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Check
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Construction
import dev.shibasis.reaktor.work.graph.Event
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.MergeLaw
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Software
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Timeout
import dev.shibasis.reaktor.work.graph.Witness
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.box
import dev.shibasis.reaktor.work.graph.clear
import dev.shibasis.reaktor.work.graph.json
import dev.shibasis.reaktor.work.graph.precondition
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.truthOf
import dev.shibasis.reaktor.work.graph.with
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdmissionTest {
    private val boxes = mutableListOf<WorkId>()
    private val wellFormed = Check("boxes are well formed") { view ->
        truthOf(boxes.all { view.get<Subject>(it).extent.box().let { b -> b.x0 < b.x1 && b.y0 < b.y1 } })
    }

    private fun void(budget: Int = 10_000) = Void(Project(listOf(wellFormed), budget), boxes)

    class Void(val project: Project, boxes: MutableList<WorkId>) {
        val general = project.actor("general contractor")
        val electrical = project.actor("electrical")
        val mechanical = project.actor("mechanical")
        val tray = project.element("tray T-4", Box(0, 0, 10, 2)).also(boxes::add)
        val duct = project.element("duct D-12", Box(0, 5, 10, 7)).also(boxes::add)
        val beam = project.element("beam B-7", Box(0, 9, 10, 11)).also(boxes::add)
        val clashFree = project.proposition("T-4 is free of clashes", query = clear(tray, listOf(duct, beam)))

        fun trayCommitment(timeout: Timeout = Timeout.FAIL_CLOSED) = general.agree(
            Terms(debtor = electrical.actor, creditor = general.actor, consequent = clashFree, lease = setOf(tray), deadline = 1_000, creditorDecides = true, timeout = timeout),
            electrical,
        )

        fun move(party: Party, element: WorkId, to: Box, now: Long = 10) = party.set(element, to, now)
    }

    @Test
    fun aClashingDuctPassesTheLeaseAndFailsTheGuardWithAWitness() {
        val v = void()
        val c = v.trayCommitment()
        val witness = v.move(v.mechanical, v.duct, Box(0, 1, 10, 3)).refusal()
        assertEquals(Witness(Clause.GUARD, v.duct, c, v.electrical.actor, v.general.actor, witness.reason), witness)
    }

    @Test
    fun aClearMoveOfTheDuctIsAdmitted() {
        val v = void()
        v.trayCommitment()
        v.move(v.mechanical, v.duct, Box(0, 5, 10, 7).moved(5)).admitted()
    }

    @Test
    fun writingIntoAnotherDebtorsLeaseIsRefused() {
        val v = void()
        val c = v.trayCommitment()
        val witness = v.move(v.mechanical, v.tray, Box(0, 0, 9, 2)).refusal()
        assertEquals(Clause.LEASE, witness.clause)
        assertEquals(c, witness.commitment)
        assertEquals(v.electrical.actor, witness.holder)
        v.move(v.electrical, v.tray, Box(0, 0, 9, 2)).admitted()
    }

    @Test
    fun theCreditorCanPermitAWriteIntoTheLease() {
        val v = void()
        val c = v.trayCommitment()
        val permission = v.general.decide(c, Stance.PERMIT, 5, party = v.mechanical.actor).admitted()
        v.mechanical.write(v.tray, 10, setOf(permission)) { (it as Subject).with(Box(0, 0, 9, 2)) }.admitted()
    }

    @Test
    fun malformedGeometryFailsValidity() {
        val v = void()
        assertEquals(Clause.VALIDITY, v.move(v.mechanical, v.duct, Box(5, 5, 1, 7)).refusal().clause)
    }

    @Test
    fun aChangeBuiltOnAStaleReadIsRefused() {
        val v = void()
        val old = v.project.snapshot
        v.move(v.electrical, v.duct, Box(0, 5, 10, 8)).admitted()
        val stale = v.project.graph.store.submit(
            Submission(v.mechanical.actor, v.mechanical.grant, 11, { view ->
                val duct = view.get<Subject>(v.duct)
                Patch("write", mapOf(v.duct to duct.with(duct.extent.box().moved(1))))
            }, base = old),
        )
        assertEquals(Witness(Clause.FRESHNESS, v.duct, reason = stale.refusal().reason), stale.refusal())
    }

    @Test
    fun aPromiseFormedAfterTheBaseRevisionStopsAnInFlightEdit() {
        val v = void()
        val old = v.project.snapshot
        val c = v.general.agree(
            Terms(debtor = v.electrical.actor, creditor = v.general.actor, consequent = v.clashFree, lease = setOf(v.beam), creditorDecides = true),
            v.electrical,
        )
        val late = v.project.graph.store.submit(
            Submission(v.mechanical.actor, v.mechanical.grant, 11, {
                Patch("write", mapOf(v.beam to Subject(Kind.STATE, "beam B-7", Construction, "Element", Box(0, 9, 10, 12).json(), v.project.scope)))
            }, base = old),
        )
        assertEquals(Clause.FRESHNESS, late.refusal().clause)
        assertEquals(c, late.refusal().commitment)
    }

    @Test
    fun expiredRevokedAndUncredentialledGrantsAreRefused() {
        val project = Project()
        val wall = project.element("wall", Box(0, 0, 1, 1))
        val temp = project.actor("temp", expiry = 50)
        assertEquals(Clause.AUTHORITY, temp.write(wall, 60) { it }.refusal().clause)
        val revoked = project.actor("revoked")
        project.engine.revoke(revoked.grant, 5).admitted()
        assertEquals(Clause.AUTHORITY, revoked.write(wall, 6) { it }.refusal().clause)
        val (licence, licensed) = project.flag("engineer holds a licence")
        val engineer = project.actor("engineer", condition = licensed)
        assertEquals(licensed, engineer.write(wall, 7) { it }.refusal().predicate)
        project.engine.set(licence, true, 8).admitted()
        engineer.write(wall, 9) { it }.admitted()
    }

    @Test
    fun aGrantCoversOnlyItsScope() {
        val project = Project()
        val annex = project.engine.add(Scope("annex", project.scope), 0).admitted()
        val outside = project.engine.add(Subject(Kind.STATE, "door", Construction, "Element", Box(0, 0, 1, 1).json(), ROOT), 0).admitted()
        val crew = project.engine.add(Actor("crew", ActorRole.TEAM, annex), 0).admitted()
        val grant = project.engine.grant(crew, setOf(Right.WRITE), annex, 0).admitted()
        val inside = project.engine.add(Subject(Kind.STATE, "shelf", Construction, "Element", Box(0, 0, 1, 1).json(), annex), 0).admitted()
        val party = project.graph.party(crew, grant)
        party.write(inside, 1) { it }.admitted()
        assertEquals(Clause.AUTHORITY, party.write(outside, 2) { it }.refusal().clause)
        assertEquals(Clause.VALIDITY, party.grant(crew, setOf(Right.DECIDE), annex, 3).refusal().clause)
    }

    @Test
    fun anExpensiveGuardUnderFailClosedWaitsForAsynchronousVerification() {
        val v = void(budget = 2)
        val c = v.trayCommitment()
        val refused = v.move(v.mechanical, v.duct, Box(0, 5, 10, 7).moved(5)).refusal()
        assertEquals(Witness(Clause.GUARD, v.clashFree, c, v.electrical.actor, v.general.actor, refused.reason), refused)
        assertEquals(1, v.project.graph.store.pending().size)
        assertTrue(v.project.graph.store.verify().single() is Outcome.Admitted)
    }

    @Test
    fun anExpensiveGuardUnderOptimisticAtRiskIsAdmittedAndFlagged() {
        val v = void(budget = 2)
        val events = mutableListOf<Event>()
        v.project.graph.store.listen { _, commit -> events += commit.events }
        val c = v.trayCommitment(Timeout.OPTIMISTIC_AT_RISK)
        v.move(v.mechanical, v.duct, Box(0, 5, 10, 7).moved(5)).admitted()
        assertTrue(v.project.commitment(c).atRisk)
        assertEquals(listOf<Event>(Event.AtRisk(c, v.electrical.actor, v.general.actor)), events)
    }

    @Test
    fun aMergeLawLetsOthersAddToASharedRegion() {
        val project = Project()
        val couple = project.actor("couple")
        val planner = project.actor("planner")
        val guest = project.actor("guest")
        val rsvps = project.element("RSVP list", emptyList<String>(), Files, "Subject")
        val listed = project.proposition("the RSVP list exists", query = QueryExpr.Rule("exists", listOf(rsvps)))
        couple.agree(
            Terms(debtor = planner.actor, creditor = couple.actor, consequent = listed, lease = setOf(rsvps), creditorDecides = true, merge = MergeLaw.COMMUTATIVE),
            planner,
        )
        guest.merge(rsvps, 5) { (it as Subject).with(it.extent!!.jsonArray + JsonPrimitive("guest")) }.admitted()
        assertEquals(Clause.LEASE, guest.set(rsvps, emptyList<String>(), 6).refusal().clause)
        assertEquals(json(listOf("guest")), project.extent(rsvps))
    }

    @Test
    fun aStandingInvariantRefusesBreakingEditsAndIsViolatedByObservations() {
        val project = Project()
        val sre = project.actor("sre")
        val latency = project.element("p95 latency", 80, Software, "Machine")
        val fast = project.proposition("p95 stays below 100 ms", query = QueryExpr.Rule("below", listOf(latency), mapOf("value" to "100")))
        val (c, outcome) = sre.precondition(fast, 1)
        outcome.admitted()
        assertEquals(Clause.GUARD, project.engine.set(latency, 140, 2).refusal().clause)
        project.engine.observe(latency, (project.snapshot[latency] as Subject).with(140), 3).admitted()
        assertEquals(State.VIOLATED, project.state(c))
        assertEquals(setOf(sre.actor), project.commitment(c).escalation?.to)
    }

    @Test
    fun aRetriedSubmissionIsAdmittedOnce() {
        val project = Project()
        val store = project.graph.store
        val key = store.allocate()
        val owner = project.actor("owner")
        val submission = Submission(owner.actor, owner.grant, 1, { Patch("add", mapOf(key to Record("d", owner.actor, 1, "once", project.scope))) }, key)
        val first = store.submit(submission)
        val second = store.submit(submission)
        assertEquals(first, second)
        assertEquals(1, project.snapshot.transitions().count { it.verb == "add" && it.actor == owner.actor })
    }
}
