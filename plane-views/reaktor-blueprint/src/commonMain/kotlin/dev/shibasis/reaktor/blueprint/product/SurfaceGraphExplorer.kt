package dev.shibasis.reaktor.blueprint.product

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import dev.shibasis.composeflow.model.XYPosition
import androidx.compose.runtime.mutableStateOf
import dev.shibasis.reaktor.blueprint.ref
import dev.shibasis.reaktor.blueprint.PinRef
import dev.shibasis.reaktor.blueprint.LocalBlueprintSizeOnly
import dev.shibasis.reaktor.blueprint.*
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.GraphLevels
import dev.shibasis.reaktor.blueprint.canvas.union
import dev.shibasis.reaktor.blueprint.editor.GraphEditor
import dev.shibasis.reaktor.blueprint.editor.Selection
import dev.shibasis.reaktor.blueprint.editor.id
import dev.shibasis.reaktor.graph.core.PortWiring
import androidx.compose.ui.graphics.luminance
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlin.concurrent.Volatile
import kotlin.math.*

/** Room above a fitted map for the names of its areas, where those lie above their frames. */
private const val BannerRoom = 44.0

/** Room a map keeps below the top edge of its view. */
private const val MapTopInset = 12.0

fun expandedSurfaceGraphPositions(nodes: List<SurfaceGraphNode>, width: Double = 220.0, height: Double = 88.0): Map<String, XYPosition> {
    val groups = nodes.groupBy { it.scope }.entries.sortedBy { it.key }
    data class Group(val nodes: List<SurfaceGraphNode>, val columns: Int, val width: Double, val height: Double)
    val boxes = groups.map { (_, group) ->
        val columns = ceil(sqrt(group.size.toDouble())).toInt().coerceAtLeast(1)
        Group(group.sortedBy { it.id }, columns, columns * (width + 24) + 40, ceil(group.size.toDouble() / columns) * (height + 24) + 64)
    }
    val target = sqrt(boxes.sumOf { it.width * it.height }) * 1.3
    val out = linkedMapOf<String, XYPosition>()
    var x = 0.0; var y = 0.0; var rowHeight = 0.0
    boxes.forEach { box ->
        if (x > 0 && x + box.width > target) { x = 0.0; y += rowHeight + 80; rowHeight = 0.0 }
        box.nodes.forEachIndexed { index, node -> out[node.id] = XYPosition(x + 20 + (index % box.columns) * (width + 24), y + 44 + (index / box.columns) * (height + 24)) }
        x += box.width + 80; rowHeight = maxOf(rowHeight, box.height)
    }
    return out
}

internal fun surfaceGraphPinTarget(layout: BlueprintLayout<*>, card: Card, pin: Pin): Pair<Card, Pin>? {
    val source = PinRef(card.id, pin.key, pin.provides)
    val original = layout.cards[source.card] ?: return null
    val port = original.pins.firstOrNull { source.matches(original.id, it) } ?: return null
    return original to port
}

/** Host-configurable semantic zoom thresholds controlling overview, intermediate, and detail bands. */
object SurfaceGraphZoomPolicy {
    val Default: GraphLevels = GraphLevels(meshIn = 0.20, meshOut = 0.16, farIn = 0.45, farOut = 0.39)
    val Semantic: GraphLevels = GraphLevels(meshIn = 0.226, meshOut = 0.222, farIn = 0.486, farOut = 0.482)

    /** Reading tiers: landmarks below 28 %, plates up to 62 %, and pages with rows from there on. */
    val Reading: GraphLevels = GraphLevels(meshIn = 0.28, meshOut = 0.265, farIn = 0.62, farOut = 0.59)
}

internal fun resolveSurfaceZoomLevel(zoom: Double, levels: GraphLevels, previous: Int? = null): Int {
    val (meshIn, meshOut, farIn, farOut) = levels
    return when (previous) {
        0 -> if (zoom >= farIn) 2 else if (zoom >= meshIn) 1 else 0
        1 -> if (zoom < meshOut) 0 else if (zoom >= farIn) 2 else 1
        2 -> if (zoom < meshOut) 0 else if (zoom < farOut) 1 else 2
        else -> if (zoom < (meshIn + meshOut) / 2.0) 0 else if (zoom < (farIn + farOut) / 2.0) 1 else 2
    }
}

