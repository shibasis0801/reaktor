package dev.shibasis.reaktor.graph.capabilities

import dev.shibasis.reaktor.core.capabilities.Capability
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Control phases of a Reaktor graph or node.
 *
 * Legal transitions are governed by [NodeLifecycle] so every check is an O(1),
 * allocation-free table lookup.
 */
enum class Lifecycle {
    Created,
    Restoring,
    Attaching,
    Saving,
    Destroying,
}

/**
 * Canonical [StateMachine] governing [Lifecycle] transitions for graphs and nodes.
 */
object NodeLifecycle : StateMachine<Lifecycle>(
    states = Lifecycle.entries,
    entry = setOf(Lifecycle.Created),
    finals = setOf(Lifecycle.Destroying),
) {
    val restore by move(Lifecycle.Created to Lifecycle.Restoring, Lifecycle.Saving to Lifecycle.Restoring)
    val attach by move(Lifecycle.Restoring, into = Lifecycle.Attaching)
    val save by move(Lifecycle.Attaching, into = Lifecycle.Saving)
    val destroy by move(
        setOf(Lifecycle.Created, Lifecycle.Restoring, Lifecycle.Attaching, Lifecycle.Saving),
        into = Lifecycle.Destroying,
    )
}

/** Recorded when a host attempts a [Lifecycle] transition not permitted by [NodeLifecycle]. */
data class IllegalLifecycleTransition(
    val current: Lifecycle,
    val attempted: Lifecycle,
)

interface LifecycleCapability : Capability {
    val lifecycle: MutableStateFlow<Lifecycle>
    val lifecycleMachine: StateMachine<Lifecycle>
        get() = NodeLifecycle
    val illegalTransitions: List<IllegalLifecycleTransition>
        get() = emptyList()

    fun transition(move: Move.To<Lifecycle>): Boolean {
        val target = lifecycleMachine.next(lifecycle.value, move) ?: return false
        transition(target)
        return lifecycle.value == target
    }

    fun transition(next: Lifecycle) {
        var previous = lifecycle.value
        var moved = false
        var illegal = false
        lifecycle.update { old ->
            previous = old
            if (old == next) {
                moved = false
                illegal = false
                old
            } else if (lifecycleMachine.allows(old, next)) {
                moved = true
                illegal = false
                next
            } else {
                moved = false
                illegal = true
                old
            }
        }
        if (moved) {
            onTransition(previous, next)
        } else if (illegal) {
            recordIllegalTransition(previous, next)
            onIllegalTransition(previous, next)
        }
    }

    fun onTransition(previous: Lifecycle, next: Lifecycle) {}

    fun onIllegalTransition(current: Lifecycle, attempted: Lifecycle) {}

    fun recordIllegalTransition(current: Lifecycle, attempted: Lifecycle) {}
}

open class LifecycleCapabilityImpl : LifecycleCapability {
    override val lifecycle: MutableStateFlow<Lifecycle> = MutableStateFlow(Lifecycle.Created)
    private val recordedIllegal = MutableStateFlow<List<IllegalLifecycleTransition>>(emptyList())

    override val illegalTransitions: List<IllegalLifecycleTransition>
        get() = recordedIllegal.value

    override fun recordIllegalTransition(current: Lifecycle, attempted: Lifecycle) {
        val event = IllegalLifecycleTransition(current = current, attempted = attempted)
        recordedIllegal.update { existing ->
            if (existing.size >= MAX_ILLEGAL_TRANSITIONS) {
                existing.drop(existing.size - MAX_ILLEGAL_TRANSITIONS + 1) + event
            } else {
                existing + event
            }
        }
    }

    override fun close() {
        lifecycle.value = Lifecycle.Destroying
    }

    companion object {
        internal const val MAX_ILLEGAL_TRANSITIONS: Int = 64
    }
}
