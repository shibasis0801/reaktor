package dev.shibasis.reaktor.work.graph

import kotlin.test.assertIs

internal object RetirementFixture {
    data class Closed(val id: WorkId, val actor: WorkId, val region: Set<WorkId>)

    fun cycle(graph: WorkGraph, owner: WorkId, at: Long): Closed {
        val engine = graph.engine
        val scope = engine.add(Scope("operation", owner), at).admitted()
        val actor = engine.add(Actor("worker", ActorRole.SERVICE, scope), at).admitted()
        val resource = engine.add(Resource("worker allowance", 1, scope), at).admitted()
        val grant = engine.grant(
            actor, setOf(Right.WRITE, Right.ACT_FOR, Right.RESERVE, Right.ATTEST), scope, at,
            budget = mapOf(resource to 1L)
        ).admitted()
        val worker = graph.party(actor, grant)
        val result = engine.add(Proposition("completed", scope, query = QueryExpr.Const(Truth.UNKNOWN)), at).admitted()
        val id = worker.propose(Terms(actor, actor, result), at).admitted()
        worker.commit(id, at + 1).admitted()
        val hold = worker.reserve(id, resource, 1, at + 1, at + 3, at + 1).admitted()
        val (evidence, stamped) = worker.attest(result, "done", Truth.HOLDS, at + 2)
        assertIs<Outcome.Admitted>(stamped)
        val record = (graph.store.snapshot()[evidence] as Attests).evidence
        worker.release(id, at + 3).admitted()
        engine.revoke(grant, at + 3).admitted()
        return Closed(id, actor, setOf(scope, actor, grant, resource, result, id, hold, evidence, record))
    }
}
