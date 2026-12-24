package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.state.assertValid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScopeProjectionTest {

    @Test
    fun scopeDepthMachinePassesFormalValidationAndTransitions() {
        ScopeDepthMachine.assertValid()
        assertEquals(ScopeDepth.Subsystems, ScopeDepth.Overview.drillDown())
        assertEquals(ScopeDepth.Detailed, ScopeDepth.Subsystems.drillDown())
        assertEquals(ScopeDepth.Detailed, ScopeDepth.Detailed.drillDown())
        assertEquals(ScopeDepth.Subsystems, ScopeDepth.Detailed.stepUp())
        assertEquals(ScopeDepth.Overview, ScopeDepth.Subsystems.stepUp())
        assertEquals(ScopeDepth.Overview, ScopeDepth.Overview.stepUp())
    }

    @Test
    fun overviewCollapsesTopLevelScopesWithFourPartSummaryAndBoundaryPorts() {
        val graph = sampleMultiScopeGraph()

        val overview = ScopeProjection.project(graph, ScopeDepth.Overview)
        assertEquals(setOf("sys:edge", "sys:data", "sys:client"), overview.nodes.keys)
        assertTrue(overview.nodes.values.none { it.label == "Compute and data" })

        val edgeCard = overview.nodes.getValue("sys:edge")
        assertEquals("3", edgeCard.attributes["scopeNodeCount"])
        assertTrue(edgeCard.attributes["scopeKinds"].orEmpty().contains("svc"))
        assertEquals("1", edgeCard.attributes["scopeProblems"])
        assertEquals("1 live", edgeCard.attributes["scopeLiveRps"])
        assertEquals("4", edgeCard.attributes["scopeStubs"])
        assertTrue(edgeCard.ports.isNotEmpty(), "Collapsed scope card must retain boundary ports")
        assertTrue(overview.wires.any { ScopeProjection.summaryLabel(it)?.startsWith("SQL") == true })
        assertTrue(overview.wires.any { ScopeProjection.summaryLabel(it)?.startsWith("HTTP") == true })
    }

    @Test
    fun subsystemsExpandsDepthTwoWithParentBoundaryFrames() {
        val graph = sampleMultiScopeGraph()

        val subsystems = ScopeProjection.project(graph, ScopeDepth.Subsystems)
        assertEquals(
            setOf("sub:auth", "sub:billing", "sys:data", "sys:client"),
            subsystems.nodes.keys,
        )
        assertTrue("sys:edge" in subsystems.scopes, "Multi-subsystem parent boundary frame must be kept")
        assertEquals("sys:edge", subsystems.nodes.getValue("sub:auth").scope)
        assertEquals("sys:edge", subsystems.nodes.getValue("sub:billing").scope)
        assertEquals(graph.root.id, subsystems.nodes.getValue("sys:data").scope)
        assertTrue(subsystems.wires.all { ScopeProjection.summaryLabel(it) != null })
    }

    @Test
    fun detailedReturnsFullLeafGraph() {
        val graph = sampleMultiScopeGraph()
        val detailed = ScopeProjection.project(graph, ScopeDepth.Detailed)
        assertEquals(graph.nodes.keys, detailed.nodes.keys)
        assertEquals(graph.wires.size, detailed.wires.size)
    }

    @Test
    fun scopedDrillDownRendersHonestExternalBoundaryStubsAndClickableJumpTargets() {
        val graph = sampleMultiScopeGraph()

        val drilled = ScopeProjection.project(graph, ScopeDepth.Subsystems, scopeId = "sys:edge")
        assertTrue("sub:auth" in drilled.nodes)
        assertTrue("sub:billing" in drilled.nodes)
        assertTrue(ScopeProjection.ExternalScopeId in drilled.scopes)

        val externalStubs = drilled.nodes.values.filter { it.attributes["scopeExternal"] == "true" }
        assertTrue(externalStubs.isNotEmpty(), "Drilled view must render external boundary stubs")
        val dataStub = externalStubs.first { it.attributes["scopeId"] == "sys:data" }
        assertTrue(dataStub.type.startsWith("↗ "), "External stub must carry honest edge-count arrow label: ${dataStub.type}")
        assertEquals("2", dataStub.attributes["scopeStubs"])
        assertTrue(dataStub.ports.isNotEmpty(), "External stub card must expose boundary port pins")

        val jump = ScopeProjection.drillTarget(graph, ScopeDepth.Subsystems, "sys:edge", dataStub.id)
        assertEquals(ScopeDepth.Subsystems to "sys:data", jump)
    }

    @Test
    fun drillTargetAdvancesDepthAndBreadcrumbsTrackHierarchy() {
        val graph = sampleMultiScopeGraph()

        val intoEdge = ScopeProjection.drillTarget(graph, ScopeDepth.Overview, null, "sys:edge")
        assertEquals(ScopeDepth.Subsystems to "sys:edge", intoEdge)

        val intoAuth = ScopeProjection.drillTarget(graph, ScopeDepth.Subsystems, "sys:edge", "sub:auth")
        assertEquals(ScopeDepth.Detailed to "sub:auth", intoAuth)

        val atLeaf = ScopeProjection.drillTarget(graph, ScopeDepth.Detailed, "sub:auth", "sub:auth")
        assertNull(atLeaf)

        val overviewCrumbs = ScopeProjection.breadcrumbs(graph, ScopeDepth.Overview, null)
        assertEquals(1, overviewCrumbs.size)
        assertEquals("System", overviewCrumbs.single().label)

        val scopedCrumbs = ScopeProjection.breadcrumbs(graph, ScopeDepth.Detailed, "sub:auth")
        assertEquals(listOf("System", "Edge", "Auth"), scopedCrumbs.map { it.label })
        assertEquals(listOf(null, "sys:edge", "sub:auth"), scopedCrumbs.map { it.scopeId })
        assertNotNull(scopedCrumbs.last().depth)
    }

    private fun sampleMultiScopeGraph(): AppGraph {
        val scopes = listOf(
            ScopeShape("system", "System", parent = null),
            ScopeShape("fused:resources", "Compute and data", parent = "system"),
            ScopeShape("sys:edge", "Edge", parent = "fused:resources"),
            ScopeShape("sub:auth", "Auth", parent = "sys:edge"),
            ScopeShape("sub:billing", "Billing", parent = "sys:edge"),
            ScopeShape("sys:data", "Data", parent = "fused:resources"),
            ScopeShape("sys:client", "Client", parent = "system"),
        )
        val nodes = listOf(
            NodeShape(
                id = "auth-api",
                scope = "sub:auth",
                label = "AuthApi",
                type = "Service",
                kind = NodeKind.Service,
                ports = listOf(
                    PortShape("missingDep", "Config", provides = false, wiring = PortWiring.Unmatched),
                ),
                attributes = mapOf("truth" to "Source + Live"),
            ),
            NodeShape(
                id = "auth-worker",
                scope = "sub:auth",
                label = "AuthWorker",
                type = "Worker",
                kind = NodeKind.Service,
            ),
            NodeShape(
                id = "billing-api",
                scope = "sub:billing",
                label = "BillingApi",
                type = "Service",
                kind = NodeKind.Service,
            ),
            NodeShape(
                id = "users-table",
                scope = "sys:data",
                label = "users",
                type = "Table",
                kind = NodeKind.Store,
            ),
            NodeShape(
                id = "login-screen",
                scope = "sys:client",
                label = "LoginScreen",
                type = "Screen",
                kind = NodeKind.Screen,
            ),
        )
        val wires = listOf(
            WireShape(consumer = "auth-worker", consumerPort = "auth", provider = "auth-api", providerPort = "out", type = "rpc"),
            WireShape(consumer = "auth-api", consumerPort = "reads · users", provider = "users-table", providerPort = "sql", type = "sql"),
            WireShape(consumer = "billing-api", consumerPort = "reads · users", provider = "users-table", providerPort = "sql", type = "sql"),
            WireShape(consumer = "login-screen", consumerPort = "http", provider = "auth-api", providerPort = "https", type = "http"),
            WireShape(consumer = "login-screen", consumerPort = "http2", provider = "billing-api", providerPort = "https", type = "http"),
        )
        return AppGraph(GraphShape(scopes, nodes, wires, emptyList()), GraphSource.System)
    }
}
