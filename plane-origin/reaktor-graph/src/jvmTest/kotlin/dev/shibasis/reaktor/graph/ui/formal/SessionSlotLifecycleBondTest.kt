package dev.shibasis.reaktor.graph.ui.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.ui.SessionSlot
import kotlin.test.Test
import kotlin.test.assertSame
import kotlinx.coroutines.flow.MutableStateFlow

class SessionSlotLifecycleBondTest {
    @Test
    fun previewPublishesOneGraphAndCloseClearsIt() {
        val root = Graph()
        val trace = Projection("session-slot", "SessionSlotLifecycle")
        val graph = Graph(parentGraph = root)
        val slot = SessionSlot(root, "/session", MutableStateFlow<String?>(null)) { graph }
        root.attach(slot)
        fun current() = if (slot.child.value == null) 0 else 1
        try {
            trace.record("Init", """"current":${current()}""")
            trace.record("EmitIdentity", """"current":${current()}""", """{"id":"u1"}""")
            slot.preview("u1")
            assertSame(graph, slot.child.value)
            val build = """{"b":{"g":1,"ep":1,"id":"u1"}}"""
            trace.record("PublishBuild", """"current":${current()}""", build)
            slot.close()
            trace.record("CloseSlot", """"current":${current()}""")
            trace.compare()
        } finally {
            root.close()
        }
    }
}
