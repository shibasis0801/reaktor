package dev.shibasis.reaktor.work.graph.resources

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.DecisionRule
import dev.shibasis.reaktor.work.graph.MINUTE
import dev.shibasis.reaktor.work.graph.MergeLaw
import dev.shibasis.reaktor.work.graph.Modes
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.award
import dev.shibasis.reaktor.work.graph.contract
import dev.shibasis.reaktor.work.graph.hostLog
import dev.shibasis.reaktor.work.graph.liveHolds
import dev.shibasis.reaktor.work.graph.offer
import dev.shibasis.reaktor.work.graph.post
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.spent
import dev.shibasis.reaktor.work.graph.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarketTest {
    private val project = Project()
    private val client = project.actor("client")

    @Test
    fun anOpenCallTakesOffersAndTheAwardDeclinesTheRest() {
        val vendors = List(2) { project.actor("vendor $it") }
        val inspected = project.flag("roof inspected").second
        assertEquals(Clause.VALIDITY, vendors[0].propose(Terms(null, client.actor, inspected), 1).refusal().clause)
        val call = client.post(Terms(null, client.actor, inspected, deadline = 50), 1).admitted()
        assertEquals(Clause.VALIDITY, vendors[0].offer(call, Terms(null, vendors[1].actor, inspected), 2).refusal().clause)
        val offers = vendors.map { it.offer(call, Terms(null, client.actor, inspected, deadline = 40), 2).admitted() }
        assertEquals(listOf(false, false), offers.map { project.commitment(it).consented })
        client.award(offers[1], offers, 3).admitted()
        assertEquals(State.DECLINED, project.state(call))
        assertEquals(State.DECLINED, project.state(offers[0]))
        vendors[1].commit(offers[1], 4).admitted()
        assertEquals(State.ACTIVE, project.state(offers[1]))
        assertEquals(Clause.VALIDITY, vendors[0].commit(offers[0], 4).refusal().clause)
    }

    @Test
    fun aContractEscrowsPaymentAndPaysOnAcceptedDelivery() {
        val money = project.engine.add(Resource("project account", 1_000, project.scope), 0).admitted()
        val payer = project.actor("payer", budget = mapOf(money to 500))
        val worker = project.actor("worker")
        val (flag, shipped) = project.flag("feature shipped")
        val work = Terms(null, payer.actor, shipped, deadline = 50)
        assertEquals(Clause.AUTHORITY, payer.contract(worker.actor, work, 600, money, 100, 1).second.refusal().clause)
        val (contract, outcome) = payer.contract(worker.actor, work, 300, money, 100, 1)
        outcome.admitted()
        assertEquals(700, project.snapshot.available(money, 0, 100, 1))
        worker.decide(contract.payment, Stance.ADOPT, 2).admitted()
        payer.commit(contract.payment, 2).admitted()
        assertEquals(State.CONDITIONAL, project.state(contract.payment))
        worker.commit(contract.work, 3).admitted()
        worker.set(flag, true, 10).admitted()
        assertEquals(State.DISCHARGED, project.state(contract.work))
        assertEquals(State.ACTIVE, project.state(contract.payment))
        payer.report(contract.payment, "transfer of 300 sent", 11).admitted()
        worker.decide(contract.payment, Stance.ADOPT, 12).admitted()
        assertEquals(State.DISCHARGED, project.state(contract.payment))
        assertEquals(300, project.snapshot.spent(payer.grant, money))
        assertTrue(project.snapshot.liveHolds(money, 12).isEmpty())
    }

    @Test
    fun modesShapeTermsAndDecisionRules() {
        val inspected = project.flag("roof inspected").second
        val terms = Terms(null, client.actor, inspected, lease = setOf(inspected))
        assertEquals(6, Modes.size)
        val live = Modes.single { it.name == "Work together live" }.shape(terms)
        assertEquals(MergeLaw.COMMUTATIVE, live.merge)
        assertEquals(15 * MINUTE, live.heartbeat)
        assertEquals(emptySet(), Modes.single { it.name == "Investigate" }.shape(terms).lease)
        val five = List(5) { WorkId(100 + it) }.toSet()
        assertEquals(DecisionRule.Quorum(five, 3), Modes.single { it.name == "Govern" }.rule(five))
    }

    @Test
    fun theHostLogVerifiesAndExposesTampering() {
        val vendor = project.actor("vendor")
        val (flag, inspected) = project.flag("roof inspected")
        val c = client.agree(Terms(vendor.actor, client.actor, inspected, creditorDecides = true), vendor)
        vendor.set(flag, true, 2).admitted()
        vendor.report(c, "inspection report", 3).admitted()
        client.decide(c, Stance.ADOPT, 4).admitted()
        val log = project.snapshot.hostLog(c)
        assertEquals(listOf("propose", "commit", "report", "decide"), log.map { it.verb })
        assertTrue(verify(log))
        assertFalse(verify(log.toMutableList().also { it[1] = it[1].copy(verb = "cancel") }))
        assertFalse(verify(log.drop(1)))
    }
}
