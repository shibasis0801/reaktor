package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.canvas.GraphLevels

/** What a host asks of the graph below it, beyond the graph's own data. The defaults change nothing. */
@Immutable
internal data class BlueprintMapOptions(
    /** Zooms between which a size-only map changes how much its cards tell. Null keeps one face at every zoom. */
    val tiers: GraphLevels? = null,

    /** In a view narrower than this, the name of an area lies inside its frame. [Dp.Infinity] keeps it there always. */
    val dockBelow: Dp = 0.dp,

    /** Whether an editor brings its own minimap and the buttons for it. */
    val embeddedControls: Boolean = true,
)

internal val LocalBlueprintMapOptions = staticCompositionLocalOf { BlueprintMapOptions() }
