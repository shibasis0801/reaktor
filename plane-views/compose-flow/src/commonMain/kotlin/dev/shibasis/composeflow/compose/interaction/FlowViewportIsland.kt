package dev.shibasis.composeflow.compose.interaction

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.compose.Island
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.findReaktorElementId
import dev.shibasis.reaktor.surface.compose.reaktorElement

/**
 * Default identity and accessibility label values for [FlowViewportIsland].
 */
object FlowViewportIslandDefaults {
    const val Id: String = "flow-viewport"
    const val Label: String = "Flow viewport"
}

/**
 * Identity, accessibility label, and command contract for a flow viewport [Island].
 */
data class FlowViewportIslandSpec(
    val id: String = FlowViewportIslandDefaults.Id,
    val label: String = FlowViewportIslandDefaults.Label,
    val commands: CommandSet = CommandSet(emptyList()),
    val focusable: Boolean = true,
)

/**
 * Hosts a flow viewport inside an [Island] boundary so keyboard focus obeys the Escape-then-Tab
 * hatch and native gesture subscriptions tear down deterministically on [epoch] bumps or disposal.
 */
@Composable
fun FlowViewportIsland(
    modifier: Modifier = Modifier,
    spec: FlowViewportIslandSpec = FlowViewportIslandSpec(),
    epoch: Long = LocalIslandEpoch.current,
    onInvoke: (CommandId) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val withIdentity = if (modifier.findReaktorElementId() == null) {
        modifier.reaktorElement(spec.id)
    } else {
        modifier
    }
    val islandModifier = withIdentity.semantics { contentDescription = spec.label }
    Island(
        commands = spec.commands,
        onInvoke = onInvoke,
        modifier = islandModifier,
        focusable = spec.focusable,
        epoch = epoch,
        content = content,
    )
}