@Stable
class SurfaceGraphExplorerState(
    levels: GraphLevels = SurfaceGraphZoomPolicy.Default,
) : GraphCanvasState(0.002..16.0, levels) {
    internal var cards: List<Card> = emptyList()
    internal var frames: List<Frame> = emptyList()
    private var placed: List<Card>? = null
    var generation by mutableIntStateOf(0)
        private set
    var showing: List<SurfaceGraphNode>? = null
        private set

    /** The port whose wires are lit, when the reader pressed one instead of its card. */
    var port by mutableStateOf<PinRef?>(null)

    /** How the host wants this map read. It decides how a fitted view is framed. */
    internal var manner = SurfaceGraphReading.Standard

    init { insetTop = MapTopInset }

    /** Whether the names of areas lie inside their frames in a view this wide. */
    private val docks get() = manner.tiers != null || flow.canvasSize.width / density < manner.dockBelow.value

    private val whole get() = frames.ifEmpty { cards }.union()
    private val bannerRoom get() = if (frames.isEmpty() || docks) 0.0 else BannerRoom

    fun fit(ids: Set<String> = emptySet()) {
        val framing = manner.framing
        if (ids.isNotEmpty()) return fit(cards.filter { it.id in ids }, maxZoom = 1.4, minZoom = .005)
        if (framing != null) return open(framing)
        fit(frames.ifEmpty { cards }, maxZoom = 1.0, minZoom = .005, headroom = bannerRoom)
    }

    /** Frames the whole scene. One too large for its least zoom opens at its top left, where reading starts. */
    private fun open(framing: SurfaceGraphFraming) {
        val all = whole ?: return
        val padding = (1 - framing.share) / 2
        val fitted = fitZoom(all, padding, framing.most) ?: return
        if (fitted >= framing.least) return fit(listOf(all), padding, framing.most, .005)
        val view = seen() ?: return
        val shown = zoom / framing.least
        look(middle(all.x, all.width, view.width * shown), middle(all.y, all.height, view.height * shown), framing.least)
    }

    /** The middle of a view that shows a [length] from its start, or centres it when the view [holds] all of it. */
    private fun middle(from: Double, length: Double, holds: Double): Double {
        val margin = holds * OpenMargin
        return if (length + margin * 2 <= holds) from + length / 2 else from - margin + holds / 2
    }

    fun centre(id: String, row: Int? = null, level: Double? = null) {
        val (x, y, width, height) = target(id, row) ?: return
        if (level == null) centre(x, y, width, height) else look(x + width / 2, y + height / 2, level)
    }
    fun reveal(id: String, row: Int? = null, readable: Boolean = false) {
        val (x, y, width, height) = target(id, row) ?: return
        val readableFloor = manner.tiers?.farIn ?: levels?.farIn ?: 0.45
        if (readable && zoom < readableFloor) centre(id, row) else reveal(x, y, width, height)
    }
    private fun target(id: String, row: Int?) = cards.firstOrNull { it.id == id }?.let { card ->
        val pin = row?.let { card.pins.getOrNull(it) }
        if (pin == null) doubleArrayOf(card.x, card.y, card.width, card.height)
        else doubleArrayOf(card.x, card.y + pin.y - BlueprintEngine.RowHeight / 2, card.width, BlueprintEngine.RowHeight)
    }
    internal fun place(geometry: List<Card>, shown: List<SurfaceGraphNode>? = null, key: Any? = null) {
        cards = geometry
        extent = frames.ifEmpty { cards }
        if (flow.canvasSize == IntSize.Zero) return
        if (placed !== geometry) { placed = geometry; generation++ }
        fitOnce(key ?: generation) { fit() }
        showing = shown
    }
    override fun overview() = fit()

    private companion object {
        const val OpenMargin = 0.04
    }
}

private data class ExplorerFallbackKey(
    val nodes: List<SurfaceGraphNode>,
    val links: List<SurfaceGraphLink>,
    val width: Double,
    val height: Double,
    val groups: List<SurfaceGraphGroup>,
    val layout: BlueprintLayout<*>?,
)

private data class ExplorerBuiltScene(
    val editor: GraphEditor,
    val looks: List<SurfaceGraphGroup>,
)

private data class ExplorerOverlaySource(
    val nodes: List<SurfaceGraphNode>,
    val links: List<SurfaceGraphLink>,
    val groups: List<SurfaceGraphGroup>,
    val appearance: SurfaceGraphAppearance,
)

private class ExplorerSceneCache<K : Any, V : Any>(private val limit: Int = 8) {
    private val map = LinkedHashMap<K, V>()

    fun get(key: K): V? = map[key]

    fun put(key: K, value: V): V {
        map[key] = value
        if (map.size > limit) map.remove(map.keys.first())
        return value
    }
}

