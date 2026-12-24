package dev.shibasis.reaktor.blueprint.product

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.BlueprintCardAlert
import dev.shibasis.reaktor.blueprint.BlueprintCardShape
import dev.shibasis.reaktor.blueprint.BlueprintRing
import dev.shibasis.reaktor.blueprint.Blueprint
import dev.shibasis.reaktor.blueprint.BlueprintAgent
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintFace
import dev.shibasis.reaktor.blueprint.BlueprintFootnote
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintGraph
import dev.shibasis.reaktor.blueprint.BlueprintMark
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.BlueprintRim
import dev.shibasis.reaktor.blueprint.BlueprintSceneHost
import dev.shibasis.reaktor.blueprint.BlueprintSceneScope
import dev.shibasis.reaktor.blueprint.LocalBlueprintAuthority
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.WireLight
import dev.shibasis.reaktor.blueprint.editor.Selection
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlin.concurrent.Volatile

/** Product-owned labels and tones; the graph only arranges and paints them. */
data class SurfaceGraphBadge(val text: String, val background: Color, val foreground: Color, val rounded: Boolean = false)
data class SurfaceGraphRow(val id: String, val title: String, val key: String = id, val aliases: List<String> = emptyList(),
    val badges: List<SurfaceGraphBadge> = emptyList(), val marker: Color? = null, val background: Color? = null, val completed: Boolean = false,
    val input: Color? = null, val output: Color? = null)

/**
 * What a node tells on a map with reading tiers. From afar only nodes with a [prominence] above 0 are named, the
 * highest first. [preview] holds the rows a closed card lists, and [more] says what it leaves out.
 */
data class SurfaceGraphPlate(
    val prominence: Int = 0,
    val footnotes: List<BlueprintFootnote> = emptyList(),
    val preview: List<SurfaceGraphRow> = emptyList(),
    val more: String? = null,
)

/**
 * One port that gathers every wire of a relation in one direction. [key] is the pin the wires are anchored to. The
 * [count] of wires is printed beside it, unless it is 0.
 */
data class SurfaceGraphPort(val key: String, val provides: Boolean, val count: Int, val color: Color, val label: String) {
    internal val tally: String get() = if (count > 0) count.toString() else ""
}

data class SurfaceGraphNode(val id: String, val title: String, val subtitle: String, val scope: String = "", val color: Color? = null,
    val rows: List<SurfaceGraphRow> = emptyList(), val folded: Int = 0, val owner: String = id, val farTitle: String = title, val foldedLabel: String = "units", val symbol: String = "book", val lane: Int = 0,
    val badges: List<SurfaceGraphBadge> = emptyList(), val progress: Float = 0f, val activity: Color? = null, val counts: List<SurfaceGraphCount> = emptyList(),
    val opens: Boolean = false, val icon: ImageVector? = null, val eyebrow: String? = null, val agent: BlueprintAgent? = null, val face: BlueprintFace? = null, val summary: List<String> = emptyList(),
    val shape: BlueprintCardShape = BlueprintCardShape.Plain, val ring: BlueprintRing? = null, val alert: BlueprintCardAlert? = null, val ports: List<SurfaceGraphPort> = emptyList(),
    val plate: SurfaceGraphPlate? = null, val rim: BlueprintRim? = null, val fill: Color? = null) {
    val shownFace: BlueprintFace get() = face ?: if (rows.isEmpty()) BlueprintFace.Prose else BlueprintFace.Code
}
fun SurfaceGraphNode.pins() = rows.mapIndexed { i, row -> Pin(row.key, "", false, BlueprintEngine.HeaderHeight + i * BlueprintEngine.RowHeight + BlueprintEngine.RowHeight / 2, PortWiring.Connected, row.id, row.aliases) }
enum class SurfaceGraphMark { Done, Session, Note }
data class SurfaceGraphCount(val text: String, val mark: SurfaceGraphMark? = null)
/** [progress] is the finished share of what the group holds, shown as a bar in its header. Null shows none. */
data class SurfaceGraphGroup(val key: String, val title: String, val subtitle: String = "", val color: Color? = null, val parent: String? = null, val owner: String? = null, val lanes: Boolean = parent != null, val loose: Boolean = false, val muted: Boolean = false, val opaque: Boolean = false, val summary: List<String> = emptyList(), val icon: ImageVector? = null,
    val progress: Float? = null)

/** [gathers] names the rows whose own wires this one stands for, so that choosing such a row lights it. */
/** [fromPort] and [toPort] name the ports a wire joins, so that it can be followed while its cards are not loaded. */
data class SurfaceGraphLink(
    val id: String,
    val from: String,
    val to: String,
    val label: String = "",
    val proposed: Boolean = false,
    val color: Color? = null,
    val dash: Pair<Float, Float>? = null,
    val encoding: dev.shibasis.reaktor.blueprint.BlueprintVisualEncoding? = null,
    val width: Float? = null,
    val gathers: Set<String> = emptySet(),
    val fromPort: String? = null,
    val toPort: String? = null,

    /** How the wire looks while one of its ends is in focus. Null keeps its own colour. */
    val light: WireLight? = null,

    /** Share of a resting or quiet wire's strength that this one gets. */
    val weight: Float = 1f,

    /** Whether nothing passes along the wire yet. It is drawn as an open switch: two ends, and a lever lifted between them. */
    val open: Boolean = false,

    /** Length of an arrowhead the wire keeps where it arrives, in focus or not. Zero leaves it out. */
    val head: Float = 0f,
)

