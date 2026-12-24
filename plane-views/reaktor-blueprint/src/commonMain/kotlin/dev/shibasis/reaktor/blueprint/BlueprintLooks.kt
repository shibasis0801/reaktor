package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import dev.shibasis.reaktor.blueprint.canvas.GraphLevels
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.surface.compose.TooltipAppearance

enum class BlueprintTitle { Whole, Words, Hidden }

enum class BlueprintTier { Overview, Middle, Detail }

data class BlueprintReading(
    val level: Int, val smallest: Double, val titles: Map<BlueprintTitle, Int>, val tiers: Map<BlueprintTier, Int> = emptyMap(),
    val legible: Int = 0, val groups: Int = 0, val named: Int = 0, val unnamed: List<String> = emptyList(),
) {
    operator fun get(title: BlueprintTitle): Int = titles[title] ?: 0
    operator fun get(tier: BlueprintTier): Int = tiers[tier] ?: 0
}

enum class BlueprintFace {
    Code, Prose;

    companion object {
        const val Key = "face"
        const val ProseRows = 5

        fun of(node: NodeShape): BlueprintFace = entries.firstOrNull { it.name.equals(node.attributes[Key], ignoreCase = true) } ?: Code

        fun rows(node: NodeShape, pinned: Int): Int = if (of(node) == Prose) maxOf(pinned, ProseRows) else pinned
    }
}

data class BlueprintMark(
    val text: String,
    val color: Color,
    val kind: Kind = Kind.Tag,
    val encoding: BlueprintVisualEncoding? = null,
    val accessibleLabel: String? = null,
) {
    enum class Kind { Tag, Badge, Pill, Dot }
}

data class BlueprintChoice(val checked: Boolean, val tag: String, val change: (Boolean) -> Unit)

data class BlueprintPinLook(val color: Color, val text: String, val textColor: Color, val filled: Boolean, val chip: Boolean = false, val selected: Boolean = false, val marks: List<BlueprintMark> = emptyList(), val tag: String? = null, val choice: BlueprintChoice? = null, val icon: ImageVector? = null, val connected: Boolean = true)

/** [done] says that the row is finished. [input] and [output] are the colours of wires of its own, if it has any. */
data class BlueprintRowLook(
    val id: String,
    val content: BlueprintPinLook,
    val onClick: (() -> Unit)? = null,
    val trailingCells: List<BlueprintPinLook> = emptyList(),
    val done: Boolean = false,
    val input: Color? = null,
    val output: Color? = null,
)

data class BlueprintCardAction(val id: String, val label: String, val icon: ImageVector, val onInvoke: () -> Unit)

/** The outline of a card. It tells kinds of card apart without colour or text. */
enum class BlueprintCardShape { Plain, Spine, CutCorner, Stack, Chamfered }

/** How one arc of a ring is drawn. Each mark reads without its colour. */
enum class BlueprintRingMark { Solid, Hatched, Dotted, Hollow, Broken, Double, Diamond }

/** One arc of a ring. [share] is a measured part of the whole, from 0 to 1. */
data class BlueprintRingArc(val mark: BlueprintRingMark, val share: Float, val color: Color)

/** A small ring that sums up a card. Without arcs it is a thin empty circle. [label] says in words what it shows. */
data class BlueprintRing(val arcs: List<BlueprintRingArc>, val label: String)

/**
 * The edge of a card where it tells the state of the card, by colour and by pattern alike. An [open] edge has a gap in
 * its top and its bottom, the way a switch lies open.
 */
data class BlueprintRim(val color: Color, val stroke: StrokePattern = StrokePattern.Solid, val open: Boolean = false)

/** Something on a card that waits for the reader, such as "3 due". */
data class BlueprintCardAlert(val text: String, val color: Color, val label: String = text)

/** A few words at the foot of a card, in the colour of what they count. [brief] stands in where room is short. */
data class BlueprintFootnote(val text: String, val color: Color, val brief: String = text)