private fun buildExplorerFallback(
    nodes: List<SurfaceGraphNode>,
    links: List<SurfaceGraphLink>,
    appearance: SurfaceGraphAppearance,
    groups: List<SurfaceGraphGroup>,
    layout: BlueprintLayout<*>?,
): ExplorerBuiltScene {
    val fallback = if (layout != null) null else {
        val positions = expandedSurfaceGraphPositions(nodes, appearance.width, appearance.height)
        val cards = LinkedHashMap<String, Card>(nodes.size * 2)
        for (n in nodes) {
            val p = positions.getValue(n.id)
            cards[n.id] = Card(n.id, p.x, p.y, appearance.width, appearance.height, n.pins(), n.folded)
        }
        val scopes = nodes.groupBy { it.scope }
        val frames = scopes.map { (scope, children) ->
            val rects = children.map { cards.getValue(it.id) }
            val x = rects.minOf { it.x } - 18
            val y = rects.minOf { it.y } - 40
            Frame(
                scope,
                scope,
                x,
                y,
                rects.maxOf { it.x + it.width } - x + 18,
                rects.maxOf { it.y + it.height } - y + 18,
                children.mapTo(LinkedHashSet()) { it.id },
                emptyList(),
                false,
            )
        }
        val routes = links.mapNotNull { edge ->
            val f = positions[edge.from]
            val t = positions[edge.to]
            if (f == null || t == null) null
            else Link(
                edge.id,
                edge.from,
                edge.to,
                null,
                null,
                LinkKind.Wire,
                listOf(edge.id),
                listOf(f.x + appearance.width to f.y + 23, t.x to t.y + 23),
                family = "related",
            )
        }
        BlueprintLayout(
            Unit,
            cards,
            frames,
            routes,
            frames.maxOfOrNull { it.x + it.width } ?: 0.0,
            frames.maxOfOrNull { it.y + it.height } ?: 0.0,
        ) to scopes.map { (scope, children) -> SurfaceGraphGroup(scope, scope, color = children.first().color) }
    }
    val scene = layout ?: fallback!!.first
    val looks = fallback?.second ?: groups
    val built = SurfaceGraphSimple(nodes, links, appearance, groups = looks, initialLayout = scene).editor
    return ExplorerBuiltScene(built, looks)
}

