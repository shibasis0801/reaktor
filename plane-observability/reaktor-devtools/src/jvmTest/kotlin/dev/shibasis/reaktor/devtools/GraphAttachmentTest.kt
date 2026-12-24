package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.portgraph.graph.PortGraph
import dev.shibasis.reaktor.portgraph.node.PortNode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphAttachmentTest {
    private class TestGraph : PortGraph<TestGraph, TestNode>(label = "test-graph")
    private class TestNode(graph: TestGraph, label: String) : PortNode<TestGraph>(graph, label = label)

    private suspend fun awaitGraph(agent: DevToolsAgent, predicate: (AgentFact.Graph) -> Boolean): AgentFact.Graph =
        withTimeout(3_000L) {
            while (true) {
                val latest = agent.graph.latest().facts.filterIsInstance<AgentFact.Graph>().lastOrNull()
                if (latest != null && predicate(latest)) return@withTimeout latest
                delay(15L)
            }
            error("unreachable")
        }

    @Test
    fun attachGraphShapePublishesInitialDynamicAndOnDemandSnapshots() = runBlocking {
        val agent = DevToolsAgent("test.app", "Test App", policy = AgentPolicy(writable = true), recordVitals = false)
        agent.start().join()
        val graph = TestGraph()
        var publishCount = 0
        val detach = agent.attachGraphShape(graph) {
            publishCount++
            buildJsonObject {
                put("nodeCount", graph.nodes.size)
                put("publishCount", publishCount)
            }
        }
        try {
            // Initial publish on attach
            val first = awaitGraph(agent) { it.shape.jsonObject["publishCount"]?.jsonPrimitive?.int == 1 }
            assertEquals(0, first.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int)

            // Dynamic node attach triggers republish
            val node = TestNode(graph, "screen-home")
            assertTrue(graph.attach(node))
            val second = awaitGraph(agent) { it.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int == 1 }
            assertEquals(2, second.shape.jsonObject["publishCount"]?.jsonPrimitive?.int)

            // On-demand snapshot command triggers fresh publish
            val result = agent.execute(AgentCommand("cmd-1", AgentCapability.GraphShape, "snapshot"))
            assertTrue(result.accepted, result.detail)
            val third = awaitGraph(agent) { it.shape.jsonObject["publishCount"]?.jsonPrimitive?.int == 3 }
            assertEquals(1, third.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int)

            // Detaching node triggers republish
            assertTrue(graph.detach(node))
            val fourth = awaitGraph(agent) { it.shape.jsonObject["publishCount"]?.jsonPrimitive?.int == 4 }
            assertEquals(0, fourth.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int)
        } finally {
            detach()
            agent.stop()
        }

        // After detach, command handler is unregistered
        val afterDetach = agent.execute(AgentCommand("cmd-2", AgentCapability.GraphShape, "snapshot"))
        assertFalse(afterDetach.accepted)
    }

    @Test
    fun releaseSafeRejectsGraphSnapshotWriteCommandWhileStillPublishingInitialShape() = runBlocking {
        val agent = DevToolsAgent("test.app", "Test App", policy = AgentPolicy.releaseSafe(dormant = false), recordVitals = false)
        agent.start().join()
        val graph = TestGraph()
        val detach = agent.attachGraphShape(graph) {
            buildJsonObject { put("nodeCount", graph.nodes.size) }
        }
        try {
            val initial = awaitGraph(agent) { it.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int == 0 }
            assertEquals(0, initial.shape.jsonObject["nodeCount"]?.jsonPrimitive?.int)
            val refused = agent.execute(AgentCommand("cmd-r1", AgentCapability.GraphShape, "snapshot"))
            assertFalse(refused.accepted)
        } finally {
            detach()
            agent.stop()
        }
    }
}
