package dev.shibasis.reaktor.work.graph.proof

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Coupling
import dev.shibasis.reaktor.work.graph.DecisionRule
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.adopted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.attention
import dev.shibasis.reaktor.work.graph.capability
import dev.shibasis.reaktor.work.graph.clear
import dev.shibasis.reaktor.work.graph.couplings
import dev.shibasis.reaktor.work.graph.equals
import dev.shibasis.reaktor.work.graph.outcomes
import dev.shibasis.reaktor.work.graph.percentPlanComplete
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.stale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QueryTest {
    private val project = Project()
    private val owner = project.actor("owner")
    private val crew = project.actor("crew")
    private val trivially = project.proposition("trivially true", query = QueryExpr.Const(Truth.HOLDS))

    private fun contributes(part: WorkId, whole: WorkId) = project.engine.add(Contributes(part, whole, project.scope), 0).admitted()

    private fun council(size: Int, rule: (Set<WorkId>) -> DecisionRule): List<Party> {
        val members = List(size) { project.engine.add(Actor("member $it", ActorRole.PERSON, project.scope), 0).admitted() }
        val decided = rule(members.toSet())
        return members.map { project.graph.party(it, project.engine.grant(it, setOf(Right.DECIDE), project.scope, 0, rule = decided).admitted()) }
    }

    @Test
    fun outcomesRollUpTheCommitmentsBeneathThem() {
        val ship = project.proposition("version 1 ships", weight = 2.0, query = QueryExpr.Const(Truth.UNKNOWN))
        val (apiFlag, api) = project.flag("api built")
        val ui = project.flag("ui built").second
        contributes(api, ship)
        contributes(ui, ship)
        owner.decide(ship, Stance.ADOPT, 1).admitted()
        val first = owner.agree(Terms(crew.actor, owner.actor, api), crew)
        owner.agree(Terms(crew.actor, owner.actor, ui), crew)
        assertEquals(mapOf(State.ACTIVE to 2), project.snapshot.outcomes().single().states)
        project.engine.set(apiFlag, true, 2).admitted()
        assertEquals(State.DISCHARGED, project.state(first))
        val status = project.snapshot.outcomes().single()
        assertEquals(ship, status.proposition)
        assertEquals(mapOf(State.DISCHARGED to 1, State.ACTIVE to 1), status.states)
    }

    @Test
    fun aQuorumAdoptsWithEnoughVotesAndOnlyTheDeciderWithdrawsAVote() {
        val board = council(3) { DecisionRule.Quorum(it, 2) }
        val plan = project.proposition("adopt the zoning plan", query = QueryExpr.Const(Truth.UNKNOWN))
        board[0].decide(plan, Stance.ADOPT, 1).admitted()
        assertFalse(project.snapshot.adopted(plan))
        val second = board[1].decide(plan, Stance.ADOPT, 2).admitted()
        assertTrue(project.snapshot.adopted(plan))
        assertEquals(Clause.VALIDITY, board[2].decide(plan, Stance.REJECT, 3, supersedes = second).refusal().clause)
        board[1].decide(plan, Stance.REJECT, 3, supersedes = second).admitted()
        assertFalse(project.snapshot.adopted(plan))
    }

    @Test
    fun aVetoHolderBlocksAdoptionUntilItWithdrawsTheVeto() {
        val plan = project.proposition("demolish the annex", query = QueryExpr.Const(Truth.UNKNOWN))
        owner.decide(plan, Stance.ADOPT, 1).admitted()
        assertTrue(project.snapshot.adopted(plan))
        val heritage = council(1) { DecisionRule.Veto(it) }.single()
        val veto = heritage.decide(plan, Stance.VETO, 2).admitted()
        assertFalse(project.snapshot.adopted(plan))
        heritage.decide(plan, Stance.PERMIT, 3, supersedes = veto).admitted()
        assertTrue(project.snapshot.adopted(plan))
    }

    @Test
    fun aLateSlabSurfacesOnceWithItsTwelveBlockedTrades() {
        val concrete = project.actor("concrete")
        val trades = project.actor("trades")
        val strength = project.flag("level 4 slab reaches design strength").second
        val slab = owner.agree(Terms(concrete.actor, owner.actor, strength, deadline = 10), concrete)
        val accepted = project.proposition("level 4 slab is accepted", query = QueryExpr.CommitmentState(slab, setOf(State.DISCHARGED)))
        val blocked = List(12) { i ->
            owner.agree(Terms(trades.actor, owner.actor, project.flag("trade $i fitted out").second, antecedent = accepted, deadline = 20), trades)
        }
        val signage = owner.agree(Terms(crew.actor, owner.actor, project.flag("signage installed").second, deadline = 100, heartbeat = 5), crew)
        assertTrue(blocked.all { project.state(it) == State.CONDITIONAL })
        project.graph.reactor.tick(30)
        val queue = project.snapshot.attention(30)
        assertEquals(listOf(slab, signage), queue.map { it.item })
        assertEquals(blocked.toSet(), queue.first().dependents)
        assertEquals(owner.actor, queue.first().decider)
        assertEquals("at risk", queue.last().why)
    }

    @Test
    fun percentPlanCompleteCountsPromisesKeptOnTime() {
        val bays = List(4) { project.flag("framing bay $it") }
        val promises = bays.mapIndexed { i, (_, framed) ->
            owner.agree(Terms(crew.actor, owner.actor, framed, deadline = 10L + 2 * i, category = "framing"), crew)
        }
        bays.take(3).forEachIndexed { i, (flag, _) -> project.engine.set(flag, true, 5L + i).admitted() }
        project.graph.reactor.tick(17)
        assertEquals(State.VIOLATED, project.state(promises[3]))
        assertEquals(mapOf("framing" to 0.75), project.snapshot.percentPlanComplete(0, 20) { it.terms.category })
    }

    @Test
    fun selfDealtHistoryEarnsNoCapability() {
        val board = project.actor("licensing board")
        val client = project.actor("client")
        board.grant(client.actor, setOf(Right.DECIDE), project.scope, 0).admitted()
        val worker = project.actor("worker")
        val cheat = project.actor("cheat")
        val impossible = project.proposition("never happens", query = QueryExpr.Const(Truth.FAILS))
        fun owe(creditor: Party, debtor: Party, consequent: WorkId = trivially, deadline: Long = NEVER) =
            creditor.agree(Terms(debtor.actor, creditor.actor, consequent, deadline = deadline), debtor)
        repeat(2) { owe(client, worker) }
        owe(client, worker, impossible, deadline = 5)
        owe(client, cheat, impossible, deadline = 5)
        repeat(10) { i ->
            val fake = project.engine.add(Actor("fake client $i", ActorRole.PERSON, project.scope), 0).admitted()
            owe(project.graph.party(fake, cheat.grant(fake, setOf(Right.DECIDE), project.scope, 0).admitted()), cheat)
        }
        project.graph.reactor.tick(6)
        assertEquals(10, project.snapshot.all<Commits>().count { it.second.debtor == cheat.actor && it.second.state == State.DISCHARGED })
        for (roots in listOf(setOf(board.actor), setOf(Store.ENGINE))) {
            assertEquals(0.6, project.snapshot.capability(worker.actor, roots), 1e-9)
            assertEquals(1.0 / 3, project.snapshot.capability(cheat.actor, roots), 1e-9)
        }
    }

    @Test
    fun couplingsSeparateCoDesignFromOrderedDependency() {
        val tray = project.element("tray T-4", Box(0, 0, 10, 2))
        val duct = project.element("duct D-12", Box(0, 5, 10, 7))
        val head = project.element("sprinkler head S-3", Box(20, 5, 22, 7))
        fun clearOf(a: WorkId, b: WorkId) = project.proposition("$a is clear of $b", query = clear(a, b))
        fun place(debtor: Party, element: WorkId, other: WorkId) =
            owner.agree(Terms(debtor.actor, owner.actor, clearOf(element, other), lease = setOf(element), creditorDecides = true), debtor)
        val t = place(project.actor("electrical"), tray, duct)
        val d = place(project.actor("mechanical"), duct, tray)
        val s = place(project.actor("fire protection"), head, duct)
        assertEquals(setOf(Coupling.CoDesign(t, d), Coupling.Dependency(d, s)), project.snapshot.couplings().toSet())
    }

    @Test
    fun anAttestationGoesStaleWhenWhatItCoveredChanges() {
        val spec = project.element("pump spec", "rev A", Files, "Subject")
        val written = project.proposition("the pump spec is written", query = QueryExpr.Not(equals(spec, "null")))
        val c = owner.agree(Terms(crew.actor, owner.actor, written, creditorDecides = true), crew)
        crew.report(c, "spec attached", 2, about = setOf(spec)).admitted()
        assertFalse(project.snapshot.stale(written))
        owner.set(spec, "rev B", 3).admitted()
        assertTrue(project.snapshot.stale(written))
    }
}
