package dev.shibasis.reaktor.blueprint

import dev.shibasis.reaktor.graph.core.PortWiring
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

data class PinSpec(val key: String, val type: String, val wiring: PortWiring, val row: Int? = null)

data class BlueprintNode(
    val id: String,
    val lane: Int,
    val inputs: List<PinSpec> = emptyList(),
    val outputs: List<PinSpec> = emptyList(),
    val folded: Int = 0,
    val rows: Int? = null,
    val group: BlueprintGroup? = null,
    val body: BlueprintBody? = null,
    val pinHeader: Double = BlueprintEngine.HeaderHeight,
    val pinFooter: Double = BlueprintEngine.FooterHeight,
) {
    init {
        require(pinHeader.isFinite() && pinHeader >= 0 && pinFooter.isFinite() && pinFooter >= 0)
    }
}

data class BlueprintBody(val width: Double, val height: Double) {
    init {
        require(width.isFinite() && width >= 0 && height.isFinite() && height >= 0)
    }
}

enum class Lanes { Free, Ends, Columns, Ranks }

data class BlueprintGroup(
    val key: String,
    val label: String,
    val nodes: List<BlueprintNode>,
    val detail: List<String> = emptyList(),
    val muted: Boolean = false,
    val loose: Boolean = false,
    val lanes: Lanes? = null,
    val wrap: Boolean = false,
) {
    val mode: Lanes get() = lanes ?: if (loose) Lanes.Free else Lanes.Ends
}

enum class LinkKind { Wire, Route }

data class BlueprintEdge(
    val id: String,
    val from: String,
    val to: String,
    val fromPort: String? = null,
    val toPort: String? = null,
    val kind: LinkKind = LinkKind.Wire,
    val reversed: Boolean = false,
    val family: String = "",
    val curved: Boolean = false,
)

enum class Ports { All, Used }

data class FixedPlacement(
    val x: Double,
    val y: Double,
    val width: Double? = null,
    val height: Double? = null,
    val pinned: Boolean = true,
) {
    init {
        require(x.isFinite() && y.isFinite()) { "FixedPlacement coordinates must be finite" }
        require(width == null || (width.isFinite() && width > 0.0)) { "FixedPlacement width must be positive" }
        require(height == null || (height.isFinite() && height > 0.0)) { "FixedPlacement height must be positive" }
    }
}

sealed interface GeometryPolicy {
    data object Automatic : GeometryPolicy

    data class Anchored(
        val placements: Map<String, FixedPlacement>,
        val placementRevision: String,
    ) : GeometryPolicy

    data class Schematic(
        val columnByNode: Map<String, Int>,
        val rowByNode: Map<String, Int>,
    ) : GeometryPolicy
}

/** The least room between cards: [card] between those above one another, [layer] between columns. */
data class LayoutGaps(val card: Double = BlueprintEngine.CardGap, val layer: Double = BlueprintEngine.LayerGap) {
    init {
        require(card.isFinite() && card >= 0 && layer.isFinite() && layer >= 0) { "Gaps must be finite and not negative" }
    }
}

data class LayoutOptions(
    val hints: Int = 1,
    val ordered: Boolean = false,
    val ports: Ports = Ports.All,
    val packed: Boolean = false,
    val bundles: Boolean = true,
    val fill: Boolean = false,
    val geometryPolicy: GeometryPolicy = GeometryPolicy.Automatic,
    val gaps: LayoutGaps = LayoutGaps(),
)

interface Bounds {
    val x: Double
    val y: Double
    val width: Double
    val height: Double
}

data class Pin(
    val key: String,
    val type: String,
    val provides: Boolean,
    val y: Double,
    val wiring: PortWiring,
    val id: String = key,
    val aliases: List<String> = emptyList(),
)

data class PinRef(val card: String, val key: String, val provides: Boolean? = null) {
    fun matches(on: String, pin: Pin) = on == card && pin.key == key && (provides == null || pin.provides == provides)
    fun carries(link: Link) = provides != false && link.from == card && link.fromPort == key || provides != true && link.to == card && link.toPort == key
}

fun Card.ref(pin: Pin) = PinRef(id, pin.key, pin.provides)

data class Card(
    val id: String,
    override val x: Double,
    override val y: Double,
    override val width: Double,
    override val height: Double,
    val pins: List<Pin>,
    val folded: Int,
    val lane: Int = 0,
    val pinHeader: Double = BlueprintEngine.HeaderHeight,
) : Bounds

data class Frame(
    val key: String,
    val label: String,
    override val x: Double,
    override val y: Double,
    override val width: Double,
    override val height: Double,
    val nodes: Set<String>,
    val detail: List<String>,
    val muted: Boolean,
    val parent: String? = null,
    val lanes: Lanes = Lanes.Ends,
    val loose: Boolean = false,
    val lane: Int = 0,
) : Bounds