data class SurfaceGraphAppearance(
    val canvas: Color,
    val card: Color,
    val text: Color,
    val muted: Color,
    val line: Color,
    val selected: Color,
    val width: Double = 220.0,
    val height: Double = 88.0,
    val fontFamily: FontFamily? = null,
    val titleFontFamily: FontFamily? = null,
    val grid: Boolean = false,
    val textPlatformStyle: androidx.compose.ui.text.PlatformTextStyle? = null,
)

fun surfaceGraphPositions(nodes: List<SurfaceGraphNode>, width: Double = 220.0, height: Double = 88.0): Map<String, Pair<Double, Double>> {
    val out = linkedMapOf<String, Pair<Double, Double>>()
    var rowOffset = 0
    for ((_, group) in nodes.groupBy { it.scope }.entries.sortedBy { it.key }) {
        group.sortedBy { it.id }.forEachIndexed { index, node -> out[node.id] = (index % 3) * (width + 64) to (rowOffset + index / 3) * (height + 68) }
        rowOffset += (group.size + 2) / 3 + 1
    }
    return out
}

private data class SurfaceCanvasGeometryKey(
    val nodes: List<SurfaceGraphNode>,
    val links: List<SurfaceGraphLink>,
    val width: Double,
    val height: Double,
)

private class SurfaceCanvasCache<K : Any, V : Any>(private val limit: Int = 8) {
    private val map = LinkedHashMap<K, V>()

    fun get(key: K): V? = map[key]

    fun put(key: K, value: V): V {
        map[key] = value
        if (map.size > limit) map.remove(map.keys.first())
        return value
    }
}

@Composable
fun SurfaceGraphCanvas(
    nodes: List<SurfaceGraphNode>,
    links: List<SurfaceGraphLink>,
    selectedId: String?,
    appearance: SurfaceGraphAppearance,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    sceneKey: String = "",
) {
    val authority = LocalBlueprintAuthority.current
    val canvas = remember(sceneKey) { GraphCanvasState() }
    val cache = remember(sceneKey) { SurfaceCanvasCache<SurfaceCanvasGeometryKey, SurfaceGraphSimple>() }
    val geometry = remember(nodes, links, appearance.width, appearance.height) {
        SurfaceCanvasGeometryKey(nodes, links, appearance.width, appearance.height)
    }
    val presentation = BlueprintSceneHost(
        scope = BlueprintSceneScope(sceneKey, authority, "surface-graph"),
        geometry = geometry,
        source = appearance,
        cached = cache::get,
    ) { key ->
        SurfaceGraphSimple(key.nodes, key.links, appearance)
    }
    val active = presentation.scene ?: return
    val model = active.value
    val activeAppearance = active.source
    val select by rememberUpdatedState(onSelect)
    SideEffect {
        cache.put(active.key, model)
        model.editor.onSelect = { id -> id?.let(select) }
        if (model.editor.selection.nodes.singleOrNull() != selectedId) model.editor.select(Selection(nodes = selectedId?.let(::setOf).orEmpty()))
    }
    MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact) {
        val inkSymbol = remember(activeAppearance.text) { surfaceGraphSymbol(activeAppearance.text) }
        BlueprintGraph(model.editor, canvas,
            cardLook = { node -> model.look(node.id, activeAppearance) },
            groupLook = { BlueprintFrameLook(inkSymbol, "") },
            linkStyle = { link -> model.link(link.id)?.let { Blueprint.link(it.color ?: activeAppearance.selected, false, false, dash = if (it.proposed) 6f to 4f else null) } },
            linkLabel = { model.link(it.id)?.label?.takeIf(String::isNotBlank) },
            modifier = modifier,
            denseOverview = true)
    }
}

@Volatile
private var surfaceGraphSymbolCache: Map<Color, ImageVector> = emptyMap()

internal fun surfaceGraphSymbol(ink: Color): ImageVector {
    surfaceGraphSymbolCache[ink]?.let { return it }
    val built = ImageVector.Builder("Surface document", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(ink), strokeLineWidth = 1.5f) {
            moveTo(4f, 3f); lineTo(20f, 3f); lineTo(20f, 21f); lineTo(4f, 21f); close()
            moveTo(8f, 3f); lineTo(8f, 21f)
            moveTo(11f, 8f); lineTo(17f, 8f)
            moveTo(11f, 12f); lineTo(17f, 12f)
        }
    }.build()
    val current = surfaceGraphSymbolCache
    surfaceGraphSymbolCache = if (current.size >= 32) mapOf(ink to built) else current + (ink to built)
    return built
}

internal val SurfaceGraphSymbol = surfaceGraphSymbol(Color.Black)

internal fun SurfaceGraphSimple.look(id: String, appearance: SurfaceGraphAppearance): BlueprintCardLook {
    val node = nodes.getValue(id)
    val card = editor.layout.cards.getValue(id)
    val tone = node.color ?: appearance.selected
    return BlueprintCardLook(tone, node.icon ?: surfaceGraphSymbol(appearance.text), node.title, node.subtitle,
        tag = "surface-card:$id",
        action = "Select ${node.title}",
        folded = node.folded.takeIf { it > 0 }?.let { "$it ${node.foldedLabel}" },
        marks = node.badges.map { BlueprintMark(it.text, it.background, BlueprintMark.Kind.Badge) } +
            node.counts.map { BlueprintMark(it.text, tone) },
        pins = card.pins.map { pin -> document.row(id, pin.key)?.let { row ->
            BlueprintPinLook(if (pin.provides) row.output ?: tone else row.input ?: tone, row.title, appearance.text, row.completed,
                marks = row.badges.map { BlueprintMark(it.text, it.background, BlueprintMark.Kind.Badge) })
        } },
        face = node.shownFace,
        progress = node.progress.takeIf { it > 0f }, eyebrow = node.eyebrow, agent = node.agent, summary = node.summary, fill = node.fill)
}