@Composable
fun SurfaceGraphExplorer(nodes: List<SurfaceGraphNode>, links: List<SurfaceGraphLink>, selectedId: String?, appearance: SurfaceGraphAppearance,
    state: SurfaceGraphExplorerState, onSelect: (String) -> Unit, modifier: Modifier = Modifier, layout: BlueprintLayout<*>? = null, resourceLinks: Boolean = true, chapterLinks: Boolean = true, areaCorridors: Boolean = true, highlighted: Set<String> = emptySet(), onClear: () -> Unit = {}, key: Any? = null, groups: List<SurfaceGraphGroup> = emptyList(), editor: GraphEditor? = null,
    onOpen: ((String) -> Boolean)? = null, topInset: Dp = MapTopInset.dp, onFollow: ((String) -> Unit)? = null, startInset: Dp = 0.dp,
    shownFamilies: Set<String> = emptySet(),
    itemCountLabel: (Int) -> String = { count -> "$count items" },
    zoomLevels: GraphLevels? = null,
    zoomChangesSizeOnly: Boolean = false,
    showEmbeddedControls: Boolean = true,
    reading: SurfaceGraphReading = SurfaceGraphReading.Standard) {
    // Set before any effect runs, because the first one already fits the view.
    state.manner = reading
    val options = BlueprintMapOptions(reading.tiers.takeIf { zoomChangesSizeOnly }, reading.dockBelow, showEmbeddedControls)
    if (layout != null && editor == null) {
        CompositionLocalProvider(LocalBlueprintSizeOnly provides zoomChangesSizeOnly, LocalBlueprintMapOptions provides options) {
            SurfaceGraphDeclaredExplorer(nodes, links, selectedId, appearance, state, onSelect, modifier, layout,
                resourceLinks, chapterLinks, areaCorridors, highlighted, onClear, key, groups, onOpen, topInset, onFollow,
                startInset, shownFamilies, itemCountLabel, zoomLevels, reading.wiring)
        }
        return
    }
    val authority = LocalBlueprintAuthority.current
    val cache = remember(state) { ExplorerSceneCache<ExplorerFallbackKey, ExplorerBuiltScene>() }
    val geometryKey = remember(nodes, links, appearance.width, appearance.height, groups, layout) {
        ExplorerFallbackKey(nodes, links, appearance.width, appearance.height, groups, layout)
    }
    val host = BlueprintSceneHost(
        scope = BlueprintSceneScope(key?.toString().orEmpty(), authority, "surface-explorer"),
        geometry = if (editor != null) editor else geometryKey,
        source = ExplorerOverlaySource(nodes, links, groups, appearance),
        cached = { requested ->
            if (editor != null) ExplorerBuiltScene(editor, groups)
            else cache.get(requested as ExplorerFallbackKey)
        },
    ) { requested ->
        if (editor != null) ExplorerBuiltScene(editor, groups)
        else {
            val fallbackKey = requested as ExplorerFallbackKey
            buildExplorerFallback(fallbackKey.nodes, fallbackKey.links, appearance, fallbackKey.groups, fallbackKey.layout)
        }
    }
    val committed = host.scene ?: return
    val active = committed.value.editor
    val looks = committed.value.looks
    SideEffect {
        if (editor == null) (committed.key as? ExplorerFallbackKey)?.let { cache.put(it, committed.value) }
    }
    val activeNodes = committed.source.nodes
    val activeLinks = committed.source.links
    val activeAppearance = committed.source.appearance
    val laid = active.settled
    val presentation = remember(laid, activeNodes, activeLinks, looks, zoomChangesSizeOnly) {
        SurfaceGraphExplorerPresentation(laid, activeNodes, activeLinks, looks, zoomChangesSizeOnly)
    }
    val byId = remember(activeNodes) { activeNodes.associateBy { it.id } }
    val cards = remember(laid) { laid.cards.values.toList() }
    val sourceLinks = remember(activeLinks) { activeLinks.associateBy { it.id } }
    val sourceByWire = remember(active.shape, sourceLinks) { active.shape.wires.associate { wire -> wire.id to (sourceLinks[wire.id] ?: sourceLinks[wire.definitionId]) } }
    fun source(link: Link) = sourceByWire[link.id] ?: link.members.firstNotNullOfOrNull(sourceByWire::get)
    val density = LocalDensity.current.density.toDouble()
    val select by rememberUpdatedState(onSelect)
    val clear by rememberUpdatedState(onClear)
    val opening by rememberUpdatedState(onOpen)
    val chosen by rememberUpdatedState(selectedId)
    val owners = remember(activeNodes) { buildMap { activeNodes.forEach { node -> put(node.id, node.id); getOrPut(node.owner) { node.id }; node.rows.forEach { row -> getOrPut(row.id) { node.id }; row.aliases.forEach { getOrPut(it) { node.id } } } } } }
    fun owner(id: String?) = owners[id]
    fun jump(id: String) {
        select(id)
    }
    val fitScene = editor?.let { key ?: laid.key }
    val fitKey = fitScene?.hashCode()
    LaunchedEffect(cards, laid.frames, key, state.flow.canvasSize, density) {
        state.frames = laid.frames
        state.place(cards, activeNodes, fitScene ?: key)
    }
    val effectiveZoomLevels = zoomLevels ?: state.levels?.takeIf { it != SurfaceGraphZoomPolicy.Default }
    val activeZoomLevels = effectiveZoomLevels ?: state.levels ?: SurfaceGraphZoomPolicy.Default
    SideEffect {
        state.density(density)
        active.font = activeAppearance.fontFamily
        if (editor == null) {
            active.onSelect = {}
            val next = Selection(nodes = setOfNotNull(owner(selectedId)))
            if (active.selection != next) active.select(next)
            active.onSelect = { id ->
                if (id != null) {
                    val summaryMode = (state.presentation?.level ?: resolveSurfaceZoomLevel(state.zoom, activeZoomLevels)) == 1
                    val resolved = presentation.canonicalTarget(id, summaryMode) ?: id.takeIf { it in owners }
                    resolved?.let(select)
                } else active.selection.wires.firstOrNull()?.let { wire ->
                    (sourceByWire[wire] ?: laid.links.firstOrNull { it.id == wire }?.let(::source))?.let { link ->
                        jump(if (chosen == link.to || owner(chosen) == owner(link.to)) link.from else link.to)
                    }
                } ?: clear()
            }
        }
    }
    val focusing = remember(presentation, selectedId) { presentation.focuses(selectedId) }
    val steady = if (!zoomChangesSizeOnly) null else remember(presentation, selectedId, state.port, highlighted, shownFamilies, resourceLinks, chapterLinks, reading.wiring) {
        SteadyWires(presentation, WireFocus(selectedId.takeIf { focusing }, state.port, highlighted), activeAppearance.selected, reading.wiring) { link ->
            link.family in shownFamilies || if (link.family == "chapter") chapterLinks else resourceLinks
        }
    }
    val tone = activeAppearance.selected
    val looksByKey = remember(looks) { looks.associateBy { it.key } }
    val view: @Composable (Modifier) -> Unit = { shell ->
        BlueprintGraph(active, state,
            cardLook = { shape ->
                val node = byId[shape.id]
                val look = laid.cards[shape.id]?.let {
                    presentation.look(it, activeAppearance, selectedId, highlighted, null, editable = editor != null)
                } ?: BlueprintCardLook(tone, SurfaceGraphSymbol, shape.label, shape.type)
                val actions = remember(node?.id, node?.title, node?.opens, onOpen != null) {
                    if (node?.opens == true && onOpen != null) listOf(
                        BlueprintCardAction("open", "Open ${node.title}", surfaceGraphOpenSymbol(activeAppearance.text)) { opening?.invoke(node.id) }) else emptyList()
                }
                look.copy(actions = actions,
                    outline = if (node?.id in highlighted || node?.owner in highlighted) tone else look.outline,
                    pins = look.pins.mapIndexed { index, pin -> pin?.copy(selected = laid.cards[shape.id]?.pins?.getOrNull(index)?.let { it.id == selectedId || selectedId in it.aliases } == true) })
            },
            groupLook = { frame ->
                val group = looksByKey[frame.key]
                BlueprintFrameLook(
                    icon = group?.icon ?: surfaceGraphSymbol(activeAppearance.text),
                    count = group?.subtitle?.ifBlank { null } ?: itemCountLabel(frame.nodes.size),
                    lit = group?.color,
                    muted = group?.muted == true,
                    selected = presentation.standsFor(group, selectedId),
                    summary = group?.summary.orEmpty(),
                    accentBar = group?.color,
                    zoomLevels = effectiveZoomLevels,
                    progress = group?.progress,
                )
            },
            linkStyle = { link -> steady?.style(link) ?: run {
                val edge = source(link)
                val lit = edge?.let { it.from == selectedId || it.to == selectedId || owner(it.from) == owner(selectedId) || owner(it.to) == owner(selectedId) } == true
                val visible = lit || link.family in shownFamilies || if (link.family == "chapter") chapterLinks else resourceLinks
                Blueprint.link(if (visible) edge?.color ?: tone else Color.Transparent, highlighting = focusing || highlighted.isNotEmpty(), lit = lit,
                    cross = link.cross, dash = edge?.dash ?: if (edge?.proposed == true || link.family == "optional") 6f to 4f else null, encoding = edge?.encoding)
            } },
            linkLabel = { link -> source(link)?.label?.takeIf { it.isNotBlank() } },
            modifier = shell,
            onPinClick = if (editor != null) null else { card, pin ->
                surfaceGraphPinTarget(laid, card, pin)?.let { (original, port) ->
                    select(port.id.takeUnless { chosen == it } ?: original.id)
                }
            },
            onCardOpen = null,
            onPaneClick = if (editor == null) ({ clear() }) else null,
            editable = editor != null,
            bundles = areaCorridors && active.bundles,
            onFrameClick = { frame -> looksByKey[frame.key]?.owner?.let(select) },
            onFrameOpen = null,
            mapLayers = true, mapDetail = true,
            fitKey = fitKey, fitScene = fitScene, initialFit = fitKey?.let { { state.fit() } }, startInset = startInset, topInset = topInset)
    }
    MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = activeAppearance.mode) {
        CompositionLocalProvider(LocalBlueprintSizeOnly provides zoomChangesSizeOnly, LocalBlueprintMapOptions provides options) { view(modifier) }
    }
}

