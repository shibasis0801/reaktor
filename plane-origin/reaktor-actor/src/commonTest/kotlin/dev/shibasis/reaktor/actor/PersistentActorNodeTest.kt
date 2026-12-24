package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.shape
import dev.shibasis.reaktor.graph.intercept
import dev.shibasis.reaktor.service.SpanBuffer
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Spans
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Refusal
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PersistentActorNodeTest {
    private enum class CheckPhase {
        Pending,
        Verified,
        Failed,
    }

    private object CheckLifecycle : StateMachine<CheckPhase>(
        states = CheckPhase.entries,
        entry = setOf(CheckPhase.Pending),
        finals = setOf(CheckPhase.Verified, CheckPhase.Failed),
    ) {
        val callback by move(CheckPhase.Pending, into = CheckPhase.Verified)
        val fail by move(CheckPhase.Pending, into = CheckPhase.Failed)
    }

    private data class CheckState(var phase: CheckPhase)

    @Test
    fun storeOwnsRollbackAndMachineEnforcesLegalMoves() = runTest {
        CheckLifecycle.assertValid()
        Reaktor.web()
        val graph = Graph(label = "worker")
        val spans = SpanBuffer()
        graph.intercept(Spans("worker", spans))
        val persisted = mutableMapOf<String, CheckState>()
        val store = object : ActorStateStore<String, CheckState> {
            override val exclusionMode = ActorExclusionMode.Exclusive
            override suspend fun <Out> transact(input: String, execute: suspend (CheckState) -> Out): Out {
                val value = (persisted[input] ?: CheckState(CheckPhase.Pending)).copy()
                return execute(value).also { persisted[input] = value }
            }
        }
        val actor = graph.Node {
            PersistentActorNode(
                graph = it,
                id = "verification",
                label = "Verification",
                storeName = "postgres",
                store = store,
                machine = CheckLifecycle,
                phaseOf = CheckState::phase,
            )
        }
        val callback = actor.transition(CheckLifecycle.callback, Effect.ProductionReversibleWrite) { key, state ->
            state.phase = if (key == "wrong-target") CheckPhase.Failed else CheckPhase.Verified
            if (key == "failed") error("storage failure")
        }
        val shape = graph.shape()
        callback("one")
        callback("two")
        assertFailsWith<IllegalStateException> { callback("failed") }
        val wrongTarget = assertFailsWith<Refusal> { callback("wrong-target") }
        assertEquals(Clause.VALIDITY, wrongTarget.witness.clause)
        assertEquals(setOf("one", "two"), persisted.keys)
        assertEquals(shape.definitionDigest, graph.shape().definitionDigest)
        val firstDecisions = spans.snapshot().first().decisions
        assertEquals("CheckLifecycle", firstDecisions["machine"])
        assertEquals("callback", firstDecisions["move"])
        assertEquals("Pending", firstDecisions["state-before"])
        assertEquals("Verified", firstDecisions["state-after"])
        assertEquals("Exclusive", firstDecisions["exclusion-mode"])
        assertEquals("failed", spans.snapshot().last().decisions["supervision"])
        assertEquals(ActorExclusionMode.Exclusive, actor.exclusionMode)
        assertEquals("CheckLifecycle", actor.shapeAttributes["machine"])
        assertEquals("Pending,Verified,Failed", actor.shapeAttributes["states"])
        assertEquals("callback,fail", actor.shapeAttributes["moves"])
        assertEquals("Exclusive", actor.shapeAttributes["exclusionMode"])
        assertNull(actor.shapeAttributes["unrestrictedTransitions"])

        val closedRefusal = assertFailsWith<Refusal> { callback("one") }
        assertEquals(Clause.VALIDITY, closedRefusal.witness.clause)
        graph.close()
    }

    @Test
    fun statelessPersistentActorKeepsPlainMessageNamesWithoutMachine() = runTest {
        Reaktor.web()
        val graph = Graph(label = "worker-stateless")
        val log = mutableListOf<String>()
        val store = object : ActorStateStore<String, MutableList<String>> {
            override val exclusionMode = ActorExclusionMode.Local
            override suspend fun <Out> transact(
                input: String,
                execute: suspend (MutableList<String>) -> Out,
            ): Out = execute(log)
        }
        val actor = graph.Node {
            PersistentActorNode.stateless(it, "audit", "Audit", "memory", store)
        }
        val record = actor.transition<Int>("record", Effect.LocalArtifactWrite) { item, state ->
            state += item
            state.size
        }
        assertEquals(1, record("entry-1"))
        assertEquals(ActorExclusionMode.Local, actor.exclusionMode)
        assertNull(actor.machine)
        assertNull(actor.shapeAttributes["machine"])
        assertEquals("Local", actor.shapeAttributes["exclusionMode"])
        graph.close()
    }
}
