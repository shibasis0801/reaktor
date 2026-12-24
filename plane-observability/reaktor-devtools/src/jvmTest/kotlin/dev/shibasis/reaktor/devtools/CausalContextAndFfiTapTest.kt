package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.portgraph.causal.CausalContext
import dev.shibasis.reaktor.portgraph.graph.PortGraph
import dev.shibasis.reaktor.portgraph.node.PortNode
import dev.shibasis.reaktor.portgraph.port.provides
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.Service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun interface SampleLoader {
    suspend operator fun invoke(): String
}

private class SampleGraph : PortGraph<SampleGraph, SampleNode>()
private class SampleNode(graph: SampleGraph, override val label: String) : PortNode<SampleGraph>(graph) {
    val load by provides<SampleLoader>(SampleLoader { "ok" })
}

@Serializable
private data class PingReq(val msg: String) : Request()
@Serializable
private data class PingResp(val echo: String) : Response()

private class DemoService : Service("demo.rpc") {
    val ping by post<PingReq, PingResp>("/ping", name = "demo.rpc.ping")
}

private class FakeFfiLink : Link() {
    override val transport: String = "ffi-inproc"
    @Suppress("UNCHECKED_CAST")
    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out {
        val req = exchange.request as PingReq
        return PingResp("echo:${req.msg}") as Out
    }
}

class CausalContextAndFfiTapTest {

    @Test
    fun causalContextPropagatesFromGraphPortToTrafficFfiAndLogs(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val agent = DevToolsAgent("dev.reaktor.test", "CausalTest", recordVitals = false)
        agent.logs.start(scope)
        agent.traffic.start(scope)
        agent.portEvents.start(scope)
        agent.ffiCalls.start(scope)

        val graph = SampleGraph()
        val undoGraph = agent.instrumentGraph(graph)
        val service = DemoService()
        val ffiLink = agent.instrument(FakeFfiLink())

        try {
            // Dynamically mount a node AFTER instrumentGraph(graph) — proves dynamic node instrumentation!
            val dynamicNode = SampleNode(graph, "CheckoutNode")
            graph.attach(dynamicNode)

            val rootCausal = CausalContext(
                originElementId = "btn-pay",
                originRoute = "/checkout",
                originNodeId = dynamicNode.id.toString(),
                originPortKey = "checkout.submit",
            )
            withContext(rootCausal) {
                val portResult = dynamicNode.load.suspended { this() }
                assertEquals("ok", portResult)
                val res = ffiLink.call(service.ping, PingReq("hi"))
                assertEquals("echo:hi", res.echo)
                agent.log.logCorrelated(LogLevel.Info, "checkout", "Payment sent")
            }

            val portFact = agent.portEvents.latest().facts.filterIsInstance<AgentFact.Port>()
                .first { it.kind == PortEventKind.Invoked && it.portKey == "load" }
            assertEquals(rootCausal.traceId, portFact.correlationId, "Dynamically mounted port invocation must be captured and correlated")

            val trafficFact = agent.traffic.latest().facts.single() as AgentFact.Traffic
            assertEquals(rootCausal.traceId, trafficFact.correlationId, "Traffic must inherit CausalContext traceId")
            assertEquals("checkout.submit", trafficFact.portKey, "Traffic must auto-attribute originPortKey (no unmapped requests!)")

            val ffiFact = agent.ffiCalls.latest().facts.single() as AgentFact.FfiCall
            assertEquals("T1", ffiFact.localityTier)
            assertEquals(rootCausal.traceId, ffiFact.correlationId)
            assertEquals(200, ffiFact.statusCode)

            val logFact = agent.logs.latest().facts.single() as AgentFact.Log
            assertEquals(rootCausal.traceId, logFact.correlationId)
            assertEquals("checkout.submit", logFact.fields["port"])
            assertEquals("/checkout", logFact.fields["route"])
            assertTrue(rootCausal.toTraceParent().startsWith("00-"))

            // Verify mergedTree attaches recomposition counts
            val registry = ElementRegistry()
            registry.register(RegisteredElement("btn-pay", null, 1, text = "Pay", graphNodeId = "checkout-node", route = "/checkout"))
            registry.recordRecomposition("btn-pay")
            registry.recordRecomposition("btn-pay")
            registry.recordRecomposition("btn-pay")
            val merged = mergedTree(null, registry)
            assertEquals(3, merged.single().recompositionCount)
            assertNotNull(merged.single().graphNodeId)
        } finally {
            undoGraph()
            agent.stop()
            scope.cancel()
        }
    }
}
