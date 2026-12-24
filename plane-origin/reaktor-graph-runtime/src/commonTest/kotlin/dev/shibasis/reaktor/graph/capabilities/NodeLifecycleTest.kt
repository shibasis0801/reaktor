package dev.shibasis.reaktor.graph.capabilities

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NodeLifecycleTest {
    @Test
    fun nodeLifecycleIsValidAndMatchesExactEightEdges() {
        val exploration = NodeLifecycle.assertValid()

        val expected = setOf(
            Lifecycle.Created to Lifecycle.Restoring,
            Lifecycle.Restoring to Lifecycle.Attaching,
            Lifecycle.Attaching to Lifecycle.Saving,
            Lifecycle.Saving to Lifecycle.Restoring,
            Lifecycle.Saving to Lifecycle.Destroying,
            Lifecycle.Created to Lifecycle.Destroying,
            Lifecycle.Attaching to Lifecycle.Destroying,
            Lifecycle.Restoring to Lifecycle.Destroying,
        )

        for (from in Lifecycle.entries) {
            for (to in Lifecycle.entries) {
                assertEquals(
                    (from to to) in expected,
                    NodeLifecycle.allows(from, to),
                    "Mismatch for $from -> $to",
                )
            }
        }

        assertEquals(
            listOf(NodeLifecycle.restore, NodeLifecycle.attach, NodeLifecycle.save),
            exploration.shortestPath(Lifecycle.Saving)?.map { it.move },
        )
        assertTrue(NodeLifecycle.tla("NodeLifecycle").contains("MODULE NodeLifecycle"))
    }

    @Test
    fun illegalTransitionsKeepStateSilentAndRecordEvidence() {
        val observed = mutableListOf<Pair<Lifecycle, Lifecycle>>()
        val illegal = mutableListOf<Pair<Lifecycle, Lifecycle>>()
        val capability = object : LifecycleCapabilityImpl() {
            override fun onTransition(previous: Lifecycle, next: Lifecycle) {
                observed += previous to next
            }

            override fun onIllegalTransition(current: Lifecycle, attempted: Lifecycle) {
                illegal += current to attempted
            }
        }

        capability.transition(Lifecycle.Attaching)
        assertEquals(Lifecycle.Created, capability.lifecycle.value)
        assertTrue(observed.isEmpty())
        assertEquals(listOf(Lifecycle.Created to Lifecycle.Attaching), illegal)
        assertEquals(
            listOf(IllegalLifecycleTransition(Lifecycle.Created, Lifecycle.Attaching)),
            capability.illegalTransitions,
        )

        assertTrue(capability.transition(NodeLifecycle.restore))
        assertTrue(capability.transition(NodeLifecycle.attach))
        assertTrue(capability.transition(NodeLifecycle.destroy))
        assertFalse(capability.transition(NodeLifecycle.restore))

        // Repeated Destroying is an idempotent no-op, not a new transition or illegal violation.
        capability.transition(Lifecycle.Destroying)
        assertEquals(
            listOf(
                Lifecycle.Created to Lifecycle.Restoring,
                Lifecycle.Restoring to Lifecycle.Attaching,
                Lifecycle.Attaching to Lifecycle.Destroying,
            ),
            observed,
        )
        assertEquals(1, capability.illegalTransitions.size)
    }
}
