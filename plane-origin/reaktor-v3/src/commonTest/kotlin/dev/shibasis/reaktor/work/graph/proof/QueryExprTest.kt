package dev.shibasis.reaktor.work.graph.proof

import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Budget
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Construction
import dev.shibasis.reaktor.work.graph.DecisionRule
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QueryExprTest {
    private val project = Project()
    private val owner = project.actor("owner")
    private val crew = project.actor("crew")
    private val holds = QueryExpr.Const(Truth.HOLDS)
    private val fails = QueryExpr.Const(Truth.FAILS)
    private val unknown = QueryExpr.Const(Truth.UNKNOWN)

    private fun eval(expr: QueryExpr) = project.graph.store.view(0).evaluate(expr)

    @Test
    fun connectivesFollowKleeneLogicAndStopEarly() {
        assertEquals(Truth.FAILS, eval(QueryExpr.All(listOf(holds, unknown, fails))))
        assertEquals(Truth.UNKNOWN, eval(QueryExpr.All(listOf(holds, unknown))))
        assertEquals(Truth.HOLDS, eval(QueryExpr.All(emptyList())))
        assertEquals(Truth.HOLDS, eval(QueryExpr.AnyOf(listOf(fails, unknown, holds))))
        assertEquals(Truth.UNKNOWN, eval(QueryExpr.AnyOf(listOf(fails, unknown))))
        assertEquals(Truth.FAILS, eval(QueryExpr.AnyOf(emptyList())))
        assertEquals(Truth.UNKNOWN, eval(QueryExpr.Not(unknown)))
        assertEquals(Truth.HOLDS, eval(QueryExpr.Quorum(2, listOf(holds, unknown, holds))))
        assertEquals(Truth.UNKNOWN, eval(QueryExpr.Quorum(2, listOf(holds, unknown, fails))))
        assertEquals(Truth.FAILS, eval(QueryExpr.Quorum(2, listOf(holds, fails, fails))))
        val missing = QueryExpr.Rule("no such rule")
        assertEquals(Truth.FAILS, eval(QueryExpr.All(listOf(fails, missing))))
        assertEquals(Truth.HOLDS, eval(QueryExpr.AnyOf(listOf(holds, missing))))
        assertEquals(Truth.HOLDS, eval(QueryExpr.Quorum(1, listOf(holds, missing))))
    }

    @Test
    fun anUnknownRuleIsRefusedAtTheGate() {
        val odd = project.proposition("an unknown rule holds", query = QueryExpr.Rule("no such rule"))
        assertFailsWith<Refusal> { project.graph.store.evaluate(odd, 0) }
        val c = owner.propose(Terms(crew.actor, owner.actor, odd), 1).admitted()
        val refused = crew.commit(c, 2).refusal()
        assertEquals(Clause.VALIDITY, refused.clause)
        assertTrue("no such rule" in refused.reason)
    }

    @Test
    fun propositionsComposeAndACycleIsUnknown() {
        val (a, aSet) = project.flag("a")
        val (b, bSet) = project.flag("b")
        val both = project.proposition("a and b", query = QueryExpr.All(listOf(QueryExpr.Holds(aSet), QueryExpr.Holds(bSet))))
        val c = owner.agree(Terms(crew.actor, owner.actor, both), crew)
        project.engine.set(a, true, 2).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        project.engine.set(b, true, 3).admitted()
        assertEquals(State.DISCHARGED, project.state(c))

        val p = project.graph.store.allocate()
        val q = project.graph.store.allocate()
        project.engine.submit(4) {
            Patch("add", mapOf(p to Proposition("p", project.scope, query = QueryExpr.Holds(q)), q to Proposition("q", project.scope, query = QueryExpr.Holds(p))))
        }.admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.evaluate(p, 4).truth)
    }

    @Test
    fun aDecisionActivatesTheWorkWaitingOnItAndCannotBePulledFromUnderIt() {
        val vendor = project.proposition("use vendor A", query = unknown)
        val approved = project.proposition("vendor A is approved", query = QueryExpr.Decided(vendor))
        val c = owner.agree(Terms(crew.actor, owner.actor, project.flag("vendor A onboarded").second, antecedent = approved), crew)
        assertEquals(State.CONDITIONAL, project.state(c))
        val decision = owner.decide(vendor, Stance.ADOPT, 5).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        val pulled = owner.decide(vendor, Stance.REJECT, 6, supersedes = decision).refusal()
        assertEquals(Clause.GUARD, pulled.clause)
        assertEquals(c, pulled.commitment)
        crew.cancel(c, "vendor dropped", 7).admitted()
        owner.decide(vendor, Stance.REJECT, 8, supersedes = decision).admitted()
        assertEquals(Truth.FAILS, project.graph.store.evaluate(approved, 8).truth)
    }

    @Test
    fun queriesAndElementsRoundTripThroughJson() {
        val expr = QueryExpr.All(
            listOf(
                QueryExpr.AnyOf(listOf(QueryExpr.Holds(WorkId(4)), QueryExpr.Not(fails))),
                QueryExpr.Quorum(
                    2,
                    listOf(
                        QueryExpr.Attested(WorkId(5), Independence.MECHANICAL),
                        QueryExpr.Decided(WorkId(6), Stance.VETO),
                        QueryExpr.CommitmentState(WorkId(7), setOf(State.ACTIVE)),
                    ),
                ),
                QueryExpr.Rule("below", listOf(WorkId(8)), mapOf("value" to "100")),
            ),
        )
        val elements = listOf(
            Proposition("budget holds", WorkId(3), 2.0, expr),
            Subject(Kind.STATE, "tray", Construction, "Element", Box(0, 0, 1, 1).json(), WorkId(3), address = "file:tray.ifc"),
            Grants(WorkId(1), WorkId(2), setOf(Right.WRITE), WorkId(3), budgets = listOf(Budget(WorkId(9), 5)), rule = DecisionRule.Quorum(setOf(WorkId(1)), 1)),
            Commits(Terms(WorkId(2), WorkId(1), WorkId(4), minIndependence = Independence.INDEPENDENT, estimatedMillis = 60_000), WorkId(10), WorkId(1), WorkId(3)),
            Attests(WorkId(11), WorkId(4), WorkId(2), Truth.HOLDS, setOf(WorkId(12)), 7, WorkId(3), Independence.RELATED),
        )
        for ((index, element) in elements.withIndex()) {
            val text = WorkGraphJson.encodeToString(Write.serializer(), Write(WorkId(index), element))
            assertEquals(Write(WorkId(index), element), WorkGraphJson.decodeFromString(Write.serializer(), text))
        }
        assertTrue("\"type\":\"quorum\"" in WorkGraphJson.encodeToString(Write.serializer(), Write(WorkId(0), elements.first())))
    }
}
