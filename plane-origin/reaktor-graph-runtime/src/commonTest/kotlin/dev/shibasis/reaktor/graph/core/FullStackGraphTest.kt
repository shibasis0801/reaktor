package dev.shibasis.reaktor.graph.core

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.Route
import dev.shibasis.reaktor.graph.core.node.RouteBinding
import dev.shibasis.reaktor.graph.di.Dependency
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.navigation.DeepLink
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.graph.navigation.routeFor
import dev.shibasis.reaktor.portgraph.port.provides
import dev.shibasis.reaktor.service.contract.HttpLink
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.invoke
import dev.shibasis.reaktor.service.contract.over
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.koin.dsl.koinApplication
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private enum class DoorPhase { Closed, Open }

private object TestDoorMachine : StateMachine<DoorPhase>(
    states = DoorPhase.entries,
    entry = setOf(DoorPhase.Closed),
) {
    val open by move(DoorPhase.Closed, into = DoorPhase.Open)
    val close by move(DoorPhase.Open, into = DoorPhase.Closed)
}

@Serializable
private data class PingReply(val source: String)

private open class PingService : Service("ping") {
    open val ping by get<Unit, PingReply>("/ping")
}

private class PingServer(private val readOrigin: () -> String) : PingService() {
    override val ping = super.ping.handle { PingReply(readOrigin()) }
}

private class StoreNode(graph: Graph, val origin: String) : BasicNode(graph) {
    override val label: String = "ping-store"
    val store by provides<StoreNode>(this)
}

private class ClientCallerNode(graph: Graph) : BasicNode(graph) {
    override val label: String = "ping-client"
    val api by consumes(PingService())
}

private class PingStoreGraph(parent: Graph) : Subgraph(parent) {
    val store = server { export(Node { StoreNode(it, "local-store") }) }
}

private class PingServiceGraph(parent: Graph, storeGraph: PingStoreGraph) : Subgraph(parent) {
    init { dependsOn(storeGraph) }

    val door = server { machine(TestDoorMachine) }
    val api = export(
        bind(
            server = { PingServer { requireNotNull(storeGraph.store).origin } },
            remote = { PingService() over HttpLink("https://api.example.test") },
        ),
    )
}

private class PingClientGraph(parent: Graph, serviceGraph: PingServiceGraph) : Subgraph(parent) {
    init { dependsOn(serviceGraph) }

    val caller = client { Node(::ClientCallerNode) }
    val itemRoute = client { Route("/items/{id}") { RouteBinding(Payload()) } }
}

private class PingAppGraph(mode: Placement) : Graph(label = "app") {
    init { placement = mode }

    val store = subgraph(::PingStoreGraph)
    val service = subgraph { PingServiceGraph(it, store) }
    val client = subgraph { PingClientGraph(it, service) }
}

class FullStackGraphTest {
    @BeforeTest
    fun setupDi() {
        Feature.Dependency = KoinDependencyAdapter(koinApplication {})
    }

    @Test
    fun typedSubgraphsWireAcrossDependsOnAndTraverseDeepLinksAndWiringReport() = runTest {
        val app = PingAppGraph(Placement.FullStack)
        app.start()

        assertTrue(app.wiringReport().isFullyWired)
        assertEquals(3, app.tree().size - 1)
        assertEquals("pingStore", app.store.label)
        assertSame(app, app.client.navigationGraph)
        assertEquals(PingReply("local-store"), requireNotNull(app.client.caller).api.ping())

        val routeMatch = app.routeFor("/items/42")
        assertNotNull(routeMatch)
        assertEquals("42", routeMatch.params["id"])
        assertEquals(DeepLink("/items/42"), DeepLink.parse("app://items/42"))

        val shape = app.shape()
        val machineNode = shape.nodes.firstOrNull { it.attributes["machine"] == "TestDoorMachine" }
        assertNotNull(machineNode)
        assertEquals("Closed,Open", machineNode.attributes["states"])
    }

    @Test
    fun clientPlacementSkipsServerNodesAndBindsRemoteContract() {
        val app = PingAppGraph(Placement.Client)
        app.start()

        assertEquals(null, app.store.store)
        assertEquals(null, app.service.door)
        assertNotNull(app.client.caller)
        assertTrue(app.wiringReport().isFullyWired)
    }
}