/** The theme a graph paints itself in, read from the canvas its host gave it. */
private val SurfaceGraphAppearance.mode: MachineSignalMode
    get() = if (canvas.luminance() > 0.45f) MachineSignalMode.Light else MachineSignalMode.Dark

/** Tells the painter which kind of pointer each event came from, before anything answers it. */
private fun Modifier.tellingPointer(state: SurfaceGraphExplorerState): Modifier = pointerInput(state) {
    awaitPointerEventScope {
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull() ?: continue
            state.pressing(change.type == PointerType.Touch)
        }
    }
}

internal class SurfaceGraphExplorerPresentation<K>(
    val full: BlueprintLayout<K>,
    sourceNodes: List<SurfaceGraphNode>,
    links: List<SurfaceGraphLink>,
    val groups: List<SurfaceGraphGroup>,
    private val sculpted: Boolean = false,
) {
    val nodes = sourceNodes.associateBy { it.id }
    private val sources = links.associateBy { it.id }
    private val owners = buildMap {
        sourceNodes.forEach { node ->
            put(node.id, node.id)
            getOrPut(node.owner) { node.id }
            node.rows.forEach { row ->
                getOrPut(row.id) { node.id }
                row.aliases.forEach { getOrPut(it) { node.id } }
            }
        }
    }

    private val groupsByKey = groups.associateBy { it.key }
    private val nestedCardIds: Set<String> = buildSet {
        full.frames.forEach { frame ->
            if (frame.parent != null) addAll(frame.nodes)
        }
    }
    private val nestedFrameOwnerByCard: Map<String, String> = buildMap {
        full.frames.filter { it.parent != null && it.nodes.isNotEmpty() }.forEach { frame ->
            val target = groupsByKey[frame.key]?.owner ?: frame.nodes.firstOrNull() ?: return@forEach
            frame.nodes.forEach { cardId -> put(cardId, target) }
        }
    }

    private val rowsById = HashMap<String, Map<String, SurfaceGraphRow>>()
    private val rowsByKey = HashMap<String, Map<String, SurfaceGraphRow>>()

    private fun row(node: SurfaceGraphNode, pin: Pin): SurfaceGraphRow? {
        val byId = rowsById.getOrPut(node.id) { HashMap<String, SurfaceGraphRow>().also { map -> node.rows.forEach { row -> map.getOrPut(row.id) { row }; row.aliases.forEach { map.getOrPut(it) { row } } } } }
        val byKey = rowsByKey.getOrPut(node.id) { HashMap<String, SurfaceGraphRow>().also { map -> node.rows.forEach { map.getOrPut(it.key) { it } } } }
        return byId[pin.id] ?: byKey[pin.key]
    }

    fun owner(id: String?) = owners[id]

    /** Whether a group is what the reader chose, because the chosen item is its owner and has no card of its own. */
    fun standsFor(group: SurfaceGraphGroup?, selected: String?): Boolean =
        selected != null && group?.owner == selected && selected !in owners

    /** Whether a choice puts some cards in focus and the others aside. An area chosen as a whole leaves all as they are. */
    fun focuses(selected: String?): Boolean = selected != null && groups.none { standsFor(it, selected) }

    fun canonicalTarget(id: String, summaryMode: Boolean): String? =
        if (summaryMode) nestedFrameOwnerByCard[id] ?: owner(id) else owner(id)
    val edges: Collection<SurfaceGraphLink> get() = sources.values
    fun edge(id: String): SurfaceGraphLink? = sources[id]
    fun source(link: Link) = sources[link.id] ?: link.members.firstNotNullOfOrNull(sources::get)
    fun target(link: Link, selected: String?) = source(link)?.let { edge ->
        if (selected == edge.to || selected != null && owner(selected) == owner(edge.to)) edge.from else edge.to
    }

    /** The gathering port behind a pin, or null when the pin is a row of its own. */
    fun port(card: Card, pin: Pin): SurfaceGraphPort? = nodes[card.id]?.ports?.firstOrNull { it.key == pin.key }

    /** A sculpted card: gathering ports first, then one plain row for each unit it was opened to. */
    private fun SurfaceGraphNode.sculpt(card: Card, look: BlueprintCardLook, appearance: SurfaceGraphAppearance, selected: String?): BlueprintCardLook {
        val gathered = ports.associateBy { it.key }
        return look.copy(
            shape = shape,
            ring = ring,
            alert = alert,
            rim = rim,
            pins = card.pins.map { pin ->
                val port = gathered[pin.key]
                val row = if (port == null) row(this, pin) else null
                if (port == null && row == null) return@map null
                val tone = port?.color ?: (if (pin.provides) row?.output else row?.input) ?: look.tone
                val said = listOfNotNull(port).map { BlueprintMark(it.tally, tone, accessibleLabel = it.label) }
                BlueprintPinLook(tone, port?.tally.orEmpty(), appearance.muted, true, marks = said, connected = pin.wiring == PortWiring.Connected)
            },
            rows = rows.map { it.look(look.tone, appearance, selected) },
            plate = plate?.let { page ->
                val preview = page.preview.map { it.look(look.tone, appearance, selected) }
                BlueprintPlateLook(page.prominence, page.footnotes, preview, page.more)
            },
        )
    }

    private fun SurfaceGraphRow.look(tone: Color, appearance: SurfaceGraphAppearance, selected: String?): BlueprintRowLook {
        val chosen = selected == id || selected in aliases
        val ink = if (completed) appearance.muted else appearance.text
        val content = BlueprintPinLook(marker ?: tone, title, ink, marker != null, selected = chosen)
        return BlueprintRowLook(id, content, done = completed, input = input, output = output)
    }

    fun look(
        card: Card,
        appearance: SurfaceGraphAppearance,
        selected: String?,
        highlighted: Set<String>,
        open: ((String) -> Unit)?,
        editable: Boolean = false,
    ): BlueprintCardLook? {
        val node = nodes[card.id] ?: return null
        val tone = node.color ?: appearance.selected
        val matched = card.pins.map { row(node, it) }
        val sides = HashMap<String, Int>()
        val keys = HashMap<String, String>()
        card.pins.forEachIndexed { k, pin -> matched[k]?.let { row -> sides[row.id] = (sides[row.id] ?: 0) or if (pin.provides) 2 else 1; keys.getOrPut(row.id) { pin.key } } }
        val single = node.rows.isNotEmpty() && node.rows.all { sides[it.id] == 3 }
        val cardIcon = node.icon ?: if (card.id in nestedCardIds) null else surfaceGraphSymbol(appearance.text)
        return BlueprintCardLook(tone, cardIcon, node.title, node.subtitle,
            tag = "surface-card:${node.id}", action = "Select ${node.title}", eyebrow = node.eyebrow, agent = node.agent,
            selected = owner(selected) == node.id,
            folded = node.folded.takeIf { it > 0 }?.let { "$it ${node.foldedLabel}" },
            marks = node.badges.map { BlueprintMark(it.text, it.background, BlueprintMark.Kind.Badge) } + node.counts.map { BlueprintMark(it.text, tone) },
            pins = card.pins.mapIndexed { k, pin ->
                matched[k]?.let { row ->
                    BlueprintPinLook(if (pin.provides) row.output ?: tone else row.input ?: tone, row.title, appearance.text, row.completed,
                        selected = selected == pin.id || selected in pin.aliases,
                        marks = row.badges.map { BlueprintMark(it.text, it.background, BlueprintMark.Kind.Badge) },
                        connected = editable || pin.wiring == PortWiring.Connected)
                }
            },
            rows = if (!single) emptyList() else node.rows.map { row ->
                BlueprintRowLook(keys.getValue(row.id), BlueprintPinLook(row.marker ?: tone, row.title, appearance.text, row.completed,
                    selected = selected == row.id || selected in row.aliases,
                    marks = row.badges.map { BlueprintMark(it.text, it.background, BlueprintMark.Kind.Badge) }))
            },
            face = node.shownFace,
            progress = node.progress.takeIf { it > 0f },
            outline = if (node.id in highlighted || node.owner in highlighted) appearance.selected else null,
            actions = if (node.opens && open != null) listOf(BlueprintCardAction("open", "Open ${node.title}", surfaceGraphOpenSymbol(appearance.text)) { open(node.id) }) else emptyList(),
            fill = node.fill,
            summary = node.summary).let { if (sculpted) node.sculpt(card, it, appearance, selected) else it }
    }
}

