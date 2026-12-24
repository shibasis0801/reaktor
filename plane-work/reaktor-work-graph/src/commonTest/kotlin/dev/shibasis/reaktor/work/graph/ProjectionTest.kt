package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.WireShape
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectionTest {
    @Test
    fun theSnapshotDrawsAsAGraphShape() {
        val project = Project()
        val client = project.actor("client")
        val builder = project.actor("builder")
        val done = project.flag("done").second
        val c = client.agree(Terms(builder.actor, client.actor, done, estimatedMillis = 60_000, category = "build"), builder)
        val snapshot = project.snapshot
        val shape = snapshot.toGraphShape()

        assertEquals("work-graph@${snapshot.revision}", shape.definitionDigest)
        assertTrue(shape.scopes.any { it.id == project.scope.address() && it.parent == ROOT.address() })
        assertEquals(snapshot.elements().count { it.second !is Scope }, shape.nodes.size)

        val node = shape.nodes.single { it.id == c.address() }
        assertEquals(NodeKind.Workflow, node.kind)
        assertEquals(project.scope.address(), node.scope)
        assertEquals(listOf("self", "debtor", "creditor", "consequent", "authority"), node.ports.map { it.key })
        assertEquals("ACTIVE", node.attributes["state"])
        assertEquals("60000", node.attributes["estimatedMillis"])
        assertEquals("build", node.attributes["category"])

        assertTrue(WireShape(c.address(), "debtor", builder.actor.address(), "self", "COMMITS") in shape.wires)
        assertTrue(shape.wires.none { wire -> shape.scopes.any { it.id == wire.provider } })
        assertTrue(shape.wires.all { wire -> shape.nodes.any { it.id == wire.provider } })
        assertEquals(NodeKind.Actor, shape.nodes.single { it.id == client.actor.address() }.kind)
        assertEquals("done is set", shape.nodes.single { it.id == done.address() }.label)
    }
}