/**
 * What a card tells on a map with reading tiers. From afar only cards with a [prominence] above 0 are named, the
 * highest first. A plate ends in [footnotes]. A page lists [preview], the first rows of a closed card, and says in
 * [more] what it leaves out.
 */
data class BlueprintPlateLook(
    val prominence: Int = 0,
    val footnotes: List<BlueprintFootnote> = emptyList(),
    val preview: List<BlueprintRowLook> = emptyList(),
    val more: String? = null,
)

data class BlueprintCardLook(
    val tone: Color,
    val icon: ImageVector?,
    val title: String,
    val subtitle: String,
    val subtitleMono: Boolean = false,
    val selected: Boolean = false,
    val outline: Color? = null,
    val folded: String? = null,
    val marks: List<BlueprintMark> = emptyList(),
    val pins: List<BlueprintPinLook?> = emptyList(),
    val tag: String? = null,
    val action: String? = null,
    val image: androidx.compose.ui.graphics.ImageBitmap? = null,
    val imageDescription: String? = null,
    val imageHighlight: androidx.compose.ui.geometry.Rect? = null,
    val muted: Boolean = false,
    val choice: BlueprintChoice? = null,
    val face: BlueprintFace = BlueprintFace.Code,
    val eyebrow: String? = null,
    val progress: Float? = null,
    val agent: BlueprintAgent? = null,
    val actions: List<BlueprintCardAction> = emptyList(),
    val rows: List<BlueprintRowLook> = emptyList(),
    val titleContent: (@Composable (TextStyle) -> Unit)? = null,
    val markContent: Map<BlueprintMark, @Composable () -> Unit> = emptyMap(),
    val fill: Color? = null,
    val heldSince: Long? = null,
    val leaseUntil: Long? = null,
    val summary: List<String> = emptyList(),
    val shape: BlueprintCardShape = BlueprintCardShape.Plain,
    val ring: BlueprintRing? = null,
    val alert: BlueprintCardAlert? = null,
    val plate: BlueprintPlateLook? = null,
    val rim: BlueprintRim? = null,
) {
    internal val hasHeaderContent: Boolean get() = titleContent != null || markContent.isNotEmpty()
    val drawsControls: Boolean get() = hasHeaderContent || choice != null || actions.isNotEmpty() || pins.any { it?.choice != null } || rows.any { it.onClick != null || it.content.choice != null }
}

internal fun BlueprintCardLook.atTime(now: Long): BlueprintCardLook {
    val since = heldSince ?: return this
    val minutes = ((now - since).coerceAtLeast(0L) / 60000)
    val elapsed = when {
        leaseUntil?.let { it <= now } == true -> "lease lapsed"
        minutes >= 1440 -> "${minutes / 1440}d ${minutes / 60 % 24}h"
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
        minutes > 0 -> "${minutes}m"
        else -> "just now"
    }
    return copy(subtitle = "$subtitle · $elapsed")
}

/** [progress] is the finished share of what the frame holds. Its header shows it as a bar. Null shows none. */
data class BlueprintFrameLook(
    val icon: ImageVector,
    val count: String,
    val lit: Color? = null,
    val marks: List<BlueprintMark> = emptyList(),
    val tag: String? = null,
    val muted: Boolean = false,
    val selected: Boolean = false,
    val titleContent: (@Composable (TextStyle) -> Unit)? = null,
    val markContent: Map<BlueprintMark, @Composable () -> Unit> = emptyMap(),
    val summary: List<String> = emptyList(),
    val accentBar: Color? = null,
    val zoomLevels: GraphLevels? = null,
    val progress: Float? = null,
) {
    internal val hasHeaderContent: Boolean get() = titleContent != null || markContent.isNotEmpty()
}

class BlueprintTip(val appearance: TooltipAppearance? = null, val content: @Composable () -> Unit)
