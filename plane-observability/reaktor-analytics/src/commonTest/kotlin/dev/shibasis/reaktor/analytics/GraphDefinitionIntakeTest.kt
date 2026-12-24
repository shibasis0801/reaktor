package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.graph.core.*
import dev.shibasis.reaktor.service.ServiceExecutionPhase
import dev.shibasis.reaktor.service.ServiceSpan
import kotlin.test.*

class GraphDefinitionIntakeTest {
    private fun runtime() = GraphShape(listOf(ScopeShape("activation", "Example", backStack = listOf("live"))),
        listOf(NodeShape("live", "activation", "Messaging", "MessagingNode", NodeKind.Node,
            lifecycle = "Active", attributes = mapOf("private" to "device-value"))), emptyList(), emptyList()).withDefinitionIdentity()

    private fun request(shape: GraphShape) = EventBatch(listOf(AnalyticsEvent("client_service_span", 1, "session",
        span = ServiceSpan("1".repeat(32), "2".repeat(16), phase = ServiceExecutionPhase.CLIENT,
            island = "example-client", contract = "example.messaging", operation = "send", startedMillis = 1,
            durationMillis = 1.0, status = 200, graphDigest = shape.definitionDigest))), graphDefinition = shape)

    @Test fun exactCanonicalDefinitionIsAcceptedWithoutActivationOrPrivateAttributes() {
        val canonical = runtime().definitionArtifact()
        assertEquals(canonical, request(canonical).validatedGraphDefinition(true))
        assertFalse(canonical.nodes.single().attributes.containsKey("private"))
        assertNull(canonical.nodes.single().lifecycle)
        assertTrue(canonical.scopes.single().backStack.isEmpty())
        assertEquals(canonical.nodes.single().definitionId, canonical.nodes.single().id)
    }

    @Test fun alteredTopologyAndRuntimeSnapshotsAreRejected() {
        val canonical = runtime().definitionArtifact()
        assertFailsWith<IllegalArgumentException> { request(runtime()).validatedGraphDefinition(true) }
        val altered = canonical.copy(nodes = canonical.nodes.map { it.copy(type = "OtherNode") })
        assertFailsWith<IllegalArgumentException> { request(altered).validatedGraphDefinition(true) }
    }

    @Test fun anonymousOrUnreferencedDefinitionsAreRejected() {
        val canonical = runtime().definitionArtifact()
        assertFailsWith<IllegalArgumentException> { request(canonical).validatedGraphDefinition(false) }
        assertFailsWith<IllegalArgumentException> { EventBatch(graphDefinition = canonical).validatedGraphDefinition(true) }
        assertNull(EventBatch().validatedGraphDefinition(false))
    }
}