@Composable
private fun <K> SurfaceGraphDeclaredExplorer(
    nodes: List<SurfaceGraphNode>, links: List<SurfaceGraphLink>, selectedId: String?, appearance: SurfaceGraphAppearance,
    state: SurfaceGraphExplorerState, onSelect: (String) -> Unit, modifier: Modifier, layout: BlueprintLayout<K>,
    resourceLinks: Boolean, chapterLinks: Boolean, areaCorridors: Boolean, highlighted: Set<String>, onClear: () -> Unit,
    key: Any?, groups: List<SurfaceGraphGroup>, onOpen: ((String) -> Boolean)?, topInset: Dp, onFollow: ((String) -> Unit)?,
    startInset: Dp, shownFamilies: Set<String>, itemCountLabel: (Int) -> String, zoomLevels: GraphLevels?,
    wiring: SurfaceGraphWiring,
) {
    val authority = LocalBlueprintAuthority.current
    val host = BlueprintSceneHost(
        scope = BlueprintSceneScope((key ?: layout.key).toString(), authority, "surface-explorer-declared"),
        geometry = layout,
        source = ExplorerOverlaySource(nodes, links, groups, appearance),
        cached = { layout },
    ) { layout }
    val committed = host.scene ?: return
    val activeLayout = committed.value
    val activeNodes = committed.source.nodes
    val activeLinks = committed.source.links
    val activeGroups = committed.source.groups
    val activeAppearance = committed.source.appearance
    val sizeOnly = LocalBlueprintSizeOnly.current
    val presentation = remember(activeLayout, activeNodes, activeLinks, activeGroups, sizeOnly) {
        SurfaceGraphExplorerPresentation(activeLayout, activeNodes, activeLinks, activeGroups, sizeOnly)
    }
    val cards = remember(activeLayout) { activeLayout.cards.values.toList() }
    val density = LocalDensity.current.density.toDouble()
    val select by rememberUpdatedState(onSelect)
    val clear by rememberUpdatedState(onClear)
    val opening by rememberUpdatedState(onOpen)
    val chosen by rememberUpdatedState(selectedId)
    val follow by rememberUpdatedState(onFollow)
    val shown = remember(highlighted, presentation) { highlighted.mapNotNullTo(linkedSetOf(), presentation::owner) }
    val activeGroupsByKey = remember(activeGroups) { activeGroups.associateBy { it.key } }
    val focusing = remember(presentation, selectedId) { presentation.focuses(selectedId) }
    val steady = if (!sizeOnly) null else remember(presentation, selectedId, state.port, shown, shownFamilies, resourceLinks, chapterLinks, wiring) {
        SteadyWires(presentation, WireFocus(selectedId.takeIf { focusing }, state.port, shown), activeAppearance.selected, wiring) { link ->
            link.family in shownFamilies || if (link.family == "chapter") chapterLinks else resourceLinks
        }
    }
    val labels = remember(activeLayout.links, presentation, wiring) {
        activeLayout.links.mapNotNull { link ->
            val label = if (steady != null) steady.label(link) else presentation.source(link)?.label?.takeIf(String::isNotBlank)
            label?.let { link.id to it }
        }.toMap()
    }
    SideEffect { state.density(density) }
    LaunchedEffect(cards, activeLayout.frames, key, state.flow.canvasSize, density) {
        state.frames = activeLayout.frames
        state.place(cards, activeNodes, key)
    }
    val effectiveZoomLevels = zoomLevels ?: state.levels?.takeIf { it != SurfaceGraphZoomPolicy.Default }
    val activeZoomLevels = effectiveZoomLevels ?: state.levels ?: SurfaceGraphZoomPolicy.Default
    MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = activeAppearance.mode) {
        BlueprintGraph(activeLayout, state, shown, presentation.owner(selectedId),
            cardLook = { card -> presentation.look(card, activeAppearance, selectedId, highlighted, if (onOpen == null) null else { id -> opening?.invoke(id) }, editable = false) },
            frameLook = { frame ->
                val group = activeGroupsByKey[frame.key]
                BlueprintFrameLook(
                    icon = group?.icon ?: surfaceGraphSymbol(activeAppearance.text),
                    count = group?.subtitle?.ifBlank { null } ?: itemCountLabel(frame.nodes.size),
                    lit = group?.color,
                    muted = group?.muted == true,
                    selected = presentation.standsFor(group, selectedId),
                    summary = group?.summary.orEmpty(),
                    accentBar = group?.color,
                    zoomLevels = effectiveZoomLevels,
                    progress = group?.progress,
                )
            },
            linkStyle = { link -> steady?.style(link) ?: run {
                val edge = presentation.source(link)
                val touching = selectedId != null && edge?.let { it.from == selectedId || it.to == selectedId || presentation.owner(it.from) == presentation.owner(selectedId) || presentation.owner(it.to) == presentation.owner(selectedId) } == true
                val within = shown.size > 1 && link.family != "chapter" && edge != null && presentation.owner(edge.from) in shown && presentation.owner(edge.to) in shown
                val lit = touching || within
                val visible = lit || link.family in shownFamilies || if (link.family == "chapter") chapterLinks else resourceLinks
                Blueprint.link(if (visible) edge?.color ?: activeAppearance.selected else Color.Transparent,
                    highlighting = focusing || highlighted.isNotEmpty(), lit = lit, cross = link.cross,
                    dash = edge?.dash ?: if (edge?.proposed == true || link.family == "optional") 6f to 4f else null, encoding = edge?.encoding)
            } },
            onCardClick = { id ->
                state.port = null
                val summaryMode = (state.presentation?.level ?: resolveSurfaceZoomLevel(state.zoom, activeZoomLevels)) == 1
                presentation.canonicalTarget(id, summaryMode)?.let(select)
            },
            onLinkClick = { link -> state.port = null; presentation.target(link, chosen)?.let { follow?.invoke(it) ?: select(it) } },
            onPaneClick = { state.port = null; clear() }, modifier = if (sizeOnly) modifier.tellingPointer(state) else modifier,
            labels = labels,
            fitKey = (key ?: activeLayout.key).hashCode(), fitScene = key ?: activeLayout.key, initialFit = { state.fit() }, startInset = startInset,
            onPinClick = { card, pin ->
                if (presentation.port(card, pin) != null) {
                    state.port = card.ref(pin).takeUnless { it == state.port }
                    if (presentation.owner(chosen) != card.id) select(card.id)
                } else {
                    state.port = null
                    if (sizeOnly) select(pin.id.takeUnless { chosen == it } ?: card.id)
                    else surfaceGraphPinTarget(activeLayout, card, pin)?.let { (original, port) -> select(port.id.takeUnless { chosen == it } ?: original.id) }
                }
            },
            onPinOpen = if (onOpen == null) null else { card, pin ->
                surfaceGraphPinTarget(activeLayout, card, pin)?.let { (_, port) -> opening?.invoke(port.id)?.also { opened -> if (opened) select(port.id) } } == true
            },
            editable = false,
            onFrameClick = { frame -> activeGroupsByKey[frame.key]?.owner?.let(select) },
            focusLabels = !wiring.restingLabels,
            topInset = topInset, mapLayers = true, mapDetail = true)
    }
}

@Volatile
private var surfaceGraphOpenSymbolCache: Map<Color, ImageVector> = emptyMap()

private fun surfaceGraphOpenSymbol(ink: Color): ImageVector {
    surfaceGraphOpenSymbolCache[ink]?.let { return it }
    val built = ImageVector.Builder("Open source", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(ink), strokeLineWidth = 1.5f) {
            moveTo(13f, 4f); lineTo(20f, 4f); lineTo(20f, 11f)
            moveTo(20f, 4f); lineTo(10f, 14f)
            moveTo(9f, 5f); lineTo(4f, 5f); lineTo(4f, 20f); lineTo(19f, 20f); lineTo(19f, 15f)
        }
    }.build()
    val current = surfaceGraphOpenSymbolCache
    surfaceGraphOpenSymbolCache = if (current.size >= 32) mapOf(ink to built) else current + (ink to built)
    return built
}
