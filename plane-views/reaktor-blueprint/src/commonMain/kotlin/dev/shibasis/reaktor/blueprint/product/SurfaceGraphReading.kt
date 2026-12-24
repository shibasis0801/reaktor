package dev.shibasis.reaktor.blueprint.product

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.canvas.GraphLevels
import dev.shibasis.reaktor.blueprint.canvas.WireStrength

/**
 * How a map whose zoom changes sizes only reads from afar, from near and in between. The defaults leave a map as it
 * was before these options existed.
 */
@Immutable
data class SurfaceGraphReading(
    /**
     * Zooms between which cards change from tiles with named landmarks to plates, and from plates to pages with rows.
     * Null keeps one face at every zoom. With tiers, cards are laid out by
     * [BlueprintPlate][dev.shibasis.reaktor.blueprint.BlueprintPlate].
     */
    val tiers: GraphLevels? = null,
    val wiring: SurfaceGraphWiring = SurfaceGraphWiring.Standard,

    /**
     * In a view narrower than this, an area's name lies inside its frame and never over a neighbour. [Dp.Infinity]
     * keeps it there in every view.
     */
    val dockBelow: Dp = 0.dp,

    /** How the whole scene is framed when it opens. Null fits all of it, however small it becomes. */
    val framing: SurfaceGraphFraming? = null,
) {
    companion object {
        val Standard = SurfaceGraphReading()
    }
}

/** A scene opens so that it fills [share] of the view, at a zoom from [least] to [most]. */
@Immutable
data class SurfaceGraphFraming(val share: Double = 0.7, val least: Double = 0.85, val most: Double = 1.4)

/** How strongly wires are drawn, at rest and while something is in focus. Every strength is an opacity. */
@Immutable
data class SurfaceGraphWiring(
    val resting: Float = WireStrength.Resting,
    val trunk: Float = WireStrength.Trunk,
    val quiet: Float = WireStrength.Quiet,
    val focused: Float = WireStrength.Focused,

    /** Whether wires say something about themselves while nothing is in focus. */
    val restingLabels: Boolean = true,

    /** Whether wires at rest keep a strip of canvas on both sides. Beside a faint wire it would outshine the wire. */
    val restingCasing: Boolean = true,
) {
    companion object {
        val Standard = SurfaceGraphWiring()

        /** Wires are a faint grain until a card, a port or a wire is in focus. Only then do they speak. */
        val Whisper = SurfaceGraphWiring(
            resting = 0.12f, trunk = 0.12f, quiet = 0.05f, restingLabels = false, restingCasing = false,
        )
    }
}
