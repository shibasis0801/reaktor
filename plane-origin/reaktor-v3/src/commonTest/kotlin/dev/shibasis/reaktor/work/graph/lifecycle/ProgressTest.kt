package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Eta
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.TestRules
import dev.shibasis.reaktor.work.graph.WakeTimer
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.eta
import dev.shibasis.reaktor.work.graph.graphEta
import dev.shibasis.reaktor.work.graph.retrospective
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.typicalMillis
import dev.shibasis.reaktor.work.graph.usage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProgressTest {
    private val armed = mutableListOf<Long?>()
    private val project = Project(timer = WakeTimer { armed += it })
    private val client = project.actor("client")
    private val crew = project.actor("crew")

    private fun job(name: String, now: Long, terms: (WorkId) -> Terms = { Terms(crew.actor, client.actor, it) }): Pair<WorkId, WorkId> {
        val (flag, done) = project.flag(name)
        return flag to client.agree(terms(done), crew, now)
    }

    @Test
    fun anEtaUsesItsEstimateOrTheMedianOfItsCategory() {
        val (firstFlag, first) = job("bay 0", 0) { Terms(crew.actor, client.actor, it, category = "framing") }
        project.engine.set(firstFlag, true, 10).admitted()
        val (secondFlag, _) = job("bay 1", 10) { Terms(crew.actor, client.actor, it, category = "framing") }
        project.engine.set(secondFlag, true, 40).admitted()
        assertEquals(30L, project.snapshot.typicalMillis("framing"))
        val (_, third) = job("bay 2", 50) { Terms(crew.actor, client.actor, it, category = "framing") }
        assertEquals(Eta(third, 30, 5, 25), project.snapshot.eta(third, 55))
        val (_, roof) = job("roof", 50) { Terms(crew.actor, client.actor, it, estimatedMillis = 100) }
        assertEquals(Eta(roof, 100, 20, 80), project.snapshot.eta(roof, 70))
        assertEquals(0L, project.snapshot.eta(first, 70).remaining)
    }

    @Test
    fun theGraphEtaFollowsTheCriticalPath() {
        val (_, slab) = job("foundation", 0) { Terms(crew.actor, client.actor, it, estimatedMillis = 50) }
        val poured = project.proposition("foundation accepted", query = QueryExpr.CommitmentState(slab, setOf(State.DISCHARGED)))
        val (_, walls) = job("walls", 0) { Terms(crew.actor, client.actor, it, antecedent = poured, estimatedMillis = 30) }
        job("paint", 0) { Terms(crew.actor, client.actor, it, estimatedMillis = 10) }
        val eta = project.snapshot.graphEta(now = 0)
        assertEquals(3, eta.open)
        assertEquals(0, eta.unestimated)
        assertEquals(90L, eta.remaining)
        assertEquals(80L, eta.critical)
        assertEquals(listOf(slab, walls), eta.criticalPath)
    }

    @Test
    fun usageAndTheRetrospectiveReadTheWorkAsItHappened() {
        val tokens = project.engine.add(Resource("tokens:claude", 1_000_000, project.scope), 0).admitted()
        val wall = project.engine.add(Resource("wall-ms", 1_000_000, project.scope), 0).admitted()
        val agent = project.actor("agent", ActorRole.AGENT, budget = mapOf(tokens to 10_000, wall to 100_000))
        val (doneFlag, done) = project.flag("done")
        val kept = client.agree(Terms(agent.actor, client.actor, done, deadline = 100), agent, 1)
        agent.reserve(kept, tokens, 1_200, 1, 2, 2).admitted()
        agent.reserve(kept, wall, 30_000, 1, 2, 2).admitted()
        val dropped = client.agree(Terms(agent.actor, client.actor, project.flag("abandoned").second, deadline = 100), agent, 1)
        agent.reserve(dropped, tokens, 800, 1, 2, 3).admitted()
        agent.cancel(dropped, "superseded", 4).admitted()
        project.engine.set(doneFlag, true, 5).admitted()

        val usage = project.snapshot.usage()
        assertEquals(mapOf("tokens:claude" to 2_000L, "wall-ms" to 30_000L), usage.byResource)
        assertEquals(mapOf("tokens:claude" to 1_200L, "wall-ms" to 30_000L), usage.byCommitment[kept])
        val retrospective = project.snapshot.retrospective(project.scope, now = 10)
        assertEquals(listOf(kept), retrospective.discharged)
        assertEquals(listOf(kept), retrospective.onTime)
        assertEquals(mapOf("tokens:claude" to 800L), retrospective.wasted)
        assertNull(retrospective.percentComplete)
    }

    @Test
    fun theTimerIsArmedForWhateverFallsDueNext() {
        val (_, c) = job("done", 1) { Terms(crew.actor, client.actor, it, deadline = 50, heartbeat = 10) }
        assertEquals(12L, project.graph.nextDue(1))
        assertEquals(12L, armed.last())
        project.graph.tick(12)
        assertTrue(project.commitment(c).atRisk)
        assertEquals(51L, armed.last())
        project.graph.tick(51)
        assertEquals(State.VIOLATED, project.state(c))
        assertNull(armed.last())
    }

    @Test
    fun aRestoredGraphRebuildsItsLiveness() {
        val journal = MemoryJournal()
        val first = Project(journal = journal)
        val owner = first.actor("owner")
        val worker = first.actor("worker")
        val c = owner.agree(Terms(worker.actor, owner.actor, first.flag("done").second, heartbeat = 10), worker, 1)
        worker.report(c, "progress", 5).admitted()
        val restored = WorkGraph(Store(initial = Store.replay(journal.entries()), rules = TestRules))
        assertEquals(setOf(c), restored.liveness.tracked())
        assertEquals(5L, restored.liveness.lastReport(c))
        assertEquals(16L, restored.nextDue(5))
    }
}
