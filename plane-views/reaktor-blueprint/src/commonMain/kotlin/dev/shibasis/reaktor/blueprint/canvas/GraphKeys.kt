package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.surface.Availability
import dev.shibasis.reaktor.surface.Chord
import dev.shibasis.reaktor.surface.Command
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.KeyName

internal object GraphKeys {
    val HopDown = CommandId("graph-hop-down")
    val HopUp = CommandId("graph-hop-up")
    val Inspect = CommandId("graph-inspect")
    val Rise = CommandId("graph-rise")
    val Fit = CommandId("graph-fit")
    val Reset = CommandId("graph-reset")

    fun commands(cards: Int, focused: Boolean, rises: Boolean): CommandSet {
        fun ready(on: Boolean, reason: String) = if (on) Availability.Available else Availability.Unavailable(reason)
        val hops = ready(cards > 0, "The graph has no cards")
        return CommandSet(
            listOf(
                Command(HopDown, "Next card downstream", Chord.Of(KeyName.Tab), availability = hops),
                Command(HopUp, "Previous card upstream", Chord.Of(KeyName.Tab, shift = true), availability = hops),
                Command(Inspect, "Inspect the focused card", Chord.Of(KeyName.Enter),
                    availability = ready(focused, "No card is focused")),
                Command(Rise, "Up one level", Chord.Of(KeyName.Escape),
                    availability = ready(rises, "Already at the top level")),
                Command(Fit, "Fit the graph", Chord.Of(KeyName.F)),
                Command(Reset, "Reset the zoom", Chord.Of(KeyName.Digit0)),
            ),
        )
    }
}

internal class HopCursor {
    private var at by mutableStateOf<String?>(null)
    private var base: String? = null

    fun current(selected: String?, hops: Lazy<GraphHops>): String? {
        val focus = if (selected != base) selected else at ?: selected
        return focus?.takeIf { !hops.isInitialized() || it in hops.value }
    }

    fun moved(to: String, selected: String?) {
        base = selected
        at = to
    }

    fun clear(selected: String?) {
        base = selected
        at = null
    }
}

internal class GraphNavigation(
    val hops: Lazy<GraphHops>,
    private val cards: Int,
    private val focus: () -> String?,
    private val rises: Boolean,
    val bounds: (String) -> Bounds?,
    val hop: (String) -> Unit,
    val inspect: (String) -> Unit,
    val rise: () -> Unit,
) {
    val focused: String? get() = focus()

    val commands: CommandSet
        get() {
            val held = focused != null
            return GraphKeys.commands(cards, held, rises || held)
        }

    fun step(down: Boolean): String? = if (down) hops.value.downstream(focused) else hops.value.upstream(focused)

    fun navigate(command: CommandId, state: GraphCanvasState): Boolean {
        when (command) {
            GraphKeys.HopDown -> step(down = true)?.let(hop)
            GraphKeys.HopUp -> step(down = false)?.let(hop)
            GraphKeys.Inspect -> focused?.let(inspect)
            GraphKeys.Rise -> rise()
            GraphKeys.Fit -> state.overview()
            GraphKeys.Reset -> focused?.let(bounds)?.let { state.zoomTo(1.0, it.x, it.y, it.width, it.height) }
                ?: state.zoomTo(1.0)
            else -> return false
        }
        return true
    }
}
