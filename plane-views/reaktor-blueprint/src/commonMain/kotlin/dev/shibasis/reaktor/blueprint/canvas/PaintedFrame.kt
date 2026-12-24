package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import dev.shibasis.composeflow.model.Viewport

/**
 * What the last frame really painted, in surface units (CSS pixels in a browser), so that a check can compare the
 * picture with the graph. Titles and ports are listed for graphs whose zoom changes sizes only.
 */
@Immutable
data class PaintedFrame(
    val camera: Viewport,
    val presentation: GraphPresentation,
    val cards: List<PaintedCard>,
    val titles: List<PaintedTitle>,
    val ports: List<PaintedPort>,
    val wires: List<PaintedWire>,
    val areas: List<PaintedArea> = emptyList(),
)

/** An area in view. [name] is where its name lies while that is written over the map, and not in the area's header. */
@Immutable
data class PaintedArea(val key: String, val box: Rect, val name: Rect?)

@Immutable
data class PaintedCard(val id: String, val box: Rect)

/** [size] is the height of the letters. [box] is the space the drawn text takes. */
@Immutable
data class PaintedTitle(val card: String, val text: String, val box: Rect, val size: Double, val strength: Float)

/**
 * [anchor] is where wires end. [reach] is how far from it a press still counts. A [strip] is a length of the card's
 * edge that stands for the port while its card is too small to draw it whole.
 */
@Immutable
data class PaintedPort(
    val card: String,
    val key: String,
    val provides: Boolean,
    val anchor: Offset,
    val box: Rect,
    val reach: Double,
    val strip: Boolean = false,
)

@Immutable
data class PaintedWire(
    val id: String,
    val members: List<String>,
    val from: String,
    val to: String,
    val points: List<Offset>,
    val strength: Float,
    val color: Color = Color.Unspecified,
)
