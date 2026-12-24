package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.state.assertValid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GraphContributionsAndC4Test {
    private data class CustomSource(
        override val id: String,
        override val label: String,
    ) : GraphSource {
        override val isDeclaredTopology: Boolean = true
    }

    @Test
    fun c4StateMachinePassesFormalValidationAndStepTransitions() {
        C4ViewMachine.assertValid()
        assertEquals(C4Level.Container, C4Level.System.drillDown())
        assertEquals(C4Level.Component, C4Level.Container.drillDown())
        assertEquals(C4Level.Code, C4Level.Component.drillDown())
        assertEquals(C4Level.Component, C4Level.Code.stepUp())
    }

    @Test
    fun openGraphContributionsComposeSourcesProjectionsLensesAndVerbs() {
        val customSource = CustomSource("plugin:payments", "Payments topology")
        val invoked = ArrayList<String>()
        val first = GraphContributions(
            sources = listOf(GraphSourceContribution(customSource.id, customSource.label, customSource)),
            projections = GraphContributions.standardC4Projections(),
            lenses = listOf(GraphLensContribution("lens:health", "Health", badge = { _, node -> node.kind.name })),
            verbs = listOf(GraphVerbContribution("verb:inspect", "Inspect", shortcut = "I") { _, node ->
                invoked += node?.id ?: "root"
            }),
        )
        val merged = GraphContributions.Empty + first
        assertNotNull(merged.sourceById("plugin:payments"))
        assertEquals(4, merged.projections.size)
        assertNotNull(merged.lensById("lens:health"))

        val graph = sampleAppGraph(customSource)
        merged.applicableVerbs(graph, graph["auth-service"]).single().invoke(graph, graph["auth-service"])
        assertEquals(listOf("auth-service"), invoked)
    }

    @Test
    fun c4ProjectionAggregatesHierarchiesExplicitlyByLevel() {
        val graph = sampleAppGraph(GraphSource.System)

        val code = C4Projection.project(graph, C4Level.Code)
        assertEquals(graph.nodes.size, code.nodes.size)

        val system = C4Projection.project(graph, C4Level.System)
        assertEquals(2, system.nodes.size)
        assertEquals(1, system.wires.size)
        assertTrue(system.nodes.keys.containsAll(setOf("sys:auth", "sys:billing")))

        val container = C4Projection.project(graph, C4Level.Container)
        assertEquals(3, container.nodes.size)
        assertEquals("2", system.nodes.getValue("sys:auth").attributes["c4Wires"])
        assertEquals("1", system.nodes.getValue("sys:auth").attributes["c4InternalWires"])
        assertEquals("1", system.nodes.getValue("sys:auth").attributes["c4ExternalWires"])
    }

    @Test
    fun c4ProjectionSkipsSyntheticWrappersDisambiguatesDuplicatesAndCollapsesCrowdedComponents() {
        val scopes = listOf(
            ScopeShape("system", "System", parent = null),
            ScopeShape("fused:resources", "Compute and data", parent = "system"),
            ScopeShape("fused:platform:edge", "Edge Platform", parent = "fused:resources"),
            ScopeShape("fused:host:worker-a", "Worker A", parent = "fused:platform:edge"),
            ScopeShape("scope:worker-a:identity", "Identity", parent = "fused:host:worker-a"),
            ScopeShape("fused:host:worker-b", "Worker B", parent = "fused:platform:edge"),
            ScopeShape("scope:worker-b:identity", "Identity", parent = "fused:host:worker-b"),
            ScopeShape("fused:tables:sql", "SQL Tables", parent = "fused:resources"),
            ScopeShape("app:web", "Web App", parent = "system"),
            ScopeShape("app:web:identity", "Identity", parent = "app:web"),
        )
        val nodes = buildList {
            for (i in 1..10) {
                add(NodeShape("svc-a-$i", "scope:worker-a:identity", "ServiceA$i", "Service", NodeKind.Service))
            }
            add(NodeShape("route-a", "scope:worker-a:identity", "/login", "Route", NodeKind.Route))
            add(NodeShape("svc-b-1", "scope:worker-b:identity", "ServiceB1", "Service", NodeKind.Service))
            add(NodeShape("tbl-users", "fused:tables:sql", "users", "Table", NodeKind.Store))
            add(NodeShape("web-screen", "app:web:identity", "LoginScreen", "Screen", NodeKind.Screen))
        }
        val wires = listOf(
            WireShape("svc-a-2", "in", "svc-a-1", "out", "Call"),
            WireShape("tbl-users", "in", "svc-a-1", "out", "Sql"),
            WireShape("tbl-users", "in", "svc-b-1", "out", "Sql"),
            WireShape("svc-a-1", "in", "web-screen", "out", "Http"),
        )
        val graph = AppGraph(GraphShape(scopes, nodes, wires, emptyList()), GraphSource.System)

        val system = C4Projection.project(graph, C4Level.System)
        assertEquals(setOf("fused:platform:edge", "fused:tables:sql", "app:web"), system.nodes.keys)
        assertTrue(system.nodes.values.none { it.label == "Compute and data" })
        assertTrue((system.nodes.getValue("fused:platform:edge").attributes["c4Wires"]?.toInt() ?: 0) >= 3)

        val container = C4Projection.project(graph, C4Level.Container)
        assertEquals(setOf("fused:host:worker-a", "fused:host:worker-b", "fused:tables:sql", "app:web:identity"), container.nodes.keys)
        // Multi-container System/Provider boundaries are preserved in Container view without 1-node wrappers.
        assertTrue("fused:platform:edge" in container.scopes, "Multi-container boundary frame must be preserved")
        assertEquals("fused:platform:edge", container.nodes.getValue("fused:host:worker-a").scope)
        assertEquals("fused:platform:edge", container.nodes.getValue("fused:host:worker-b").scope)
        assertEquals(graph.root.id, container.nodes.getValue("fused:tables:sql").scope, "Singleton containers stay directly in root")
        // Aggregated wires carry meaningful typed protocol summaries instead of generic out/in.
        assertTrue(system.wires.all { it.providerPort != "out" && it.consumerPort != "in" })
        assertTrue(system.wires.any { it.providerPort.startsWith("SQL") })
        assertTrue(container.wires.all { it.providerPort != "out" && it.consumerPort != "in" })

        // Scoped drill-down into a System preserves 1-hop external stubs and builds crisp breadcrumbs.
        val drill = C4Projection.drillTarget(graph, system, C4Level.System, "fused:platform:edge")
        assertEquals(C4Level.Container to "fused:platform:edge", drill)
        val scopedEdge = C4Projection.project(graph, C4Level.Container, scopeId = "fused:platform:edge")
        assertTrue("fused:host:worker-a" in scopedEdge.nodes)
        assertTrue("fused:host:worker-b" in scopedEdge.nodes)
        assertTrue(scopedEdge.nodes.values.any { it.attributes["c4External"] == "true" }, "Scoped view keeps 1-hop external stubs")
        val crumbs = C4Projection.breadcrumbs(graph, C4Level.Component, scopeId = "fused:host:worker-a")
        assertEquals(listOf("System", "Edge Platform", "Worker A"), crumbs.map { it.label })

        // Duplicate labels across sibling scopes get disambiguated with parent context.
        val dupScopes = listOf(
            ScopeShape("system", "System", parent = null),
            ScopeShape("sys:alpha", "Alpha", parent = "system"),
            ScopeShape("alpha:identity", "Identity", parent = "sys:alpha"),
            ScopeShape("sys:beta", "Beta", parent = "system"),
            ScopeShape("beta:identity", "Identity", parent = "sys:beta"),
        )
        val dupGraph = AppGraph(
            GraphShape(
                dupScopes,
                listOf(
                    NodeShape("a1", "alpha:identity", "AlphaAuth", "Service", NodeKind.Service),
                    NodeShape("b1", "beta:identity", "BetaAuth", "Service", NodeKind.Service),
                ),
                emptyList(),
                emptyList(),
            ),
            GraphSource.System,
        )
        val dupContainers = C4Projection.project(dupGraph, C4Level.Container)
        val labels = dupContainers.nodes.values.map { it.label }.toSet()
        assertEquals(setOf("Alpha / Identity", "Beta / Identity"), labels)

        // Component projection drops Route nodes and collapses crowded scopes into role component buckets.
        val component = C4Projection.project(graph, C4Level.Component)
        assertTrue(component.nodes.values.none { it.kind == NodeKind.Route })
        assertTrue(component.nodes.size < nodes.count { it.kind != NodeKind.Route },
            "Crowded scope should collapse fine-grained code nodes: ${component.nodes.keys}")
        assertTrue(component.nodes.values.any { it.attributes["c4Members"] == "10" })
    }

    private fun sampleAppGraph(source: GraphSource): AppGraph {
        val scopes = listOf(
            ScopeShape("root", "Workspace", parent = null),
            ScopeShape("sys:auth", "Auth System", parent = "root"),
            ScopeShape("ctr:auth-api", "Auth API", parent = "sys:auth"),
            ScopeShape("ctr:auth-db", "Auth DB", parent = "sys:auth"),
            ScopeShape("sys:billing", "Billing System", parent = "root"),
            ScopeShape("ctr:billing-worker", "Billing Worker", parent = "sys:billing"),
        )
        val nodes = listOf(
            NodeShape(id = "auth-service", label = "AuthService", type = "AuthService", scope = "ctr:auth-api", kind = NodeKind.Service),
            NodeShape(id = "auth-store", label = "AuthStore", type = "AuthStore", scope = "ctr:auth-db", kind = NodeKind.Store),
            NodeShape(id = "billing-actor", label = "BillingActor", type = "BillingActor", scope = "ctr:billing-worker", kind = NodeKind.Actor),
        )
        val wires = listOf(
            WireShape("auth-store", "store", "auth-service", "store", "AuthStore"),
            WireShape("auth-service", "token", "billing-actor", "token", "Token"),
        )
        return AppGraph(GraphShape(scopes, nodes, wires, emptyList()), source)
    }
}