/**
 * Which piece of a wire a link draws. A wire between two regions is a [Departure] and an [Arrival] joined by a shared
 * [Trunk]. A wire that found no clear path is drawn as its two ends, [CutStart] and [CutEnd]. [Link.members] names the
 * wires each piece stands for.
 */
enum class LinkPart {
    Whole, Departure, Arrival, Trunk, CutStart, CutEnd;

    /** Whether this piece leaves the first card and does not reach the last one. */
    val leaves: Boolean get() = this == Departure || this == CutStart

    /** Whether this piece reaches the last card and does not start at the first one. */
    val arrives: Boolean get() = this == Arrival || this == CutEnd
}

data class Link(
    val id: String,
    val from: String,
    val to: String,
    val fromPort: String?,
    val toPort: String?,
    val kind: LinkKind,
    val members: List<String>,
    val points: List<Pair<Double, Double>>,
    val cross: Boolean = false,
    val reversed: Boolean = false,
    val family: String = "",
    val curve: Boolean = false,
    val part: LinkPart = LinkPart.Whole,
) {
    val trace: List<Pair<Double, Double>> get() = if (curve && points.size == 4) BlueprintEngine.sample(points) else points

    /** Whether this piece ends at the last card, so that an arrowhead belongs on it. */
    val reachesLast: Boolean get() = part == LinkPart.Whole || part.arrives
}

data class BlueprintLayout<K>(
    val key: K,
    val cards: Map<String, Card>,
    val frames: List<Frame>,
    val links: List<Link>,
    val width: Double,
    val height: Double,
    val layoutFailures: List<Throwable> = emptyList(),
    val cardOf: Map<String, String> = cards.keys.associateWith { it },
    val foldedLinks: Map<String, String> = emptyMap(),
) {
    fun targetBounds(id: String): Bounds? = cards[id] ?: frames.firstOrNull { it.key == id }
        ?: cardOf[id]?.let(cards::get) ?: foldedLinks[id]?.let(cards::get)

    val frameMembers: Map<String, Set<String>> by lazy {
        val children = frames.groupBy { it.parent }
        val members = HashMap<String, Set<String>>()
        val visiting = HashSet<String>()
        fun visit(frame: Frame): Set<String> = members[frame.key] ?: run {
            require(visiting.add(frame.key)) { "Cyclic frame ownership" }
            (frame.nodes.filter(cards::containsKey) + children[frame.key].orEmpty().flatMap(::visit)).toSet()
                .also { members[frame.key] = it; visiting.remove(frame.key) }
        }
        frames.forEach(::visit)
        members
    }
}

data class BlueprintOpening<K>(
    val layout: BlueprintLayout<K>,
    val frame: Frame,
    val coveredCards: Map<String, Double>,
    val coveredRoutes: Set<String>,
)

data class FrameEdge(
    val id: String,
    val from: String,
    val to: String,
    val fromPort: String?,
    val toPort: String?,
    val kind: LinkKind,
    val reversed: Boolean,
    val members: List<String>,
    val family: String = "",
    val curved: Boolean = false,
)

class FrameLayout(
    val cards: Map<String, Card>,
    val links: List<Link>,
    val width: Double,
    val height: Double,
    val frames: List<Frame> = emptyList(),
    val failure: Throwable? = null,
    val exits: Map<String, Pair<Double, Double>> = emptyMap(),
    val entries: Map<String, Pair<Double, Double>> = emptyMap(),
    val departures: Map<String, List<Pair<Double, Double>>> = emptyMap(),
    val arrivals: Map<String, List<Pair<Double, Double>>> = emptyMap(),
)

class ElkPin(val id: String, val x: Double, val y: Double, val east: Boolean)

class ElkBox(val id: String, val width: Double, val height: Double, val pins: List<ElkPin>, val options: Map<String, String>)

class ElkLine(val id: String, val source: String, val target: String)

class ElkGraph(val options: Map<String, String>, val boxes: List<ElkBox>, val lines: List<ElkLine>)

class FrameDoor(val root: String, val exit: Boolean, val box: Int)

class FramePass(val line: Int, val door: Int, val member: String, val port: String?, val inner: Boolean, val edges: List<String>)

class FrameRequest(
    val key: String,
    val group: BlueprintGroup,
    val graph: ElkGraph,
    val routed: List<FrameEdge>,
    val flipped: Set<Int>,
    val doors: List<FrameDoor> = emptyList(),
    val passes: List<FramePass> = emptyList(),
)

data class FrameResult(val width: Double, val height: Double, val nodes: DoubleArray, val edges: List<DoubleArray>, val failure: Throwable? = null)

fun interface FrameLayouter {
    /** Hosts run the entire nested layout on the platform worker, including assembly and routing. */
    val dispatcher: CoroutineDispatcher get() = Dispatchers.Default

    fun lay(request: FrameRequest): FrameResult
}

expect val DefaultFrameLayouter: FrameLayouter
