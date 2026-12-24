package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.product.trace.RenderTrace
import dev.shibasis.reaktor.blueprint.product.trace.RepaintReason

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.canvas.BundledEdgeLabel
import dev.shibasis.reaktor.blueprint.canvas.CanvasGrid
import dev.shibasis.reaktor.blueprint.canvas.CanvasPulse
import dev.shibasis.reaktor.blueprint.canvas.EdgeLabelBundler
import dev.shibasis.reaktor.blueprint.canvas.EdgeLabelCandidate
import dev.shibasis.reaktor.blueprint.canvas.contrasting
import dev.shibasis.reaktor.blueprint.product.hittest.ClearFrameSweep
import dev.shibasis.reaktor.blueprint.product.hittest.LazyLinkTraces
import dev.shibasis.reaktor.blueprint.product.hittest.LinkGeometryView
import dev.shibasis.reaktor.blueprint.product.hittest.ScreenOccupancyGrid
import kotlinx.coroutines.channels.Channel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal expect fun surfaceGraphFrameElapsed(): Double
internal expect val surfaceGraphViewportBridge: dev.shibasis.composeflow.compose.interaction.FlowViewportPlatformBridge?
@Composable internal expect fun surfaceGraphIdle(): (((Long) -> Boolean) -> Unit)?
internal expect val surfaceGraphMeshGrid: Boolean

internal data class SurfaceGraphDash(val on: Float, val off: Float)

internal class SurfaceGraphPen {
    var rgb = 0; var alpha = 1f; var width = 1f
    var glow = 0; var glowWidth = 0f
    var on = 0f; var off = 0f; var flowing = false; var round = true
    var head = 0f; var spread = Spread

    /** The least length of an arrowhead in pixels, and how far before the wire's end its tip lies in world units. */
    var headFloor = 0f; var headBack = 0f
    var straight = false; var lifted = false; var corner = 7f; var lead = false

    /** Colour of the gap a wire leaves around itself where it passes over others. Transparent leaves none. */
    var gap = 0

    /** Whether the wire keeps its strength under the pointer. */
    var steady = false

    /** Whether the wire is an open switch. */
    var open = false

    fun clear() {
        rgb = 0; alpha = 1f; width = 1f; glow = 0; glowWidth = 0f; on = 0f; off = 0f; flowing = false; round = true
        head = 0f; headFloor = 0f; headBack = 0f; spread = Spread; straight = false; lifted = false; corner = 7f; lead = false; gap = 0; steady = false; open = false
    }

    private companion object { val Spread = (PI / 7).toFloat() }
}

internal abstract class SurfaceGraphEngine(
    protected val graphics: GraphicsContext,
    private val scaled: Boolean,
    pictureBudgetBytes: Long = PictureCache.DEFAULT_MAX_BYTES,
) : AutoCloseable {
    protected val retainedPixelBytes: Long
        get() = buildSet<GraphicsLayer> {
            meshes.filterNotNullTo(this)
            layers.filterNotNullTo(this)
            addAll(retired)
            headers.filterNotNullTo(this)
            banners.filterNotNullTo(this)
            addAll(pills.values)
            addAll(chips.values)
            parts.forEach { add(it.layer) }
        }.sumOf { it.size.width.toLong() * it.size.height.toLong() * 4L }

    protected val replayOmission = mutableIntStateOf(-1)
    protected var replayCounts: IntArray? = null

    protected fun DrawScope.replayLayer(layer: GraphicsLayer, group: Int) {
        replayCounts?.let { if (group in it.indices) it[group]++ }
        if (replayOmission.intValue != group) drawLayer(layer)
    }

    val version = mutableIntStateOf(0)
    protected val signal = Channel<Unit>(Channel.CONFLATED)
    protected val unit = Density(1f)
    protected val stroker = SurfaceGraphStroker()
    private val scratch = SurfaceGraphMesh(false)
    private val still = SurfaceGraphMesh(false)
    protected var solid = scratch; private set
    protected val dimPaint = Paint().apply { alpha = FadeAlpha; colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(FadeSaturation) }) }
    protected val hoverDimPaint = Paint().apply { alpha = HoverFadeAlpha; colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(HoverFadeSaturation) }) }
    private val pen = SurfaceGraphPen()
    private val switch = WireSwitch()
    private val arrowX = FloatArray(3)
    private val arrowY = FloatArray(3)
    private val scratchDashes = LinkedHashMap<SurfaceGraphDash, SurfaceGraphMesh>()
    private val stillDashes = LinkedHashMap<SurfaceGraphDash, SurfaceGraphMesh>()
    private var dashed = scratchDashes
    private val flowing = LinkedHashMap<SurfaceGraphDash, SurfaceGraphMesh>()
    private val litFlowing = LinkedHashMap<SurfaceGraphDash, SurfaceGraphMesh>()
    private val draggedFlowing = LinkedHashMap<SurfaceGraphDash, SurfaceGraphMesh>()
    private val streams = arrayOf(flowing, litFlowing, draggedFlowing)
    private var stream = flowing
    private val shaders = HashMap<SurfaceGraphDash, Shader>()
    private val flowShaders = HashMap<SurfaceGraphDash, Array<Shader?>>()
    private var shaderZoom = Double.NaN
    private var shaderDensity = 0f
    private val sample by lazy { SurfaceGraphMesh(true).also { stroker.clear(); stroker.point(0f, 0f); stroker.point(24f, 0f); stroker.stroke(it, 1f, 1f, 0xFFFFFF, 1f, dashed = true); it.close() } }
    private val meshes = arrayOfNulls<GraphicsLayer>(KINDS)
    private val filled = BooleanArray(KINDS)
    protected val dirty = BooleanArray(KINDS) { true }
    protected var layers = arrayOfNulls<GraphicsLayer>(0)
    protected var cardBox = FloatArray(0)
    private val cardGrid = SpatialGrid()
    private val frameGrid = SpatialGrid()
    private val linkGrid = SpatialGrid()
    private var visibleCardHits = IntArray(64)
    private var visibleFrameHits = IntArray(32)
    private var visibleLinkHits = IntArray(64)
    protected val pictureCache = PictureCache(pictureBudgetBytes)
    internal val renderTrace = RenderTrace(pictureCache)
    private var frameTick = 0L
    private var worldRecordDeadline = TimeSource.Monotonic.markNow()
    private var worldRecordedThisFrame = 0
    protected var halo = IntArray(0)
    protected var dim = BooleanArray(0)
    protected var anyDim = false
    private var hoverLinked = BooleanArray(0)
    private var hoverFocus = false
    protected var frames: List<Frame> = emptyList()
    protected var frameBox = FloatArray(0)
    private var clear = BooleanArray(0)
    private var clearDirty = false
    private val labelOccupancy = ScreenOccupancyGrid()
    protected var links: List<Link> = emptyList()
    protected var linkBox = FloatArray(0)
    protected var labels: Map<String, String> = emptyMap()
    protected var focusLabels = false
    private val placed = ArrayList<Rect>()
    protected val linkLabelBounds: List<Rect> get() = if (labels.isEmpty()) emptyList() else placed
    protected var pulses: List<CanvasPulse> = emptyList()
    protected var labelExclusions: List<Rect> = emptyList()
    protected var shift = 0f
    private var linkIndex: Map<String, Int> = emptyMap()
    private var start = IntArray(1)
    private var points = FloatArray(0)
    private var curved = BooleanArray(0)
    private var lift = BooleanArray(0)
    private var seen = BooleanArray(0)
    private var tints = IntArray(0)
    private var alphas = FloatArray(0)
    private var flows = BooleanArray(0)
    private val linkTraces = LazyLinkTraces()
    private var linkGeometry = LinkGeometryView(linkGrid, linkBox, points, start, curved, alphas)
    private var drawnBannerIndices = IntArray(0)
    private var drawnBannerCount = 0
    private var headers = arrayOfNulls<GraphicsLayer>(0)
    private var headerKeys = arrayOfNulls<Any>(0)
    protected var banners = arrayOfNulls<GraphicsLayer>(0); private set
    protected var bannerKeys = arrayOfNulls<Any>(0); private set
    internal val frameLabelRevision = mutableIntStateOf(0)
    private var preparedRevision = -1
    private var preparedCamera: Viewport? = null
    private var preparedView = Size.Zero
    private val preparedInsets = FloatArray(4) { Float.NaN }
    private var preparedExclusions: List<Rect> = emptyList()
    private var bannerOrderOf: List<Frame>? = null
    private var bannerOrder = IntArray(0)
    private var bannerShown = BooleanArray(0)
    private var bannerDrawn = FloatArray(0)
    private var bannered = BooleanArray(0)
    private var bannerAt = FloatArray(0)
    private var banneredByX = IntArray(0)
    private var banneredPos = IntArray(0)
    private var maxBanneredWidth = 0.0
    private var roomCacheFrames: List<Frame>? = null
    private var roomCacheZoom = Float.NaN
    private var roomRightCache = FloatArray(0)
    private var roomLeftCache = FloatArray(0)
    private var labelBundleVersion = 0
    private var bundledCacheVersion = -1
    private var bundledCacheLabels: Map<String, String>? = null
    private var bundledCacheLinks: List<Link>? = null
    private var bundledCacheFocus = false
    private var bundledCacheHover = -1
    private var bundledCacheZoomBucket = Int.MIN_VALUE
    private var bundledCacheL = 0f
    private var bundledCacheT = 0f
    private var bundledCacheR = 0f
    private var bundledCacheB = 0f
    private var bundledCache: List<BundledEdgeLabel> = emptyList()
    /** Whether the names of areas are written over the map, and not in their headers. */
    protected var bannering = false
        private set
    private var corridorsOf: List<Link>? = null
    private var corridorFramesOf: List<Frame>? = null
    private var corridorAt = FloatArray(0)
    private var corridorCount = IntArray(0)
    private var corridorRide = BooleanArray(0)
    private var corridorFade = 0f
    private var corridorQuiet = false
    private var tallyDrawn = FloatArray(0)
    private var talliesDrawn = 0
    protected var groupsInView = 0; private set
    protected var namedInView = 0; private set
    protected val unnamedInView = ArrayList<String>()
    private val pills = LinkedHashMap<Pair<String, Color>, GraphicsLayer>()
    private val chips = LinkedHashMap<Pair<String, Color>, GraphicsLayer>()
    private var hovered = -1
    private var hoveredPin: String? = null
    private var hoveredLink = -1
    private var leads = BooleanArray(0)
    private var leading = false
    private var wireParts = WireParts(emptyList())
    private var hoverLeads: Collection<Int> = emptyList()
    private var dragged = BooleanArray(0)
    private var draggedList = IntArray(0)
    private var draggedCount = 0
    private var marked = BooleanArray(0)
    private var held = IntArray(16)
    private var returning = IntArray(16)
    private var returningCount = 0
    private val parts = ArrayList<Part>()
    private var stale = false
    private var spans = IntArray(0)
    private var others = arrayOfNulls<SurfaceGraphMesh>(0)
    private var main: SurfaceGraphMesh? = null
    private var mainFrom = 0

    /** The [restingCeiling] that the wires on screen were drawn under. */
    private var ceiling = 1f
    private val ceilingPaint = Paint()
    private val inset = FloatArray(4)
    private var aim: Viewport? = null
    private var aimSlot = -1
    private var cost = 2.milliseconds
    private val ends = ArrayList<FloatArray>()
    private val aimed = ArrayList<FloatArray>()
    private var idling = false
    private val tail = Path()
    private var ids: HashMap<String, Int>? = null
    private var touching: HashMap<String, MutableList<Int>>? = null
    protected var live = 0
    private val retired = ArrayList<GraphicsLayer>()
    protected var camera: Viewport? = null
    protected var viewport = Size.Zero
    protected var zoom = Double.NaN
    protected var density = 0f
    protected var wl = 0f; protected var wt = 0f; protected var wr = 0f; protected var wb = 0f
    private var moved = TimeSource.Monotonic.markNow() - 1.seconds
    protected val moving get() = moved.elapsedNow() < 120.milliseconds
    protected var pending = false
    protected var level = 2
        set(value) { if (field != value) { field = value; dirty[CARDS] = true; dirty[OVER] = true } }
    private var warmed = 0
    private var headersRecorded = 0

    protected abstract val warmups: Int
    protected abstract val warmable: Boolean
    protected abstract val canvas: Color
    protected open val grid: CanvasGrid? = null
    protected open val farZoom = .42
    protected open val headerZoom = 0.0
    protected open val fixedFrameLabels = false
    protected open val meshZoom = 0.0

    /** Cards, ports and wires are the same at every zoom: bodies stay in the mesh and text is painted on top. */
    protected open val sizeOnly = false

    /**
     * The most opaque that resting wires may get, however many of them run side by side. Below 1 they are drawn as one
     * picture that fades as a whole, so that a bundle seen from afar never adds up to a bold line.
     */
    protected open val restingCeiling = 1f
    protected open val worldPictures = false
    protected open val corridorZoom = 0.0
    protected open val corridorRgb = 0
    protected open val corridorsQuiet: Boolean get() = anyDim
    protected abstract val cardRadius: Float
    protected abstract fun pen(i: Int, pen: SurfaceGraphPen): Boolean
    protected abstract fun body(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float)
    protected open fun face(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {}
    protected open fun edge(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {}
    protected open fun extra(z: Float, fringe: Float, tolerance: Float) {}
    protected open fun shown(i: Int) = true

    protected open fun onLayerEvicted(cardIndex: Int, slot: Int) {}

    protected fun forEachVisibleCard(left: Float, top: Float, right: Float, bottom: Float, action: (Int) -> Unit) {
        cardGrid.queryRect(left, top, right, bottom, cardBox, action)
    }

    protected fun forEachVisibleFrame(left: Float, top: Float, right: Float, bottom: Float, action: (Int) -> Unit) {
        frameGrid.queryRect(left, top, right, bottom, frameBox, action)
    }

    protected fun touchingLinks(id: String): List<Int>? = touching(id)

    protected fun reliftLinks(demote: IntArray, demoteCount: Int, promote: IntArray, promoteCount: Int): Boolean {
        if (parts.size >= MaxWireParts) return false
        var litDirty = false
        for (n in 0 until demoteCount) {
            val i = demote[n]
            if (i !in lift.indices || !seen[i] || !lift[i]) continue
            lift[i] = false
            litDirty = true
            if (!dragged[i]) {
                if (returningCount == returning.size) returning = returning.copyOf(max(16, returningCount * 2))
                returning[returningCount++] = i
            }
        }
        for (n in 0 until promoteCount) {
            val i = promote[n]
            if (i !in lift.indices || !seen[i] || lift[i] || dragged[i]) continue
            hide(i)
            lift[i] = true
            litDirty = true
        }
        if (litDirty) {
            dirty[LIT] = true
            labelBundleVersion++
        }
        return true
    }

    protected fun updateCardBounds(index: Int, oldLeft: Float, oldTop: Float, oldRight: Float, oldBottom: Float) {
        val base = index * 4
        cardGrid.update(index, oldLeft, oldTop, oldRight, oldBottom, cardBox[base], cardBox[base + 1], cardBox[base + 2], cardBox[base + 3])
        clearDirty = true
    }

    protected open fun DrawScope.cardLabels(camera: Viewport) {}

    /** With [sizeOnly]: card titles in screen space. Returns the opacity of the smaller print, 0 to leave it out. */
    protected open fun DrawScope.cardTitles(camera: Viewport): Float = 0f

    protected open fun prints(i: Int): Boolean = true

    /** Opacity of the smaller print of a quiet card. */
    protected open val quietPrint: Float get() = QuietCards

    protected fun later(reason: RepaintReason) = defer(reason)

    protected val insets: FloatArray get() = inset

    protected val hoveredCard: Int get() = hovered

    protected fun isCardDimmed(i: Int): Boolean =
        if (anyDim) dim.getOrElse(i) { false } else (hoverFocus && hovered >= 0 && !hoverLinked.getOrElse(i) { false })

    protected fun coveredBanners(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (!bannering) return false
        for (k in 0 until namedInView) if (left < bannerDrawn[k * 4 + 2] && right > bannerDrawn[k * 4] && top < bannerDrawn[k * 4 + 3] && bottom > bannerDrawn[k * 4 + 1]) return true
        return false
    }

    protected fun covered(left: Float, top: Float, right: Float, bottom: Float): Boolean {
        if (bannering) {
            for (k in 0 until namedInView) if (left < bannerDrawn[k * 4 + 2] && right > bannerDrawn[k * 4] && top < bannerDrawn[k * 4 + 3] && bottom > bannerDrawn[k * 4 + 1]) return true
        }
        for (k in 0 until talliesDrawn) if (left < tallyDrawn[k * 4 + 2] && right > tallyDrawn[k * 4] && top < tallyDrawn[k * 4 + 3] && bottom > tallyDrawn[k * 4 + 1]) return true
        for (box in linkLabelBounds) if (left < box.right && right > box.left && top < box.bottom && bottom > box.top) return true
        return false
    }
    protected abstract fun current(i: Int, slot: Int): Boolean
    protected abstract fun record(i: Int, slot: Int, deadline: TimeSource.Monotonic.ValueTimeMark?)
    protected abstract fun DrawScope.placeholder(i: Int, slot: Int)
    protected open fun headerKey(i: Int): Any? = null
    protected open fun DrawScope.header(i: Int, key: Any, x: Float, y: Float) {}
    protected open fun banner(i: Int, own: Float, free: Float, zoom: Double, compact: Boolean): GraphicsLayer? = null

    protected open fun cardId(i: Int): String? = null

    protected open fun end(i: Int, to: Boolean): String? = if (to) links[i].to else links[i].from

    protected open fun endTitle(i: Int, to: Boolean): String? = null

    protected fun cardOf(id: String): Int = (ids ?: HashMap<String, Int>().also { map -> for (i in 0 until cardBox.size / 4) cardId(i)?.let { map[it] = i } }.also { ids = it })[id] ?: -1

    /** Turns the pen of wire [i] into the one it has under the pointer. */
    protected open fun hover(i: Int, pen: SurfaceGraphPen) = hover(pen)

    protected open fun hover(pen: SurfaceGraphPen) {
        pen.alpha = 1f; pen.width += .9f; pen.flowing = false
        if (pen.glow ushr 24 == 0) { pen.glow = pen.rgb or 0xFF000000.toInt(); pen.glowWidth = 5f }
    }

    /** Whether wire [i] runs away from [card] rather than into it. Null when it does neither. */
    protected fun wireLeaves(i: Int, card: String): Boolean? = wireParts.leaves(i, card)

    /** The colour that names a wire which was not drawn yet, or was drawn without one. */
    protected open fun wireInk(i: Int): Int = canvas.contrasting().toArgb()

    /** The fill of a chip that names the far end of a wire of this colour. Its pointer is drawn in the same one. */
    protected open fun chipFill(color: Color): Color = color

    private fun labelInk(i: Int): Int = (tints[i].takeIf { it and OpaqueRgb != 0 } ?: wireInk(i)) or OpaqueAlpha

    /** Whether the name of an area lies inside its own frame in a view of this size, instead of above it. */
    protected open fun docks(view: Size): Boolean = false

    /** How far inside the frame of area [i] its docked name starts, on screen. */
    protected open fun dockInset(i: Int, z: Float): Float = DockInset

    /**
     * The docked name of area [i], in a frame [own] wide on screen with [free] room up to the next one. It is [pinned]
     * while the view has scrolled past the frame's top and the name stays behind over the cards.
     */
    protected open fun dockedBanner(i: Int, own: Float, free: Float, zoom: Double, pinned: Boolean): GraphicsLayer? = null

    protected open fun bannerLift(height: Float, z: Float, clear: Boolean) = max(BlueprintEngine.FrameTop.toFloat() * z - height - 2f, -Above * z)
    protected open fun pill(label: String, color: Color): GraphicsLayer? = null
    protected open fun chip(label: String, color: Color): GraphicsLayer? = null
    protected open fun DrawScope.background(camera: Viewport) = drawRect(canvas, size = viewport)
    protected open fun DrawScope.overlay(camera: Viewport) {}
    protected abstract fun DrawScope.warm(step: Int): Boolean
    protected open fun DrawScope.interaction(i: Int, slot: Int) {}

    protected open fun DrawScope.direct(i: Int, slot: Int) {
        renderTrace.placeholders++
        placeholder(i, slot)
    }

    protected open fun pictureBytes(i: Int): Long {
        val at = i * 4
        val width = ceil(cardBox[at + 2] - cardBox[at]).toLong() + 1
        val height = ceil(cardBox[at + 3] - cardBox[at + 1]).toLong() + 1
        return width * height * 4L
    }

    protected fun invalidate(reason: RepaintReason) {
        renderTrace.note(reason)
        renderTrace.invalidations++
        renderTrace.versionChanges++
        version.intValue++
    }

    protected fun index(frames: List<Frame>, links: List<Link>, boxes: FloatArray) {
        cardBox = boxes
        val count = boxes.size / 4
        if (halo.size != count) { halo = IntArray(count); dim = BooleanArray(count) }
        if (hoverLinked.size != count) hoverLinked = BooleanArray(count)
        hoverFocus = false
        this.frames = frames
        frameBox = FloatArray(frames.size * 4).also { box -> frames.forEachIndexed { i, f -> box.put(i, f.x, f.y, f.width, f.height) } }
        clear = ClearFrameSweep.computeClearRootFrames(frames, frameBox, cardBox)
        clearDirty = false
        (headers + banners).forEach { it?.let(graphics::releaseGraphicsLayer) }
        headers = arrayOfNulls(frames.size); headerKeys = arrayOfNulls(frames.size); banners = arrayOfNulls(frames.size); bannerKeys = arrayOfNulls(frames.size)
        this.links = links
        linkIndex = HashMap<String, Int>(links.size * 2).also { map -> links.forEachIndexed { i, link -> map[link.id] = i } }
        start = IntArray(links.size + 1).also { s -> links.forEachIndexed { i, link -> s[i + 1] = s[i] + link.points.size * 2 } }
        points = FloatArray(start[links.size])
        linkBox = FloatArray(links.size * 4)
        curved = BooleanArray(links.size) { links[it].curve && links[it].points.size == 4 }
        for (i in links.indices) {
            var l = Float.POSITIVE_INFINITY; var t = Float.POSITIVE_INFINITY; var r = Float.NEGATIVE_INFINITY; var b = Float.NEGATIVE_INFINITY
            links[i].points.forEachIndexed { k, (x, y) ->
                val px = x.toFloat(); val py = y.toFloat()
                points[start[i] + k * 2] = px; points[start[i] + k * 2 + 1] = py
                l = min(l, px); t = min(t, py); r = max(r, px); b = max(b, py)
            }
            linkBox[i * 4] = l; linkBox[i * 4 + 1] = t; linkBox[i * 4 + 2] = r; linkBox[i * 4 + 3] = b
        }
        lift = BooleanArray(links.size); seen = BooleanArray(links.size); tints = IntArray(links.size); alphas = FloatArray(links.size); flows = BooleanArray(links.size)
        linkTraces.reset(links.size)
        touching = null
        hovered = -1
        hoveredPin = null
        hoveredLink = -1
        ids = null
        leads = BooleanArray(links.size)
        leading = false
        wireParts = WireParts(links)
        hoverLeads = emptyList()
        ends.clear()
        dragged = BooleanArray(links.size)
        draggedCount = 0
        marked = BooleanArray(links.size)
        returningCount = 0
        spans = IntArray(links.size * 4)
        others = arrayOfNulls(links.size)
        cardGrid.rebuild(cardBox, count)
        frameGrid.rebuild(frameBox, frames.size)
        linkGrid.rebuild(linkBox, links.size)
        linkGeometry = LinkGeometryView(linkGrid, linkBox, points, start, curved, alphas)
        drawnBannerCount = 0
        bannerOrderOf = null
        roomCacheFrames = null
        labelBundleVersion++
        invalidateFrameLabels()
        invalidateGeometry()
    }

    protected fun invalidateFrameLabels() {
        frameLabelRevision.intValue++
    }

    private fun invalidateGeometry() {
        dirty[UNDER] = true
        dirty[WIRES] = true
        dirty[CARDS] = true
        dirty[OVER] = true
        dirty[HOVER] = true
        dirty[DRAGGED] = true
        dirty[DRAGGED_LIT] = true
        // The static wire pass also rebuilds the lifted pass. The grid is independent of graph edits.
    }

    protected fun reroute(frames: List<Frame>, links: List<Link>, rerouted: IntArray, count: Int): Boolean {
        if (frames.size != this.frames.size || links.size != this.links.size) return false
        for (i in frames.indices) if (frames[i].key != this.frames[i].key || frames[i].parent != this.frames[i].parent) return false
        var framesChanged = false
        for (i in frames.indices) {
            val frame = frames[i]
            if (frame === this.frames[i] || frame == this.frames[i]) continue
            framesChanged = true
            val base = i * 4
            val oldLeft = frameBox[base]; val oldTop = frameBox[base + 1]
            val oldRight = frameBox[base + 2]; val oldBottom = frameBox[base + 3]
            frameBox.put(i, frame.x, frame.y, frame.width, frame.height)
            frameGrid.update(i, oldLeft, oldTop, oldRight, oldBottom, frameBox[base], frameBox[base + 1], frameBox[base + 2], frameBox[base + 3])
            headers[i]?.let(graphics::releaseGraphicsLayer); headers[i] = null; headerKeys[i] = null
            banners[i]?.let(graphics::releaseGraphicsLayer); banners[i] = null; bannerKeys[i] = null
            dirty[UNDER] = true
        }
        this.frames = frames
        if (framesChanged) {
            clearDirty = true
            bannerOrderOf = null
            roomCacheFrames = null
            invalidateFrameLabels()
        }
        this.links = links
        for (n in 0 until count) {
            val i = rerouted[n]
            val base = i * 4
            val oldLeft = linkBox[base]; val oldTop = linkBox[base + 1]
            val oldRight = linkBox[base + 2]; val oldBottom = linkBox[base + 3]
            var l = Float.POSITIVE_INFINITY; var t = Float.POSITIVE_INFINITY; var r = Float.NEGATIVE_INFINITY; var b = Float.NEGATIVE_INFINITY
            links[i].points.forEachIndexed { k, (x, y) ->
                val px = x.toFloat(); val py = y.toFloat()
                points[start[i] + k * 2] = px; points[start[i] + k * 2 + 1] = py
                l = min(l, px); t = min(t, py); r = max(r, px); b = max(b, py)
            }
            linkBox[base] = l; linkBox[base + 1] = t; linkBox[base + 2] = r; linkBox[base + 3] = b
            linkGrid.update(i, oldLeft, oldTop, oldRight, oldBottom, l, t, r, b)
            curved[i] = links[i].curve && links[i].points.size == 4
            linkTraces.invalidate(i)
        }
        hold(rerouted, count)
        return true
    }

    protected fun ready(cards: Set<String>) {
        var count = 0
        for (id in cards) touching(id)?.forEach { i -> if (count == held.size) held = held.copyOf(count * 2); held[count++] = i }
        hold(held, count)
    }

    private fun hold(list: IntArray, count: Int) {
        for (n in 0 until count) marked[list[n]] = true
        val left = draggedCount
        for (n in 0 until left) draggedList[n].let { i ->
            if (marked[i]) return@let
            dragged[i] = false
            if (returningCount == returning.size) returning = returning.copyOf(returningCount * 2)
            returning[returningCount++] = i
        }
        if (draggedList.size < count) draggedList = IntArray(max(16, count * 2))
        draggedCount = 0
        for (n in 0 until count) {
            val i = list[n]
            if (!marked[i]) continue
            marked[i] = false
            if (!dragged[i]) { dragged[i] = true; hide(i) }
            draggedList[draggedCount++] = i
        }
        if (draggedCount > 0 || left > 0) { dirty[DRAGGED] = true; dirty[DRAGGED_LIT] = true; dirty[HOVER] = true }
    }

    private fun touching(id: String): List<Int>? = (touching ?: HashMap<String, MutableList<Int>>().also { map ->
        links.forEachIndexed { i, link -> map.getOrPut(link.from) { mutableListOf() } += i; map.getOrPut(link.to) { mutableListOf() } += i }
    }.also { touching = it })[id]

    private fun hide(i: Int) {
        if (lift[i]) dirty[LIT] = true
        blank(still, spans[i * 4], spans[i * 4 + 1])
        others[i]?.let { blank(it, spans[i * 4 + 2], spans[i * 4 + 3]) }
        spans[i * 4] = 0; spans[i * 4 + 1] = 0; others[i] = null
    }

    private fun blank(mesh: SurfaceGraphMesh, from: Int, to: Int) {
        if (from >= to) return
        mesh.blank(from, to)
        var b = mesh.batchAt(from)
        while (b < mesh.batchCount && mesh.batches[b * 4 + 2] < to) {
            parts.firstOrNull { it.mesh === mesh && it.batch == b }?.let { it.stale = true; stale = true }
            b++
        }
    }

    protected fun FloatArray.put(i: Int, x: Double, y: Double, width: Double, height: Double) {
        this[i * 4] = x.toFloat(); this[i * 4 + 1] = y.toFloat(); this[i * 4 + 2] = (x + width).toFloat(); this[i * 4 + 3] = (y + height).toFloat()
    }

    protected fun DrawScope.frame(
        camera: Viewport,
        viewport: Size,
        density: Float,
        elapsed: Double = surfaceGraphFrameElapsed(),
    ) {
        if (viewport.width <= 0f || viewport.height <= 0f) return
        frameTick++
        renderTrace.frames++
        worldRecordedThisFrame = 0
        headersRecorded = 0
        val displaced = camera != this@SurfaceGraphEngine.camera
        if (displaced) moved = TimeSource.Monotonic.markNow()
        renderTrace.note(if (displaced) RepaintReason.Camera else RepaintReason.External)
        val ceiling = if (moving) 2.0 else 3.0
        val spare = if (elapsed.isNaN()) ceiling else (5.0 - elapsed).coerceIn(.5, ceiling)
        val deadline = TimeSource.Monotonic.markNow() + spare.milliseconds
        this@SurfaceGraphEngine.camera = camera
        this@SurfaceGraphEngine.viewport = viewport
        val forced = window(camera, viewport, density)
        trim(camera, viewport)
        if (forced || spare > 1.0 || !moving) tessellate(forced || spare >= 2.0 || !moving)
        if (dirty.any { it } || stale || returningCount > 0 || (camera.zoom / zoom).toFloat() != 1f) {
            defer(RepaintReason.DeferredMesh)
        }
        worldRecordDeadline = TimeSource.Monotonic.markNow() + WorldPictureBudget
        if (warmed < warmups && warmable && !moving && !deadline.hasPassedNow() && warm(warmed)) warmed++
        paint(camera, deadline)
        retireLayers()
        renderTrace.finishFrame(displaced, pending)
        if (pending && signal.trySend(Unit).isSuccess) renderTrace.scheduledFrames++
        pending = false
    }

    private fun defer(reason: RepaintReason) {
        renderTrace.note(reason)
        pending = true
    }

    private fun retireLayers() {
        repeat(min(retired.size, MaxRetiredPerFrame)) {
            graphics.releaseGraphicsLayer(retired.removeAt(retired.lastIndex))
            live--
        }
        if (retired.isNotEmpty()) defer(RepaintReason.Retirement)
    }

    /** One conflated request per draw. A hidden surface that stops drawing cannot feed a polling loop. */
    suspend fun run() {
        for (ignored in signal) {
            withFrameNanos {
                if (renderTrace.actionablePendingWork) {
                    renderTrace.versionChanges++
                    version.intValue++
                }
            }
        }
    }

    open fun trimHidden() {
        aim = null
        renderTrace.actionablePendingWork = false
        meshes.forEach { it?.let(graphics::releaseGraphicsLayer) }
        meshes.fill(null)
        filled.fill(false)
        dirty.fill(true)
        parts.forEach { graphics.releaseGraphicsLayer(it.layer) }
        parts.clear()
        stale = false
        for (i in layers.indices) {
            layers[i]?.let { layer ->
                graphics.releaseGraphicsLayer(layer)
                layers[i] = null
                onLayerEvicted(i / 2, i % 2)
            }
        }
        retired.forEach(graphics::releaseGraphicsLayer)
        retired.clear()
        live = 0
        pictureCache.clear()
        headers.forEach { it?.let(graphics::releaseGraphicsLayer) }
        headers.fill(null)
        headerKeys.fill(null)
        banners.forEach { it?.let(graphics::releaseGraphicsLayer) }
        banners.fill(null)
        bannerKeys.fill(null)
        pills.values.forEach(graphics::releaseGraphicsLayer)
        pills.clear()
        chips.values.forEach(graphics::releaseGraphicsLayer)
        chips.clear()
        shaders.clear()
        flowShaders.clear()
        shaderZoom = Double.NaN
        scratch.trim()
        still.trim()
        scratchDashes.values.forEach(SurfaceGraphMesh::trim)
        stillDashes.values.forEach(SurfaceGraphMesh::trim)
        streams.forEach { map -> map.values.forEach(SurfaceGraphMesh::trim) }
        stroker.trim()
        zoom = Double.NaN
        preparedRevision = -1
        bundledCacheVersion = -1
        bundledCache = emptyList()
    }

    override fun close() = release()

    open fun release() {
        signal.close()
        aim = null
        renderTrace.actionablePendingWork = false
        meshes.forEach { it?.let(graphics::releaseGraphicsLayer) }; meshes.fill(null)
        parts.forEach { graphics.releaseGraphicsLayer(it.layer) }; parts.clear()
        (layers.asList() + retired + headers + banners).forEach { it?.let(graphics::releaseGraphicsLayer) }; layers.fill(null); headers.fill(null); banners.fill(null); retired.clear(); live = 0
        pictureCache.clear()
        (pills.values + chips.values).forEach(graphics::releaseGraphicsLayer); pills.clear(); chips.clear()
        shaders.clear(); flowShaders.clear()
        scratch.trim(); still.trim()
        scratchDashes.values.forEach(SurfaceGraphMesh::trim)
        stillDashes.values.forEach(SurfaceGraphMesh::trim)
        streams.forEach { map -> map.values.forEach(SurfaceGraphMesh::trim) }
        stroker.trim()
        bundledCacheVersion = -1; bundledCache = emptyList()
    }

    fun cardIndex(x: Float, y: Float): Int = cardGrid.topHit(x, y, cardBox, ::shown)

    fun frameAt(x: Float, y: Float): Frame? {
        val z = camera?.zoom?.toFloat() ?: return null
        var best = -1
        if (bannering) {
            for (slot in 0 until drawnBannerCount) {
                val i = drawnBannerIndices[slot]
                if (i <= best) continue
                val tab = banners[i] ?: continue
                if (!bannered.getOrElse(i) { false } || !bannerShown.getOrElse(i) { false }) continue
                val left = frameBox[i * 4]
                val top = frameBox[i * 4 + 1]
                val dx = (x - left) * z - bannerAt.getOrElse(i * 2) { 0f }
                val dy = (y - top) * z - bannerAt.getOrElse(i * 2 + 1) { 0f }
                if (dx >= 0f && dx <= tab.size.width && dy >= 0f && dy <= tab.size.height) best = i
            }
        }
        if (level == 2) {
            val headerHeight = BlueprintEngine.FrameTop.toFloat()
            frameGrid.queryRect(x, y - headerHeight, x, y, frameBox) { i ->
                if (i <= best) return@queryRect
                val left = frameBox[i * 4]
                val top = frameBox[i * 4 + 1]
                if (x >= left && x <= frameBox[i * 4 + 2] && y >= top && y <= top + headerHeight) {
                    best = i
                }
            }
        }
        return if (best >= 0) frames[best] else null
    }

    fun linkAt(x: Float, y: Float, tolerance: Float): Link? = linkIndexAt(x, y, tolerance) { true }.takeIf { it >= 0 }?.let(links::get)

    protected fun linkIndexAt(x: Float, y: Float, tolerance: Float, wanted: (Int) -> Boolean): Int =
        linkTraces.hitLink(x, y, tolerance, linkGeometry, currentZoomBand(), wanted)

    internal fun tracedLinkCount(): Int = linkTraces.tracedLinkCount

    private fun currentZoomBand(): Int =
        linkTraces.zoomBandFor(camera?.zoom?.toFloat() ?: zoom.toFloat())

    private fun window(camera: Viewport, viewport: Size, density: Float): Boolean {
        val s = (camera.zoom / zoom).toFloat()
        val l = -camera.x.toFloat() / s; val t = -camera.y.toFloat() / s
        if ((s == 1f || scaled && moving && s in .8f..1.25f) && density == this.density && l >= wl && t >= wt && l + viewport.width / s <= wr && t + viewport.height / s <= wb) return false
        val margin = if (scaled || s == 1f) .25f else 0f
        zoom = camera.zoom; this.density = density
        wl = -camera.x.toFloat() - viewport.width * margin; wt = -camera.y.toFloat() - viewport.height * margin
        wr = wl + viewport.width * (1 + 2 * margin); wb = wt + viewport.height * (1 + 2 * margin)
        dirty[GRID] = true
        invalidateGeometry()
        return true
    }

    private fun tessellate(wired: Boolean) {
        val z = zoom.toFloat(); val fringe = 1f / density; val tolerance = .2f / density
        val l = wl / z; val t = wt / z; val r = wr / z; val b = wb / z
        corridorFade = corridorShare(zoom, corridorZoom)
        if (corridorFade > 0f) corridorState()
        if (corridorFade > 0f && corridorsQuiet != corridorQuiet) { corridorQuiet = corridorsQuiet; dirty[OVER] = true }
        if (dirty[GRID]) grid(z)
        if (dirty[UNDER]) {
            clear(false)
            val (hits, count) = frameGrid.collectRectSorted(l, t, r, b, frameBox, visibleFrameHits)
            visibleFrameHits = hits
            for (k in 0 until count) {
                val i = hits[k]
                body(i, frameBox[i * 4] * z - wl, frameBox[i * 4 + 1] * z - wt, frameBox[i * 4 + 2] * z - wl, frameBox[i * 4 + 3] * z - wt, z, fringe, tolerance)
            }
            commit(UNDER, false)
        }
        if (dirty[WIRES]) { if (wired) wires(z, fringe, tolerance) else pending = true }
        else if (returningCount > 0 || stale) { if (wired) settle(z, fringe, tolerance) else pending = true }
        if (dirty[LIT] && !dirty[WIRES]) lit(z, fringe, tolerance)
        if (dirty[DRAGGED] || dirty[DRAGGED_LIT]) dragging(z, fringe, tolerance)
        if (dirty[HOVER]) { if (wired) hovers(z, fringe, tolerance) else pending = true }
        if (dirty[CARDS]) {
            clear(false)
            val radius = cardRadius * z
            val (hits, count) = cardGrid.collectRectSorted(l, t, r, b, cardBox, visibleCardHits)
            visibleCardHits = hits
            for (k in 0 until count) {
                val i = hits[k]
                if (!shown(i)) continue
                val x0 = cardBox[i * 4] * z - wl; val y0 = cardBox[i * 4 + 1] * z - wt; val x1 = cardBox[i * 4 + 2] * z - wl; val y1 = cardBox[i * 4 + 3] * z - wt
                val glow = halo[i]
                if (glow ushr 24 != 0) for (g in 0..2) {
                    val half = GLOWS[g * 2] / 2 * min(1f, z)
                    stroker.roundRect(x0 - half, y0 - half, x1 + half, y1 + half, radius + half, tolerance)
                    stroker.outline(solid, half, fringe, glow, GLOWS[g * 2 + 1] * if (dim[i]) .2f else 1f)
                }
                if (level == 0 || sizeOnly) face(i, x0, y0, x1, y1, z, fringe, tolerance)
            }
            commit(CARDS, false)
            if (sizeOnly) dirty[FOCUS] = true
        }
        if (dirty[FOCUS]) { if (sizeOnly) focus(z, fringe, tolerance) else dirty[FOCUS] = false }
        if (dirty[OVER]) {
            clear(false)
            if (level > 0 && !sizeOnly) {
                val (hits, count) = cardGrid.collectRectSorted(l, t, r, b, cardBox, visibleCardHits)
                visibleCardHits = hits
                for (k in 0 until count) {
                    val i = hits[k]
                    if (shown(i)) edge(i, cardBox[i * 4] * z - wl, cardBox[i * 4 + 1] * z - wt, cardBox[i * 4 + 2] * z - wl, cardBox[i * 4 + 3] * z - wt, z, fringe, tolerance)
                }
            }
            if (corridorFade > 0f) corridors(z, fringe, tolerance, l, t, r, b)
            commit(OVER, false)
        }
    }

    private fun grid(z: Float) {
        val spec = grid ?: return commit(GRID, false) {}
        val minor = (spec.step * z).toFloat(); val major = minor * spec.every
        val near = fade(minor); val far = fade(major)
        if (surfaceGraphMeshGrid) {
            clear(false)
            if (near > 0f) rules(minor, spec.minor, spec.minor.alpha * near, 1f)
            if (far > 0f) rules(major, spec.major, spec.major.alpha * far, spec.weight)
            return commit(GRID, false)
        }
        commit(GRID, near > 0f || far > 0f) {
            if (near > 0f) lines(minor, spec.minor.copy(alpha = spec.minor.alpha * near), 1f / density)
            if (far > 0f) lines(major, spec.major.copy(alpha = spec.major.alpha * far), spec.weight / density)
        }
    }

    private fun rules(spacing: Float, color: Color, alpha: Float, weight: Float) {
        val rgb = color.toArgb(); val fringe = 1f / density; val half = weight * fringe / 2
        val w = wr - wl; val h = wb - wt
        var x = ceil(wl / spacing) * spacing - wl
        while (x <= w) { stroker.clear(); stroker.point(x, 0f); stroker.point(x, h); stroker.stroke(solid, half, fringe, rgb, alpha); x += spacing }
        var y = ceil(wt / spacing) * spacing - wt
        while (y <= h) { stroker.clear(); stroker.point(0f, y); stroker.point(w, y); stroker.stroke(solid, half, fringe, rgb, alpha); y += spacing }
    }

    private fun fade(spacing: Float) = ((spacing - 5f) / 4f).coerceIn(0f, 1f)

    private fun DrawScope.lines(spacing: Float, color: Color, width: Float) {
        val w = wr - wl; val h = wb - wt
        var x = ceil(wl / spacing) * spacing - wl
        while (x <= w) { drawRect(color, Offset(x - width / 2, 0f), Size(width, h)); x += spacing }
        var y = ceil(wt / spacing) * spacing - wt
        while (y <= h) { drawRect(color, Offset(0f, y - width / 2), Size(w, width)); y += spacing }
    }

    private fun wires(z: Float, fringe: Float, tolerance: Float) {
        solid = still; dashed = stillDashes
        clear(true)
        flowing.values.forEach { it.clear() }
        spans.fill(0); others.fill(null); returningCount = 0
        ceiling = restingCeiling
        extra(z, fringe, tolerance)
        if (draggedCount == 0) {
            lift.fill(false); seen.fill(false); alphas.fill(0f); leads.fill(false)
        } else {
            for (i in links.indices) {
                if (!dragged[i]) { lift[i] = false; seen[i] = false; alphas[i] = 0f; leads[i] = false }
            }
        }
        val (hits, count) = linkGrid.collectRectSorted(wl / z, wt / z, wr / z, wb / z, linkBox, visibleLinkHits)
        visibleLinkHits = hits
        for (k in 0 until count) {
            val i = hits[k]
            if (!dragged[i]) rest(i, z, fringe, tolerance)
        }
        seal()
        stage(true)
        dirty[WIRES] = false
        labelBundleVersion++
        lit(z, fringe, tolerance)
    }

    private fun settle(z: Float, fringe: Float, tolerance: Float) {
        if (returningCount > 0) {
            solid = still; dashed = stillDashes
            for (n in 0 until returningCount) returning[n].let { if (!dragged[it] && spans[it * 4] == spans[it * 4 + 1] && others[it] == null) rest(it, z, fringe, tolerance) }
            returningCount = 0
            seal()
        }
        stage(false)
    }

    private fun rest(i: Int, z: Float, fringe: Float, tolerance: Float) {
        lift[i] = false; alphas[i] = 0f; leads[i] = false
        seen[i] = inside(linkBox, i, wl / z, wt / z, wr / z, wb / z)
        if (!seen[i]) return
        pen.clear()
        if (!pen(i, pen)) return
        if (pen.lifted) { lift[i] = true; dirty[LIT] = true; return }
        if (corridorFade > 0f && !pen.lead && corridorRide.getOrElse(i) { false }) pen.alpha *= 1f - corridorFade
        val from = solid.indexCount
        main = null
        val strength = pen.alpha
        pen.alpha = min(strength / ceiling, 1f)
        wire(i, z, fringe, tolerance)
        if (alphas[i] > 0f) alphas[i] = strength
        spans[i * 4] = from; spans[i * 4 + 1] = solid.indexCount
        main?.takeIf { it !== solid }?.let { others[i] = it; spans[i * 4 + 2] = mainFrom; spans[i * 4 + 3] = it.indexCount }
    }

    private fun seal() {
        still.close(); stillDashes.values.forEach { it.close() }; flowing.values.forEach { it.close() }
        solid = scratch; dashed = scratchDashes
    }

    private fun stage(all: Boolean) {
        val spare = ArrayList<GraphicsLayer>()
        if (all) { parts.mapTo(spare) { it.layer }; parts.clear() }
        fun take(mesh: SurfaceGraphMesh, dash: SurfaceGraphDash?) {
            var b = parts.count { it.mesh === mesh }
            while (b < mesh.batchCount) parts += Part(mesh, b++, dash, spare.removeLastOrNull() ?: graphics.createGraphicsLayer())
        }
        take(still, null)
        for ((dash, mesh) in stillDashes) take(mesh, dash)
        spare.forEach(graphics::releaseGraphicsLayer)
        val size = IntSize(ceil(wr - wl).toInt(), ceil(wb - wt).toInt())
        for (part in parts) if (part.stale) {
            part.stale = false
            val shader = part.dash?.let(::shader)
            renderTrace.meshRecords++
            part.layer.record(unit, LayoutDirection.Ltr, size) { drawSurfaceGraphMesh(part.mesh, shader, part.batch, part.batch + 1) }
        }
        stale = false
    }

    private fun lit(z: Float, fringe: Float, tolerance: Float) {
        stream = litFlowing
        litFlowing.values.forEach { it.clear() }
        clear(true)
        val (hits, count) = linkGrid.collectRectSorted(wl / z, wt / z, wr / z, wb / z, linkBox, visibleLinkHits)
        visibleLinkHits = hits
        for (k in 0 until count) {
            val i = hits[k]
            if (lift[i] && !dragged[i]) { pen.clear(); if (pen(i, pen)) wire(i, z, fringe, tolerance) }
        }
        commit(LIT, true)
        stream = flowing
        leading = leads.any { it }
        labelBundleVersion++
    }

    private fun dragging(z: Float, fringe: Float, tolerance: Float) {
        stream = draggedFlowing
        draggedFlowing.values.forEach { it.clear() }
        clear(true)
        val l = wl / z; val t = wt / z; val r = wr / z; val b = wb / z
        var lifted = false
        for (n in 0 until draggedCount) {
            val i = draggedList[n]
            lift[i] = false; alphas[i] = 0f; leads[i] = false
            seen[i] = inside(linkBox, i, l, t, r, b)
            if (!seen[i]) continue
            pen.clear()
            if (!pen(i, pen)) continue
            if (pen.lifted) { lift[i] = true; lifted = true } else wire(i, z, fringe, tolerance)
        }
        commit(DRAGGED, true)
        clear(true)
        if (lifted) for (n in 0 until draggedCount) draggedList[n].let { i -> if (lift[i]) { pen.clear(); if (pen(i, pen)) wire(i, z, fringe, tolerance) } }
        commit(DRAGGED_LIT, true)
        stream = flowing
        leading = leads.any { it }
    }

    private fun hovers(z: Float, fringe: Float, tolerance: Float) {
        clear(true)
        val l = wl / z; val t = wt / z; val r = wr / z; val b = wb / z
        val named = ArrayList<Int>()
        hoverWires().forEach { i ->
            pen.clear()
            if (!pen(i, pen)) return@forEach
            hover(i, pen)
            if (sizeOnly) tints[i] = pen.rgb
            if (sizeOnly && pen.alpha > 0f) named += i
            if (inside(linkBox, i, l, t, r, b)) wire(i, z, fringe, tolerance, false)
        }
        hoverLeads = named
        commit(HOVER, true)
    }

    /** The wires under attention: the one below the pointer, or those of the card or port below it. */
    private fun hoverWires(): Collection<Int> {
        if (hoveredLink >= 0) return wireParts.whole(listOf(hoveredLink))
        val id = hovered.takeIf { it >= 0 }?.let(::cardId) ?: return emptyList()
        return wireParts.whole(touching(id).orEmpty().filter { meetsHover(links[it], id) })
    }

    private fun meetsHover(link: Link, id: String): Boolean =
        hoveredPin == null || link.from == id && link.fromPort == hoveredPin || link.to == id && link.toPort == hoveredPin

    /** Redraws the cards that keep their strength while the rest are quiet. */
    private fun focus(z: Float, fringe: Float, tolerance: Float) {
        clear(false)
        if (quietsCards()) {
            val (hits, count) = cardGrid.collectRectSorted(wl / z, wt / z, wr / z, wb / z, cardBox, visibleCardHits)
            visibleCardHits = hits
            for (k in 0 until count) {
                val i = hits[k]
                if (!shown(i) || !hoverLinked.getOrElse(i) { false }) continue
                val at = i * 4
                face(i, cardBox[at] * z - wl, cardBox[at + 1] * z - wt, cardBox[at + 2] * z - wl, cardBox[at + 3] * z - wt, z, fringe, tolerance)
            }
        }
        commit(FOCUS, false)
    }

    private fun quietsCards(): Boolean = !anyDim && hoverFocus && hovered >= 0

    fun hover(x: Float, y: Float, reach: Float = 0f) {
        val card = if (x.isNaN() || endAt(x, y) != null) -1 else pointed(x, y)
        val pin = if (card >= 0 && level == 2) pinKey(card, x, y) else null
        val link = if (card < 0 && !x.isNaN() && reach > 0f) visibleLinkAt(x, y, reach) else -1
        if (card == hovered && pin == hoveredPin && link == hoveredLink) return
        val wasHoverFocus = hoverFocus
        hovered = card
        hoveredPin = pin
        hoveredLink = link
        updateHoverNeighborhood()
        dirty[HOVER] = true
        if (level == 0 && (wasHoverFocus || hoverFocus)) dirty[CARDS] = true
        if (sizeOnly) dirty[FOCUS] = true
        invalidate(RepaintReason.Interaction)
    }

    /** The card a pointer means, which can be one whose port reaches out of its box. */
    protected open fun pointed(x: Float, y: Float): Int = cardIndex(x, y)

    protected val hoveredPort: String? get() = hoveredPin

    private fun updateHoverNeighborhood() {
        val count = cardBox.size / 4
        if (hoverLinked.size != count) hoverLinked = BooleanArray(count)
        if (hovered < 0 || anyDim || count <= 1) {
            hoverFocus = false
            return
        }
        val id = cardId(hovered)
        if (id == null) {
            hoverFocus = false
            return
        }
        hoverLinked.fill(false)
        hoverLinked[hovered] = true
        touching(id)?.forEach { i ->
            if (!meetsHover(links[i], id)) return@forEach
            val fromIdx = cardOf(links[i].from)
            if (fromIdx >= 0 && fromIdx < count) hoverLinked[fromIdx] = true
            val toIdx = cardOf(links[i].to)
            if (toIdx >= 0 && toIdx < count) hoverLinked[toIdx] = true
        }
        hoverFocus = true
    }

    open fun visibleLinkAt(x: Float, y: Float, tolerance: Float): Int = linkIndexAt(x, y, tolerance) { alphas[it] >= .2f }

    protected open fun pinKey(i: Int, x: Float, y: Float): String? = null

    private fun wire(i: Int, z: Float, fringe: Float, tolerance: Float, keep: Boolean = true) {
        val first = start[i]; val end = start[i + 1]
        if (end - first < 4 || pen.alpha <= 0f) return
        if (keep) { tints[i] = pen.rgb; alphas[i] = pen.alpha; flows[i] = pen.flowing; leads[i] = pen.lead }
        val unit = if (scaled) z else 1f
        // Subpixel strokes vanish at some pixel alignments while the camera pans.
        val width = if (scaled && pen.width > 0f) max(pen.width * unit, 1f / density) else pen.width * unit
        if (pen.open && !pen.straight && !curved[i] && switch.cut(points, first, end)) return switched(z, unit, width, fringe, tolerance)
        stroker.clear()
        when {
            pen.straight -> { stroker.point(points[first] * z - wl, points[first + 1] * z - wt); stroker.point(points[end - 2] * z - wl, points[end - 1] * z - wt) }
            curved[i] -> {
                stroker.point(points[first] * z - wl, points[first + 1] * z - wt)
                stroker.cubic(points[first + 2] * z - wl, points[first + 3] * z - wt, points[first + 4] * z - wl, points[first + 5] * z - wt, points[first + 6] * z - wl, points[first + 7] * z - wt, tolerance)
            }
            else -> stroker.corners(points, first, end, z, wl, wt, pen.corner, tolerance)
        }
        strokeWire(unit, width, fringe)
        if (pen.head <= 0f) return
        val length = max(pen.head * unit, pen.headFloor) / z
        if (links[i].reversed) head(first, first + 2, length, z, fringe) else head(end - 2, end - 4, length, z, fringe)
    }

    /** Strokes the traced run of a wire, with the gap and the glow around it. */
    private fun strokeWire(unit: Float, width: Float, fringe: Float) {
        if (pen.gap ushr 24 != 0) stroker.stroke(solid, width / 2 + WireGap * unit, fringe, pen.gap, 1f, round = false)
        if (pen.glow ushr 24 != 0) stroker.stroke(solid, (pen.width + pen.glowWidth) * unit / 2, fringe, pen.glow, pen.alpha * .35f, round = pen.round)
        val mesh = if (pen.on <= 0f) solid else if (pen.round) dash(pen.on + pen.width, max(pen.off - pen.width, 1f), pen.flowing) else dash(pen.on, pen.off, pen.flowing)
        main = mesh; mainFrom = mesh.indexCount
        stroker.stroke(mesh, width / 2, fringe, pen.rgb, pen.alpha, round = pen.round && mesh === solid, dashed = mesh !== solid)
    }

    /** Draws a wire that is cut by an open switch: both of its ends, their contacts, and the lifted lever. */
    private fun switched(z: Float, unit: Float, width: Float, fringe: Float, tolerance: Float) {
        traced(switch.near, z, tolerance)
        strokeWire(unit, width, fringe)
        val drawnFrom = mainFrom
        traced(switch.far, z, tolerance)
        strokeWire(unit, width, fringe)
        mainFrom = drawnFrom
        val x = switch.near.points[switch.near.size - 2] * z - wl
        val y = switch.near.points[switch.near.size - 1] * z - wt
        val reach = switch.gap * z
        val leverX = switch.alongX * LeverCos + switch.alongY * LeverSin
        val leverY = switch.alongY * LeverCos - switch.alongX * LeverSin
        stroker.clear()
        stroker.point(x, y)
        stroker.point(x + leverX * reach, y + leverY * reach)
        stroker.stroke(solid, width * LeverWidth / 2, fringe, pen.rgb, pen.alpha, round = true)
        contact(x, y, unit, fringe)
        contact(x + switch.alongX * reach, y + switch.alongY * reach, unit, fringe)
    }

    private fun traced(part: WireEnd, z: Float, tolerance: Float) {
        stroker.clear()
        stroker.corners(part.points, 0, part.size, z, wl, wt, pen.corner, tolerance)
    }

    private fun contact(x: Float, y: Float, unit: Float, fringe: Float) {
        val radius = max(ContactRadius * unit, fringe * 1.5f)
        stroker.roundRect(x - radius, y - radius, x + radius, y + radius, radius, fringe / 5)
        stroker.fill(solid, fringe, surfaceGraphArgb(pen.rgb, pen.alpha), radius * 2)
    }

    /** Draws an arrowhead at the point [tip], coming from the point [from]. Both are places in [points]. */
    private fun head(tip: Int, from: Int, length: Float, z: Float, fringe: Float) {
        val angle = atan2(points[tip + 1] - points[from + 1], points[tip] - points[from])
        val x = points[tip] - pen.headBack * cos(angle)
        val y = points[tip + 1] - pen.headBack * sin(angle)
        arrow(x, y, angle, length, z, fringe, pen.rgb, pen.alpha, pen.spread)
    }

    /** Whether the wires on screen include this one. A wire outside the drawn area is not kept up to date. */
    protected fun drawsLink(i: Int): Boolean = seen.getOrElse(i) { false }

    protected fun restyle(changed: (Int) -> Boolean) {
        for (i in links.indices) {
            if (!seen[i] || !changed(i)) continue
            dirty[if (dragged[i]) DRAGGED else WIRES] = true
            if (dirty[WIRES] && (draggedCount == 0 || dirty[DRAGGED])) return
        }
    }

    protected fun restyleIncremental(isLifted: (Int) -> Boolean, changed: (Int) -> Boolean) {
        var demoteCount = 0
        var promoteCount = 0
        var demote: IntArray? = null
        var promote: IntArray? = null
        for (i in links.indices) {
            if (!seen[i] || !changed(i)) continue
            if (dragged[i]) {
                dirty[DRAGGED] = true
                dirty[DRAGGED_LIT] = true
                continue
            }
            val nowLifted = isLifted(i)
            val wasLifted = lift[i]
            when {
                wasLifted && nowLifted -> dirty[LIT] = true
                wasLifted && !nowLifted -> {
                    val buf = demote ?: IntArray(16).also { demote = it }
                    val grown = if (demoteCount == buf.size) buf.copyOf(buf.size * 2).also { demote = it } else buf
                    grown[demoteCount++] = i
                }
                !wasLifted && nowLifted -> {
                    val buf = promote ?: IntArray(16).also { promote = it }
                    val grown = if (promoteCount == buf.size) buf.copyOf(buf.size * 2).also { promote = it } else buf
                    grown[promoteCount++] = i
                }
                else -> {
                    dirty[WIRES] = true
                    if (draggedCount == 0 || dirty[DRAGGED]) return
                }
            }
        }
        if ((demoteCount > 0 || promoteCount > 0) && !dirty[WIRES]) {
            val ok = reliftLinks(demote ?: IntArray(0), demoteCount, promote ?: IntArray(0), promoteCount)
            if (!ok) dirty[WIRES] = true
        }
    }

    protected fun clear(textured: Boolean) {
        solid.clear()
        if (textured) dashed.values.forEach { it.clear() }
    }

    protected fun dash(on: Float, off: Float, flowing: Boolean = false): SurfaceGraphMesh =
        (if (flowing) stream else dashed).getOrPut(SurfaceGraphDash(on, off)) { SurfaceGraphMesh(true) }

    protected fun commit(kind: Int, textured: Boolean) {
        solid.close()
        if (textured) { dashed.values.forEach { it.close() }; stream.values.forEach { it.close() } }
        commit(kind, solid.batchCount > 0 || textured && dashed.values.any { it.batchCount > 0 }) {
            if (solid.batchCount > 0) drawSurfaceGraphMesh(solid, null)
            if (textured) for ((dash, mesh) in dashed) if (mesh.batchCount > 0) drawSurfaceGraphMesh(mesh, shader(dash))
        }
    }

    protected fun commit(kind: Int, filled: Boolean, content: DrawScope.() -> Unit) {
        dirty[kind] = false; this.filled[kind] = filled
        if (!filled) return
        val layer = meshes[kind] ?: graphics.createGraphicsLayer().also { meshes[kind] = it }
        renderTrace.meshRecords++
        layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(wr - wl).toInt(), ceil(wb - wt).toInt()), content)
    }

    private fun shader(dash: SurfaceGraphDash): Shader {
        val scale = if (scaled) zoom else 1.0
        if (scale != shaderZoom || density != shaderDensity) {
            shaders.clear()
            flowShaders.clear()
            shaderZoom = scale
            shaderDensity = density
        }
        return shaders.getOrPut(dash) { dashShader(dash, 0f) }
    }

    private fun flowingShader(dash: SurfaceGraphDash, shift: Float): Shader {
        val scale = if (scaled) zoom else 1.0
        if (scale != shaderZoom || density != shaderDensity) {
            shaders.clear()
            flowShaders.clear()
            shaderZoom = scale
            shaderDensity = density
        }
        val z = if (scaled) zoom.toFloat() else 1f
        val half = .5f / density
        val on = max(dash.on * z, 3 * half)
        val period = on + max(dash.off * z, 3 * half)
        val wrapped = ((shift % period) + period) % period
        val bucket = ((wrapped / period) * FlowPhaseBuckets).toInt().coerceIn(0, FlowPhaseBuckets - 1)
        val table = flowShaders.getOrPut(dash) { arrayOfNulls(FlowPhaseBuckets) }
        return table[bucket] ?: dashShader(dash, bucket * period / FlowPhaseBuckets).also { table[bucket] = it }
    }

    private fun dashShader(dash: SurfaceGraphDash, shift: Float): Shader {
        val z = if (scaled) zoom.toFloat() else 1f
        val half = .5f / density
        val on = max(dash.on * z, 3 * half)
        val period = on + max(dash.off * z, 3 * half)
        return LinearGradientShader(
            Offset(shift, 0f),
            Offset(shift + period, 0f),
            DashColors,
            listOf(0f, half / period, (on - half) / period, (on + half) / period, (period - half) / period, 1f),
            TileMode.Repeated,
        )
    }

    private inline fun DrawScope.space(camera: Viewport, block: DrawScope.() -> Unit) {
        val s = (camera.zoom / zoom).toFloat()
        withTransform({ translate((camera.x + wl * s).toFloat(), (camera.y + wt * s).toFloat()); if (s != 1f) scale(s, s, Offset.Zero) }) { block() }
    }

    private fun DrawScope.mesh(kind: Int, camera: Viewport, alpha: Float = 1f) {
        val layer = meshes[kind]?.takeIf { filled[kind] } ?: return
        if (alpha == 1f) {
            space(camera) { replayLayer(layer, kind) }
        } else {
            layer.alpha = alpha
            try {
                space(camera) { replayLayer(layer, kind) }
            } finally {
                layer.alpha = 1f
            }
        }
    }

    private fun DrawScope.flow(camera: Viewport, shift: Float) {
        if (streams.none { meshes -> meshes.values.any { it.batchCount > 0 } }) return
        space(camera) { for (meshes in streams) for ((dash, mesh) in meshes) if (mesh.batchCount > 0) drawSurfaceGraphMesh(mesh, flowingShader(dash, shift)) }
    }

    protected inline fun DrawScope.world(camera: Viewport, block: DrawScope.() -> Unit) {
        val z = camera.zoom.toFloat()
        withTransform({ translate(camera.x.toFloat(), camera.y.toFloat()); scale(z, z, Offset.Zero) }) { block() }
    }

    protected fun inside(box: FloatArray, i: Int, l: Float, t: Float, r: Float, b: Float) = box[i * 4 + 2] >= l && box[i * 4] <= r && box[i * 4 + 3] >= t && box[i * 4 + 1] <= b

    protected fun DrawScope.paint(layout: TextLayoutResult, x: Float, y: Float) = translate(x, y) { layout.multiParagraph.paint(drawContext.canvas, layout.layoutInput.style.color) }

    protected inline fun GraphicsLayer.place(x: Double, y: Double, width: Double, height: Double, margin: Double = 0.0, crossinline draw: DrawScope.(Float, Float) -> Unit) {
        val ix = floor(x - margin); val iy = floor(y - margin)
        val ox = (x - ix).toFloat(); val oy = (y - iy).toFloat()
        topLeft = IntOffset(ix.toInt(), iy.toInt())
        record(unit, LayoutDirection.Ltr, IntSize(ceil(width + ox + margin).toInt() + 1, ceil(height + oy + margin).toInt() + 1)) { draw(ox, oy) }
    }

    protected fun tile(
        i: Int,
        slot: Int,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        margin: Double = 0.0,
        draw: DrawScope.(Float, Float) -> Unit,
    ): Boolean {
        val at = i * 2 + slot
        val next = graphics.createGraphicsLayer()
        var installed = false
        try {
            next.place(x, y, width, height, margin, draw)
            renderTrace.pictureRecords++
            val bytes = next.size.width.toLong() * next.size.height * 4L
            if (worldPictures && !pictureCache.put(at, bytes, frameTick, ::evictCachedLayer)) return false
            val previous = layers[at]
            layers[at] = next
            installed = true
            if (previous == null) live++ else graphics.releaseGraphicsLayer(previous)
            return true
        } finally {
            if (!installed) graphics.releaseGraphicsLayer(next)
        }
    }

    private fun evictCachedLayer(at: Int) {
        layers.getOrNull(at)?.let { layer ->
            graphics.releaseGraphicsLayer(layer)
            layers[at] = null
            live = (live - 1).coerceAtLeast(0)
            onLayerEvicted(at / 2, at % 2)
        }
    }

    private fun layer(
        i: Int,
        slot: Int,
        deadline: TimeSource.Monotonic.ValueTimeMark,
        urgent: Boolean,
    ): GraphicsLayer? {
        val at = i * 2 + slot
        renderTrace.pictureDemand++
        if (current(i, slot)) return layers[at]
        if (!worldPictures) {
            if (!deadline.hasPassedNow() || urgent) record(i, slot, if (urgent) null else deadline)
            return layers[at].takeIf { current(i, slot) }
        }
        if (!pictureCache.canAdmit(at, pictureBytes(i), frameTick)) {
            renderTrace.bypassedAdmissions++
            return null
        }
        if (worldRecordedThisFrame >= MaxPicturesPerFrame ||
            worldRecordedThisFrame > 0 && worldRecordDeadline.hasPassedNow()
        ) {
            defer(RepaintReason.DeferredPicture)
            return layers[at]
        }
        worldRecordedThisFrame++
        record(i, slot, null)
        return layers[at]
    }

    protected fun remap(previous: IntArray) {
        val next = arrayOfNulls<GraphicsLayer>(previous.size * 2)
        val kept = BooleanArray(layers.size / 2)
        previous.forEachIndexed { i, j -> if (j >= 0) { next[i * 2] = layers[j * 2]; next[i * 2 + 1] = layers[j * 2 + 1]; kept[j] = true } }
        for (j in kept.indices) if (!kept[j]) { layers[j * 2]?.let(retired::add); layers[j * 2 + 1]?.let(retired::add) }
        layers = next
        pictureCache.remap(previous)
    }

    protected fun arrow(x: Float, y: Float, angle: Float, length: Float, z: Float, fringe: Float, rgb: Int, alpha: Float, half: Float = (PI / 7).toFloat()) {
        arrowX[0] = x * z - wl; arrowY[0] = y * z - wt
        arrowX[1] = (x - length * cos(angle - half)) * z - wl; arrowY[1] = (y - length * sin(angle - half)) * z - wt
        arrowX[2] = (x - length * cos(angle + half)) * z - wl; arrowY[2] = (y - length * sin(angle + half)) * z - wt
        stroker.triangle(solid, arrowX, arrowY, fringe, rgb, alpha)
    }

    protected fun DrawScope.prime(layer: GraphicsLayer, scale: Float, offset: Float = 0f) =
        withTransform({ scale(scale, scale, Offset.Zero); translate(offset - layer.topLeft.x, offset - layer.topLeft.y) }) { drawLayer(layer) }

    protected fun DrawScope.sample() = drawSurfaceGraphMesh(sample, shader(SurfaceGraphDash(6f, 4f)))

    protected inline fun bannerLayer(i: Int, key: Any, record: (GraphicsLayer) -> Unit): GraphicsLayer {
        banners[i]?.let { if (bannerKeys[i] == key) return it }
        val layer = banners[i] ?: graphics.createGraphicsLayer().also { banners[i] = it }
        record(layer); bannerKeys[i] = key
        return layer
    }

    protected fun headerLayer(i: Int, ahead: Boolean = false, deadline: TimeSource.Monotonic.ValueTimeMark? = null): GraphicsLayer? {
        if (level != 2 && !ahead) return null
        val key = headerKey(i) ?: return null
        val layer = headers[i]
        if (layer != null && headerKeys[i] == key) return layer
        if (headersRecorded > 0 && deadline?.hasPassedNow() == true) {
            defer(RepaintReason.DeferredLabel)
            return layer
        }
        headersRecorded++
        val frame = frames[i]
        val next = layer ?: graphics.createGraphicsLayer().also { headers[i] = it }
        next.place(frame.x, frame.y, frame.width, BlueprintEngine.FrameTop) { x, y -> header(i, key, x, y) }
        headerKeys[i] = key
        return next
    }

    private fun DrawScope.paint(camera: Viewport, deadline: TimeSource.Monotonic.ValueTimeMark) {
        background(camera)
        mesh(GRID, camera); mesh(UNDER, camera)
        val dimHoverWires = !anyDim && hoverFocus && hovered >= 0
        if (parts.isNotEmpty()) resting(camera, if (dimHoverWires) HoverFadeAlpha else 1f)
        mesh(DRAGGED, camera, if (dimHoverWires) HoverFadeAlpha else 1f)
        mesh(LIT, camera); mesh(DRAGGED_LIT, camera)
        mesh(HOVER, camera)
        flow(camera, shift / density * zoom.toFloat())
        val l = (-camera.x / camera.zoom).toFloat(); val t = (-camera.y / camera.zoom).toFloat()
        val r = ((viewport.width - camera.x) / camera.zoom).toFloat(); val b = ((viewport.height - camera.y) / camera.zoom).toFloat()
        if (level == 2 && !fixedFrameLabels) world(camera) {
            val (hits, count) = frameGrid.collectRectSorted(l, t, r, b, frameBox, visibleFrameHits)
            visibleFrameHits = hits
            for (k in 0 until count) {
                val i = hits[k]
                if (frameBox[i * 4 + 1] + BlueprintEngine.FrameTop < t) continue
                headerLayer(i, false, deadline)?.let { replayLayer(it, REPLAY_HEADERS) }
            }
        }
        if (sizeOnly) {
            mesh(CARDS, camera, if (quietsCards()) QuietCards else 1f)
            mesh(FOCUS, camera)
            val print = cardTitles(camera)
            if (print > 0f) world(camera) { drawPrint(print, deadline) }
        } else {
            mesh(CARDS, camera)
            if (level > 0) world(camera) { drawCards(level - 1, l, t, r, b, deadline) }
        }
        mesh(OVER, camera)
        if (pulses.isNotEmpty()) world(camera) { drawPulses() }
        bannering = fixedFrameLabels || level < 2 || camera.zoom < headerZoom
        if (bannering) drawBanners(camera)
        if (labels.isNotEmpty()) drawLabels(camera, l, t, r, b)
        if (bannering) drawTallies(camera) else { talliesDrawn = 0; headersInView(l, t, r, b) }
        cardLabels(camera)
        overlay(camera)
        ends.clear()
        if ((leading || hoverLeads.isNotEmpty()) && labelEnds(this, camera, deadline, ends)) defer(RepaintReason.DeferredLabel)
    }

    /** The wires at rest, at a [share] of their strength. Under a ceiling they fade together, as one picture. */
    private fun DrawScope.resting(camera: Viewport, share: Float) {
        if (ceiling >= 1f) return space(camera) { parts.forEach { resting(it.layer, share) } }
        ceilingPaint.alpha = ceiling * share
        drawContext.canvas.saveLayer(Rect(Offset.Zero, viewport), ceilingPaint)
        try {
            space(camera) { parts.forEach { resting(it.layer, 1f) } }
        } finally {
            drawContext.canvas.restore()
        }
    }

    private fun DrawScope.resting(layer: GraphicsLayer, share: Float) {
        if (share == 1f) return replayLayer(layer, WIRES)
        layer.alpha = share
        try {
            replayLayer(layer, WIRES)
        } finally {
            layer.alpha = 1f
        }
    }

    /** The smaller print of each card, recorded once and faded as a whole. A card still waiting for its turn is skipped. */
    private fun DrawScope.drawPrint(share: Float, deadline: TimeSource.Monotonic.ValueTimeMark) {
        val z = camera?.zoom?.toFloat() ?: return
        val left = -(camera?.x ?: 0.0).toFloat() / z
        val top = -(camera?.y ?: 0.0).toFloat() / z
        val (hits, count) = cardGrid.collectRectSorted(left, top, left + viewport.width / z, top + viewport.height / z, cardBox, visibleCardHits)
        visibleCardHits = hits
        for (k in 0 until count) {
            val i = hits[k]
            if (!shown(i) || !prints(i)) continue
            pictureCache.touch(i * 2 + 1, frameTick)
            val layer = layer(i, 1, deadline, false) ?: continue
            layer.alpha = share * if (isCardDimmed(i)) quietPrint else 1f
            replayLayer(layer, REPLAY_DETAILS)
        }
    }

    internal fun inset(left: Float, top: Float, right: Float, bottom: Float) { inset[0] = left; inset[1] = top; inset[2] = right; inset[3] = bottom }

    internal fun aim(view: Viewport?, level: Int, idle: (((Long) -> Boolean) -> Unit)?) {
        if (worldPictures) return
        aim = view
        aimSlot = level - 1
        idling = idling && view != null
        if (view == null || idling || idle == null) return
        idling = true
        idle { nanos -> (aim?.let { val deadline = TimeSource.Monotonic.markNow() + nanos.nanoseconds; aimSlot >= 0 && fill(it, deadline) || leading && labelEnds(null, it, deadline, aimed.apply { clear() }) } ?: false).also { idling = it } }
    }

    private fun fill(aim: Viewport, deadline: TimeSource.Monotonic.ValueTimeMark): Boolean {
        val z = aim.zoom
        for (pass in 0..2) {
            val e = if (pass == 2) 0f else 1f
            val l = ((inset[0] * e - aim.x) / z).toFloat(); val t = ((inset[1] * e - aim.y) / z).toFloat()
            val r = ((viewport.width - inset[2] * e - aim.x) / z).toFloat(); val b = ((viewport.height - inset[3] * e - aim.y) / z).toFloat()
            for (i in 0 until cardBox.size / 4) {
                if (pass == 0 && halo[i] ushr 24 == 0 || !shown(i) || !inside(cardBox, i, l, t, r, b) || current(i, aimSlot)) continue
                if ((deadline - minOf(cost, 4.milliseconds)).hasPassedNow()) return true
                val started = TimeSource.Monotonic.markNow()
                record(i, aimSlot, null)
                cost = (cost * 3 + started.elapsedNow()) / 4
            }
        }
        return false
    }

    fun endAt(x: Float, y: Float): String? {
        val camera = camera ?: return null
        val sx = (camera.x + x * camera.zoom).toFloat(); val sy = (camera.y + y * camera.zoom).toFloat()
        return ends.lastOrNull { sx >= it[2] && sx <= it[4] && sy >= it[3] && sy <= it[5] }?.let { end(it[0].toInt(), it[1] > 0f) }
    }

    private fun labelEnds(scope: DrawScope?, camera: Viewport, deadline: TimeSource.Monotonic.ValueTimeMark, into: ArrayList<FloatArray>): Boolean {
        if (level == 0) return false
        val z = camera.zoom.toFloat(); val ox = camera.x.toFloat(); val oy = camera.y.toFloat()
        val l = inset[0] + 12f; val t = inset[1] + 12f; val r = viewport.width - inset[2] - 12f; val b = viewport.height - inset[3] - 12f
        if (r - l < 160f || b - t < 120f) return false
        val mx = (l + r) / 2; val my = (t + b) / 2
        var candidates = 0
        var made = false; var late = false
        for (i in links.indices) {
            if (into.size >= 4) break
            if (!namesFarEnd(i) || start[i + 1] - start[i] < 4) continue
            val p = start[wireParts.head(i)]; val q = start[wireParts.tail(i) + 1] - 2
            val ax = ox + points[p] * z; val ay = oy + points[p + 1] * z; val bx = ox + points[q] * z; val by = oy + points[q + 1] * z
            val to = ax in l..r && ay in t..b
            if (to == (bx in l..r && by in t..b)) continue
            val color = Color(labelInk(i))
            val title = endTitle(i, to) ?: continue
            // Bound colliding candidates too, so all potentially drawable labels fit the chip cache.
            if (++candidates > 128) break
            if (made && deadline.hasPassedNow() && title to color !in chips) { late = true; continue }
            made = made || title to color !in chips
            val layer = cached(chips, title, color, ::chip) ?: continue
            val dx = (if (to) bx else ax) - mx; val dy = (if (to) by else ay) - my
            val k = min(if (dx == 0f) Float.MAX_VALUE else ((if (dx > 0) r else l) - mx) / dx, if (dy == 0f) Float.MAX_VALUE else ((if (dy > 0) b else t) - my) / dy)
            val w = layer.size.width.toFloat(); val h = layer.size.height.toFloat()
            val baseX = (mx + dx * k - w / 2).coerceIn(l, max(l, r - w))
            val baseY = (my + dy * k - h / 2).coerceIn(t, max(t, b - h))
            fun spotClear(cx: Float, cy: Float): Boolean {
                if (into.any { cx < it[4] + 4 && cx + w + 4 > it[2] && cy < it[5] + 4 && cy + h + 4 > it[3] }) return false
                val box = Rect(cx - 2f, cy - 2f, cx + w + 2f, cy + h + 2f)
                if (labelExclusions.any { it.overlaps(box) }) return false
                if (covered(box.left, box.top, box.right, box.bottom)) return false
                if (hitsVisibleCard(box.left, box.top, box.right, box.bottom, camera)) return false
                if (hitsFrameHeaderBand(box.left, box.top, box.right, box.bottom, camera)) return false
                return true
            }
            var x = baseX; var y = baseY
            var placedSpot = spotClear(x, y)
            if (!placedSpot) {
                val onVertical = abs(baseX - l) <= 2f || abs(baseX - max(l, r - w)) <= 2f
                val step = (if (onVertical) h else w) + 6f
                val shifts = floatArrayOf(step, -step, step * 2f, -step * 2f, step * 3f, -step * 3f)
                for (delta in shifts) {
                    val cx = if (onVertical) baseX else (baseX + delta).coerceIn(l, max(l, r - w))
                    val cy = if (onVertical) (baseY + delta).coerceIn(t, max(t, b - h)) else baseY
                    if (spotClear(cx, cy)) {
                        x = cx; y = cy; placedSpot = true; break
                    }
                }
            }
            if (!placedSpot) continue
            into += floatArrayOf(i.toFloat(), if (to) 1f else 0f, x, y, x + w, y + h)
            scope?.run {
                val n = sqrt(dx * dx + dy * dy); val ux = dx / n; val uy = dy / n
                val e = min(w / 2 / max(abs(ux), 1e-3f), h / 2 / max(abs(uy), 1e-3f)); val ex = x + w / 2 + ux * e; val ey = y + h / 2 + uy * e
                drawPath(tail.apply { reset(); moveTo(ex + ux * 7f, ey + uy * 7f); lineTo(ex - uy * 5f - ux * 2f, ey + ux * 5f - uy * 2f); lineTo(ex + uy * 5f - ux * 2f, ey - ux * 5f - uy * 2f); close() }, chipFill(color))
                translate(x, y) { replayLayer(layer, REPLAY_END_LABELS) }
            }
        }
        return late
    }

    /** Whether this piece names the far end of a wire in focus. A split wire is named once, by its first lit piece. */
    private fun namesFarEnd(i: Int): Boolean {
        if (!leads[i] && i !in hoverLeads || wireParts.shared(i)) return false
        val head = wireParts.head(i)
        return head == i || !leads[head] && head !in hoverLeads
    }

    private fun cached(cache: HashMap<Pair<String, Color>, GraphicsLayer>, label: String, color: Color, make: (String, Color) -> GraphicsLayer?) = cache[label to color] ?: make(label, color)?.also {
        if (cache.size >= 256) cache.remove(cache.keys.first())?.let(graphics::releaseGraphicsLayer)
        cache[label to color] = it
    }

    private fun bannerState() {
        if (bannerOrderOf === frames) return
        val slot = HashMap<String, Int>(frames.size * 2).also { map -> frames.forEachIndexed { i, frame -> map[frame.key] = i } }
        val depth = IntArray(frames.size) { i -> generateSequence(frames[i].parent?.let(slot::get)) { frames[it].parent?.let(slot::get) }.take(frames.size).count() }
        bannerOrder = frames.indices.sortedWith(compareBy({ depth[it] }, { frames[it].width * frames[it].height })).toIntArray()
        bannerShown = BooleanArray(frames.size)
        bannerDrawn = FloatArray(frames.size * 4)
        drawnBannerIndices = IntArray(frames.size)
        drawnBannerCount = 0
        bannerOrderOf = frames
        bannered = banneredFrames(frames); bannerAt = FloatArray(frames.size * 2)
        banneredByX = frames.indices.filter { bannered[it] }.sortedBy { frames[it].x }.toIntArray()
        banneredPos = IntArray(frames.size) { -1 }.also { pos ->
            banneredByX.forEachIndexed { idx, frameIndex -> pos[frameIndex] = idx }
        }
        maxBanneredWidth = banneredByX.maxOfOrNull { frames[it].width } ?: 0.0
        roomCacheFrames = null
    }

    private fun headersInView(l: Float, t: Float, r: Float, b: Float) {
        bannerState()
        var groups = 0
        frameGrid.queryRect(l, t, r, b, frameBox) { i ->
            if (bannered[i] && frames[i].label.isNotBlank()) groups++
        }
        groupsInView = groups; namedInView = groups; unnamedInView.clear()
    }

    fun prepareFrameLabels(camera: Viewport, view: Size): List<Rect?> {
        val revision = frameLabelRevision.intValue
        if (preparedRevision == revision &&
            preparedCamera == camera &&
            preparedView == view &&
            preparedInsets[0] == inset[0] &&
            preparedInsets[1] == inset[1] &&
            preparedInsets[2] == inset[2] &&
            preparedInsets[3] == inset[3] &&
            preparedExclusions == labelExclusions
        ) {
            return placedFrameLabels
        }
        val z = camera.zoom.toFloat()
        bannerState()
        if (clearDirty) {
            clear = ClearFrameSweep.computeClearRootFrames(frames, frameBox, cardBox)
            clearDirty = false
        }
        var drawn = 0
        var groups = 0
        unnamedInView.clear()
        val cardHits = ArrayList<Int>()
        val docked = !fixedFrameLabels && docks(view)
        for (i in bannerOrder) {
            bannerShown[i] = false
            val frame = frames[i]
            if (!bannered[i]) continue
            val x = (camera.x + frame.x * camera.zoom).toFloat(); val y = (camera.y + frame.y * camera.zoom).toFloat()
            val width = (frame.width * camera.zoom).toFloat(); val height = (frame.height * camera.zoom).toFloat()
            if (x >= view.width || y - max(Above * z, BannerHeight) >= view.height || x + width <= 0f || y + height <= 0f) continue
            val pinTop = inset[1] + BannerPin; val pinLeft = inset[0] + BannerPin
            val rightward = max(width, room(i, z) * z - BannerGap)
            val leftward = if (fixedFrameLabels) width + min(roomLeft(i, z) * z - BannerGap, x - pinLeft) else 0f
            val layer = (
                if (docked) dockedBanner(i, width, rightward, camera.zoom, pinned = y + dockInset(i, z) < pinTop)
                else banner(i, width, max(rightward, leftward), camera.zoom, !fixedFrameLabels && height < TallBanner)
                ) ?: continue
            val tall = layer.size.height.toFloat()
            if (fixedFrameLabels && frame.parent != null && height < MinNestedBannerHeightRatio * tall) continue
            val lifted = y + if (docked) dockInset(i, z) else bannerLift(tall, z, clear[i])
            val top = if (lifted >= pinTop || y >= pinTop) lifted else min(pinTop, y + height - tall)
            val left = when {
                layer.size.width > rightward + .5f && layer.size.width <= leftward + .5f -> x + width - layer.size.width
                x >= pinLeft -> if (docked) x + dockInset(i, z) else x
                docked -> min(pinLeft, max(x, x + width - layer.size.width))
                else -> min(pinLeft, x + width - layer.size.width)
            }
            val right = left + layer.size.width
            if (y + height - top < tall * .75f) continue
            groups++
            val wide = right - left
            fun exclusionBottom(l: Float, t: Float): Float? {
                var pushed: Float? = null
                for (ex in labelExclusions) {
                    if (l < ex.right + 4f && l + wide > ex.left - 4f && t < ex.bottom + 4f && t + tall > ex.top - 4f) {
                        pushed = max(pushed ?: 0f, ex.bottom + 6f)
                    }
                }
                return pushed
            }
            fun blocker(l: Float, t: Float): Int {
                for (k in 0 until drawn) {
                    if (l < bannerDrawn[k * 4 + 2] + 4f && l + wide + 4f > bannerDrawn[k * 4] && t < bannerDrawn[k * 4 + 3] + 2f && t + tall + 2f > bannerDrawn[k * 4 + 1]) return k
                }
                if (exclusionBottom(l, t) != null) return Int.MAX_VALUE - 1
                return -1
            }
            var bx = left; var by = top
            exclusionBottom(bx, by)?.let { clearY ->
                if (clearY + tall <= view.height) by = clearY
            }
            var blocked = blocker(bx, by)
            if (blocked in 0 until drawn && max(y, pinTop) != by && max(y, pinTop) + tall <= y + height) { by = max(y, pinTop); blocked = blocker(bx, by) }
            if (blocked in 0 until drawn && bannerDrawn[blocked * 4 + 2] + BannerGap + wide <= x + width) { bx = bannerDrawn[blocked * 4 + 2] + BannerGap; blocked = blocker(bx, by) }
            if (blocked in 0 until drawn && bannerDrawn[blocked * 4 + 3] + BannerGap + tall <= min(y + height, top + tall * MaxBannerDownNudgeFactor)) { by = bannerDrawn[blocked * 4 + 3] + BannerGap; bx = left; blocked = blocker(bx, by) }
            if (blocked in 0 until drawn && y - tall - 2f >= pinTop) { by = y - tall - 2f; bx = left; blocked = blocker(bx, by) }
            if (blocked in 0 until drawn && bannerDrawn[blocked * 4 + 2] + BannerGap <= x + width && bannerDrawn[blocked * 4 + 2] + BannerGap + wide <= view.width) { bx = bannerDrawn[blocked * 4 + 2] + BannerGap; blocked = blocker(bx, by) }
            if (blocked >= 0) {
                exclusionBottom(bx, by)?.let { clearY ->
                    if (clearY + tall <= view.height) {
                        by = clearY
                        blocked = blocker(bx, by)
                    }
                }
            }
            fun queryCardsAt(screenLeft: Float, screenTop: Float): Boolean {
                cardHits.clear()
                if (z <= 0f) return false
                val qLeft = ((screenLeft - camera.x) / camera.zoom).toFloat()
                val qTop = ((screenTop - camera.y) / camera.zoom).toFloat()
                val qRight = ((screenLeft + wide - camera.x) / camera.zoom).toFloat()
                val qBottom = ((screenTop + tall - camera.y) / camera.zoom).toFloat()
                cardGrid.queryRect(qLeft, qTop, qRight, qBottom, cardBox) { k ->
                    if (shown(k) &&
                        screenLeft < camera.x + cardBox[k * 4 + 2] * camera.zoom &&
                        screenLeft + wide > camera.x + cardBox[k * 4] * camera.zoom &&
                        screenTop < camera.y + cardBox[k * 4 + 3] * camera.zoom &&
                        screenTop + tall > camera.y + cardBox[k * 4 + 1] * camera.zoom
                    ) {
                        cardHits += k
                    }
                }
                return cardHits.isNotEmpty()
            }
            val minTop = pinTop
            if (!docked && (fixedFrameLabels || level > 0 && !sizeOnly) && blocked < 0 && queryCardsAt(bx, by)) {
                val wanted = by
                var placed = false
                var steps = 0
                while (cardHits.isNotEmpty() && steps++ < MaxBannerAvoidSteps) {
                    by = cardHits.minOf { (camera.y + cardBox[it * 4 + 1] * camera.zoom).toFloat() } - tall - 2f
                    if (by < minTop) break
                    if (by + tall <= view.height && !queryCardsAt(bx, by) && blocker(bx, by) < 0) {
                        placed = true
                        break
                    }
                }
                if (!placed) {
                    by = wanted
                    val maxDown = min(view.height - tall, min(y + height - tall, wanted + tall * MaxBannerDownNudgeFactor))
                    steps = 0
                    if (queryCardsAt(bx, by)) {
                        while (cardHits.isNotEmpty() && steps++ < MaxBannerAvoidSteps) {
                            by = cardHits.maxOf { (camera.y + cardBox[it * 4 + 3] * camera.zoom).toFloat() } + 2f
                            if (by > maxDown) break
                            if (by >= minTop && !queryCardsAt(bx, by) && blocker(bx, by) < 0) {
                                placed = true
                                break
                            }
                        }
                    }
                }
                if (!placed) {
                    val altLeft = (x + width - wide).coerceIn(pinLeft, max(pinLeft, view.width - wide))
                    val midLeft = (x + (width - wide) * 0.5f).coerceIn(pinLeft, max(pinLeft, view.width - wide))
                    val yChoices = floatArrayOf(wanted, y - tall - 2f, y - tall * 0.5f, y)
                    val xChoices = floatArrayOf(left, midLeft, altLeft)
                    outer@ for (cy in yChoices) {
                        if (cy < minTop || cy + tall > view.height) continue
                        for (cx in xChoices) {
                            if (cx < x || cx + wide > max(x + width, left + wide)) continue
                            if (!queryCardsAt(cx, cy) && blocker(cx, cy) < 0) {
                                bx = cx
                                by = cy
                                placed = true
                                break@outer
                            }
                        }
                    }
                }
                if (!placed && level <= 1) {
                    val maxY = max(minTop, view.height - tall)
                    val edgeCandidates = floatArrayOf(
                        (y - tall - 2f).coerceIn(minTop, maxY),
                        (y - tall * 0.5f).coerceIn(minTop, maxY),
                        y.coerceIn(minTop, maxY),
                    )
                    val altLeft = (x + width - wide).coerceIn(pinLeft, max(pinLeft, view.width - wide))
                    val xChoices = floatArrayOf(left, altLeft)
                    edge@ for (cy in edgeCandidates) {
                        if (cy + tall > view.height) continue
                        for (cx in xChoices) {
                            if (blocker(cx, cy) < 0) {
                                bx = cx
                                by = cy
                                placed = true
                                break@edge
                            }
                        }
                    }
                }
                blocked = if (placed) -1 else Int.MAX_VALUE
            }
            if (blocked >= 0) { unnamedInView += frame.label; continue }
            bannerDrawn[drawn * 4] = bx
            bannerDrawn[drawn * 4 + 1] = by
            bannerDrawn[drawn * 4 + 2] = bx + wide
            bannerDrawn[drawn * 4 + 3] = by + tall
            drawnBannerIndices[drawn] = i
            drawn++
            bannerShown[i] = true
            bannerAt[i * 2] = bx - x
            bannerAt[i * 2 + 1] = by - y
        }
        groupsInView = groups
        namedInView = drawn
        drawnBannerCount = drawn
        val bounds = frames.indices.map { i ->
            if (!bannerShown[i]) null else banners[i]?.let { layer ->
                val x = (camera.x + frames[i].x * camera.zoom).toFloat() + bannerAt[i * 2]
                val y = (camera.y + frames[i].y * camera.zoom).toFloat() + bannerAt[i * 2 + 1]
                Rect(x, y, x + layer.size.width, y + layer.size.height)
            }
        }
        preparedRevision = revision
        preparedCamera = camera
        preparedView = view
        inset.copyInto(preparedInsets)
        preparedExclusions = labelExclusions.toList()
        placedFrameLabels = bounds
        return bounds
    }

    protected var placedFrameLabels: List<Rect?> = emptyList()
        private set

    private fun DrawScope.drawBanners(camera: Viewport) {
        prepareFrameLabels(camera, viewport).forEachIndexed { i, bounds ->
            if (bounds != null) banners[i]?.let { layer ->
                clipRect(floor(bounds.left), floor(bounds.top), ceil(bounds.right), ceil(bounds.bottom)) {
                    translate(bounds.left, bounds.top) { replayLayer(layer, REPLAY_BANNERS) }
                }
            }
        }
    }

    private fun ensureRoomCache(z: Float) {
        if (roomCacheFrames === frames && roomCacheZoom == z && roomRightCache.size == frames.size) return
        roomCacheFrames = frames
        roomCacheZoom = z
        if (roomRightCache.size != frames.size) {
            roomRightCache = FloatArray(frames.size) { -1f }
            roomLeftCache = FloatArray(frames.size) { -1f }
        } else {
            roomRightCache.fill(-1f)
            roomLeftCache.fill(-1f)
        }
    }

    private fun room(i: Int, z: Float): Float {
        ensureRoomCache(z)
        val cached = roomRightCache[i]
        if (cached >= 0f) return cached
        val frame = frames[i]
        val bandStart = frame.y - Above
        val bandEnd = frame.y + max(BlueprintEngine.FrameTop, (BannerHeight / z).toDouble())
        var best = Float.MAX_VALUE
        val startPos = banneredPos.getOrElse(i) { -1 }
        if (startPos >= 0) {
            for (p in startPos + 1 until banneredByX.size) {
                val k = banneredByX[p]
                val other = frames[k]
                if (other.x <= frame.x) continue
                if (other.y - Above < bandEnd && other.y + other.height > bandStart) {
                    best = (other.x - frame.x).toFloat()
                    break
                }
            }
        }
        roomRightCache[i] = best
        return best
    }

    private fun roomLeft(i: Int, z: Float): Float {
        ensureRoomCache(z)
        val cached = roomLeftCache[i]
        if (cached >= 0f) return cached
        val frame = frames[i]
        val bandStart = frame.y - Above
        val bandEnd = frame.y + max(BlueprintEngine.FrameTop, (BannerHeight / z).toDouble())
        var best = Float.MAX_VALUE
        val startPos = banneredPos.getOrElse(i) { -1 }
        if (startPos > 0) {
            for (p in startPos - 1 downTo 0) {
                val k = banneredByX[p]
                val other = frames[k]
                if (other.x >= frame.x) continue
                if (best != Float.MAX_VALUE && (frame.x - other.x - maxBanneredWidth).toFloat() >= best) break
                if (other.y - Above < bandEnd && other.y + other.height > bandStart) {
                    val edge = if (other.x + other.width <= frame.x) other.x + other.width else other.x
                    val dist = (frame.x - edge).toFloat()
                    if (dist < best) best = dist
                }
            }
        }
        roomLeftCache[i] = best
        return best
    }

    private fun banneredFrames(frames: List<Frame>): BooleanArray {
        val slot = HashMap<String, Int>(frames.size * 2).also { map -> frames.forEachIndexed { i, frame -> map[frame.key] = i } }
        return BooleanArray(frames.size) { i ->
            if (fixedFrameLabels) {
                if (frames[i].label.isBlank()) return@BooleanArray false
                var depth = 0
                var cursor = frames[i].parent?.let(slot::get)
                var guard = 0
                while (cursor != null && guard++ < frames.size) {
                    depth++
                    cursor = frames[cursor].parent?.let(slot::get)
                }
                return@BooleanArray depth <= 1
            }
            var above = frames[i].parent?.let(slot::get)
            var steps = 0
            while (above != null && frames[above].nodes.isEmpty() && steps++ < frames.size) above = frames[above].parent?.let(slot::get)
            above == null && frames[i].nodes.isNotEmpty()
        }
    }

    private fun corridorState() {
        if (corridorsOf === links && corridorFramesOf === frames) return
        corridorsOf = links
        corridorFramesOf = frames
        bannerState()
        val plan = SurfaceGraphCorridors.plan(frames, links, bannered)
        corridorRide = plan.ride
        corridorCount = plan.counts
        corridorAt = FloatArray(plan.size * 6)
        tallyDrawn = FloatArray(plan.size * 4)
        for (n in 0 until plan.size) {
            val hub = plan.hub(n).takeIf { it >= 0 }?.let(frames::get)
            corridorCurve(n, frames[plan.from(n)], frames[plan.to(n)], hub)
        }
    }

    private fun corridorCurve(n: Int, a: Frame, b: Frame, hub: Frame?) {
        val ax = (a.x + a.width / 2).toFloat()
        val ay = (a.y + a.height / 2).toFloat()
        val dx = (b.x + b.width / 2).toFloat() - ax
        val dy = (b.y + b.height / 2).toFloat() - ay
        fun reach(frame: Frame): Float {
            val across = if (dx == 0f) 1f else (frame.width / 2).toFloat() / abs(dx)
            val down = if (dy == 0f) 1f else (frame.height / 2).toFloat() / abs(dy)
            return min(min(across, down), .5f)
        }
        val from = reach(a)
        val to = 1f - reach(b)
        val sx = ax + dx * from
        val sy = ay + dy * from
        val ex = ax + dx * to
        val ey = ay + dy * to
        val mx = (sx + ex) / 2
        val my = (sy + ey) / 2
        val hx = hub?.let { (it.x + it.width / 2).toFloat() - mx } ?: 0f
        val hy = hub?.let { (it.y + it.height / 2).toFloat() - my } ?: 0f
        val bends = hub != null && hx * hx + hy * hy > 1f
        val p = n * 6
        corridorAt[p] = sx
        corridorAt[p + 1] = sy
        corridorAt[p + 2] = if (bends) mx + hx * CorridorHubPull else mx - (ey - sy) * CorridorBow
        corridorAt[p + 3] = if (bends) my + hy * CorridorHubPull else my + (ex - sx) * CorridorBow
        corridorAt[p + 4] = ex
        corridorAt[p + 5] = ey
    }

    private fun corridors(z: Float, fringe: Float, tolerance: Float, l: Float, t: Float, r: Float, b: Float) {
        val alpha = CorridorAlpha * corridorFade * if (corridorQuiet) CorridorQuiet else 1f
        for (n in corridorCount.indices) {
            val p = n * 6
            val x0 = min(corridorAt[p], min(corridorAt[p + 2], corridorAt[p + 4])); val x1 = max(corridorAt[p], max(corridorAt[p + 2], corridorAt[p + 4]))
            val y0 = min(corridorAt[p + 1], min(corridorAt[p + 3], corridorAt[p + 5])); val y1 = max(corridorAt[p + 1], max(corridorAt[p + 3], corridorAt[p + 5]))
            if (x1 < l || x0 > r || y1 < t || y0 > b) continue
            stroker.clear(); stroker.point(corridorAt[p] * z - wl, corridorAt[p + 1] * z - wt)
            stroker.quad(corridorAt[p + 2] * z - wl, corridorAt[p + 3] * z - wt, corridorAt[p + 4] * z - wl, corridorAt[p + 5] * z - wt, tolerance)
            stroker.stroke(solid, min(.6f + log2(corridorCount[n] + 1f) * .45f, 3.2f), fringe, corridorRgb, alpha, round = true)
        }
    }

    private fun DrawScope.drawTallies(camera: Viewport) {
        talliesDrawn = 0
        if (corridorFade < .5f || corridorCount.isEmpty() || corridorQuiet) return
        val color = Color(corridorRgb or 0xFF000000.toInt())
        val left = inset[0] + BannerPin; val top = inset[1] + BannerPin
        val right = viewport.width - inset[2] - BannerPin; val bottom = viewport.height - inset[3] - BannerPin
        for (n in corridorCount.indices) {
            if (corridorCount[n] < 2) continue
            val p = n * 6
            val layer = cached(pills, "×${corridorCount[n]}", color, ::pill) ?: return
            val w = layer.size.width.toFloat(); val h = layer.size.height.toFloat()
            for (at in TallySpots) {
                val u = 1f - at
                val wx = u * u * corridorAt[p] + 2f * u * at * corridorAt[p + 2] + at * at * corridorAt[p + 4]
                val wy = u * u * corridorAt[p + 1] + 2f * u * at * corridorAt[p + 3] + at * at * corridorAt[p + 5]
                val x = (camera.x + wx * camera.zoom).toFloat() - w / 2; val y = (camera.y + wy * camera.zoom).toFloat() - h / 2
                if (x < left || y < top || x + w > right || y + h > bottom ||
                    labelExclusions.any { it.overlaps(Rect(x - TallyGap, y - TallyGap, x + w + TallyGap, y + h + TallyGap)) } ||
                    covered(x - TallyGap, y - TallyGap, x + w + TallyGap, y + h + TallyGap) ||
                    hitsVisibleCard(x - TallyGap, y - TallyGap, x + w + TallyGap, y + h + TallyGap, camera)
                ) continue
                tallyDrawn[talliesDrawn * 4] = x; tallyDrawn[talliesDrawn * 4 + 1] = y; tallyDrawn[talliesDrawn * 4 + 2] = x + w; tallyDrawn[talliesDrawn * 4 + 3] = y + h
                talliesDrawn++
                translate(x, y) { replayLayer(layer, REPLAY_MAP_LABELS) }
                break
            }
        }
    }

    private fun DrawScope.drawCards(slot: Int, l: Float, t: Float, r: Float, b: Float, deadline: TimeSource.Monotonic.ValueTimeMark) {
        val (hits, count) = cardGrid.collectRectSorted(l, t, r, b, cardBox, visibleCardHits)
        visibleCardHits = hits
        if (worldPictures) {
            for (k in 0 until count) {
                val i = hits[k]
                if (shown(i)) pictureCache.touch(i * 2 + slot, frameTick)
            }
        }
        val useHoverDim = !anyDim && hoverFocus && hovered >= 0
        val effectiveDim = anyDim || useHoverDim
        val activeDimPaint = if (anyDim) dimPaint else hoverDimPaint
        val dimAlpha = activeDimPaint.alpha
        val dimFilter = activeDimPaint.colorFilter
        for (pass in 0..1) {
            if (pass == 0 && !effectiveDim) continue
            for (k in 0 until count) {
                val i = hits[k]
                if (!shown(i)) continue
                val dimmed = if (anyDim) dim[i] else (useHoverDim && !hoverLinked.getOrElse(i) { false })
                if (dimmed != (pass == 0)) continue
                val layer = layer(i, slot, deadline, halo[i] ushr 24 != 0)
                if (layer != null) {
                    if (pass == 0) {
                        layer.alpha = dimAlpha
                        layer.colorFilter = dimFilter
                        try {
                            replayLayer(layer, REPLAY_DETAILS)
                        } finally {
                            layer.alpha = 1f
                            layer.colorFilter = null
                        }
                    } else {
                        replayLayer(layer, REPLAY_DETAILS)
                    }
                    interaction(i, slot)
                } else if (pass == 0) {
                    val base = i * 4
                    drawContext.canvas.saveLayer(
                        Rect(cardBox[base] - 4f, cardBox[base + 1] - 4f, cardBox[base + 2] + 4f, cardBox[base + 3] + 4f),
                        activeDimPaint,
                    )
                    try {
                        direct(i, slot)
                        interaction(i, slot)
                    } finally {
                        drawContext.canvas.restore()
                    }
                } else {
                    direct(i, slot)
                    interaction(i, slot)
                }
            }
        }
    }

    private fun hitsVisibleCard(
        screenLeft: Float,
        screenTop: Float,
        screenRight: Float,
        screenBottom: Float,
        camera: Viewport,
    ): Boolean {
        val z = camera.zoom
        if (z <= 0.0) return false
        val wl = ((screenLeft - camera.x) / z).toFloat()
        val wt = ((screenTop - camera.y) / z).toFloat()
        val wr = ((screenRight - camera.x) / z).toFloat()
        val wb = ((screenBottom - camera.y) / z).toFloat()
        var hit = false
        cardGrid.queryRect(wl, wt, wr, wb, cardBox) { c ->
            if (!hit && shown(c) &&
                camera.x + cardBox[c * 4] * z < screenRight &&
                camera.x + cardBox[c * 4 + 2] * z > screenLeft &&
                camera.y + cardBox[c * 4 + 1] * z < screenBottom &&
                camera.y + cardBox[c * 4 + 3] * z > screenTop
            ) {
                hit = true
            }
        }
        return hit
    }

    private fun hitsFrameHeaderBand(
        screenLeft: Float,
        screenTop: Float,
        screenRight: Float,
        screenBottom: Float,
        camera: Viewport,
    ): Boolean {
        val z = camera.zoom
        if (z <= 0.0) return false
        val wl = ((screenLeft - camera.x) / z).toFloat()
        val wt = ((screenTop - camera.y) / z).toFloat()
        val wr = ((screenRight - camera.x) / z).toFloat()
        val wb = ((screenBottom - camera.y) / z).toFloat()
        var hit = false
        frameGrid.queryRect(wl, wt, wr, wb, frameBox) { f ->
            if (!hit &&
                camera.x + frameBox[f * 4] * z < screenRight &&
                camera.x + frameBox[f * 4 + 2] * z > screenLeft &&
                camera.y + frameBox[f * 4 + 1] * z < screenBottom &&
                camera.y + (frameBox[f * 4 + 1] + BlueprintEngine.FrameTop) * z > screenTop
            ) {
                hit = true
            }
        }
        return hit
    }

    private fun DrawScope.drawLabels(camera: Viewport, l: Float, t: Float, r: Float, b: Float) {
        val z = camera.zoom.toFloat(); val k = if (scaled) z.coerceAtLeast(1f) else 1f
        val cx = camera.x.toFloat(); val cy = camera.y.toFloat()
        placed.clear()
        labelOccupancy.clear()
        val minLeft = inset[0]
        val minTop = inset[1]
        val maxRight = viewport.width - inset[2]
        val maxBottom = viewport.height - inset[3]
        fun clear(box: Rect) = box.left >= minLeft && box.top >= minTop && box.right <= maxRight && box.bottom <= maxBottom &&
            !labelOccupancy.overlaps(box) && labelExclusions.none { it.overlaps(box) } &&
            !coveredBanners(box.left, box.top, box.right, box.bottom) &&
            !hitsVisibleCard(box.left - 3f, box.top - 3f, box.right + 3f, box.bottom + 3f, camera) &&
            !hitsFrameHeaderBand(box.left - 2f, box.top - 2f, box.right + 2f, box.bottom + 2f, camera)
        val bundled = resolveBundledLabels(l, t, r, b, cx, cy, z)
        for (priority in 0..2) {
            for (item in bundled) {
                if (item.priority != priority) continue
                val i = item.primaryLinkIndex
                val color = Color(item.colorArgb)
                val layer = cached(pills, item.text, color, ::pill) ?: continue
                val halfWidth = layer.size.width * k / 2f + 3f
                val halfHeight = layer.size.height * k / 2f + 2f
                val centre = findLabelSpot(i, cx, cy, z, halfWidth, halfHeight, ::clear) ?: continue
                val rect = Rect(centre.x - halfWidth, centre.y - halfHeight, centre.x + halfWidth, centre.y + halfHeight)
                placed += rect
                labelOccupancy.insert(rect)
                withTransform({ translate(centre.x, centre.y); scale(k, k, Offset.Zero) }) {
                    translate(-layer.size.width / 2f, -layer.size.height / 2f) { replayLayer(layer, REPLAY_LINK_LABELS) }
                }
            }
        }
    }

    private fun resolveBundledLabels(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        cx: Float,
        cy: Float,
        z: Float,
    ): List<BundledEdgeLabel> {
        val zoomBucket = floor(z * 8f).toInt()
        val sameInputs = bundledCacheVersion == labelBundleVersion &&
            bundledCacheLabels === labels &&
            bundledCacheLinks === links &&
            bundledCacheFocus == focusLabels &&
            bundledCacheHover == hoveredLink
        val withinBounds = l >= bundledCacheL && t >= bundledCacheT && r <= bundledCacheR && b <= bundledCacheB
        if (sameInputs && ((bundledCacheZoomBucket == zoomBucket && withinBounds) || moving)) {
            if (moving && (!withinBounds || bundledCacheZoomBucket != zoomBucket)) {
                defer(RepaintReason.DeferredLabel)
            }
            return bundledCache
        }
        val padW = (r - l) * 0.25f
        val padH = (b - t) * 0.25f
        val ql = l - padW
        val qt = t - padH
        val qr = r + padW
        val qb = b + padH
        val candidates = collectLabelCandidates(ql, qt, qr, qb, cx, cy, z)
        val result = EdgeLabelBundler.bundle(candidates)
        bundledCacheVersion = labelBundleVersion
        bundledCacheLabels = labels
        bundledCacheLinks = links
        bundledCacheFocus = focusLabels
        bundledCacheHover = hoveredLink
        bundledCacheZoomBucket = zoomBucket
        bundledCacheL = ql
        bundledCacheT = qt
        bundledCacheR = qr
        bundledCacheB = qb
        bundledCache = result
        return result
    }

    private fun collectLabelCandidates(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        cx: Float,
        cy: Float,
        z: Float,
    ): List<EdgeLabelCandidate> {
        val visibleLinks = ArrayList<Int>()
        linkGrid.queryRect(l, t, r, b, linkBox) { i -> visibleLinks += i }
        visibleLinks.sort()
        val candidates = ArrayList<EdgeLabelCandidate>(visibleLinks.size)
        for (i in visibleLinks) {
            val label = labels[links[i].id]
            if (label.isNullOrBlank() || label == "×1") continue
            val promoted = lift[i] || hoveredLink == i
            val ambient = alphas[i] > 0f && (flows[i] || alphas[i] >= .9f || links[i].members.size >= 2)
            if (!promoted && !ambient) continue
            val rank = if (promoted) 0 else if (flows[i] || alphas[i] >= 1f) 1 else 2
            if (focusLabels && (rank > 0 || sizeOnly && alphas[i] < SpokenAlpha && hoveredLink != i)) continue
            var ax = cx; var ay = cy
            val linkLen = linkTraces.lengthOf(i, linkGeometry, currentZoomBand())
            at(i, linkLen * 0.5f) { x, y -> ax = cx + x * z; ay = cy + y * z }
            val boxBase = i * 4
            val vertical = (linkBox[boxBase + 3] - linkBox[boxBase + 1]) >= (linkBox[boxBase + 2] - linkBox[boxBase])
            candidates += EdgeLabelCandidate(
                linkIndex = i,
                label = label,
                memberCount = links[i].members.size.coerceAtLeast(1),
                priority = rank,
                anchorX = ax,
                anchorY = ay,
                colorArgb = labelInk(i),
                verticalCorridor = vertical,
            )
        }
        return candidates
    }

    private fun findLabelSpot(
        linkIndex: Int,
        cx: Float,
        cy: Float,
        z: Float,
        halfWidth: Float,
        halfHeight: Float,
        clear: (Rect) -> Boolean,
    ): Offset? {
        val yOffsets = floatArrayOf(0f, -(halfHeight + 4f), halfHeight + 4f)
        for (share in LabelShares) {
            var spot: Offset? = null
            val linkLen = linkTraces.lengthOf(linkIndex, linkGeometry, currentZoomBand())
            at(linkIndex, linkLen * share) { x, y ->
                val baseX = cx + x * z
                val baseY = cy + y * z
                for (dy in yOffsets) {
                    val centre = Offset(baseX, baseY + dy)
                    if (clear(Rect(centre.x - halfWidth, centre.y - halfHeight, centre.x + halfWidth, centre.y + halfHeight))) {
                        spot = centre
                        break
                    }
                }
            }
            if (spot != null) return spot
        }
        return null
    }

    private fun DrawScope.drawPulses() {
        if (pulses.isEmpty()) return
        val zoomBand = currentZoomBand()
        for (pulse in pulses) {
            val progress = pulse.born.elapsedNow().inWholeMilliseconds.toFloat() / pulse.travelMillis
            if (progress < 0f || progress > 1f) continue
            val i = linkIndex[pulse.link] ?: continue
            if (start[i + 1] - start[i] < 4) continue
            val fade = if (progress > .85f) (1f - progress) / .15f else 1f
            val linkLen = linkTraces.lengthOf(i, linkGeometry, zoomBand)
            at(i, linkLen * progress) { x, y ->
                drawCircle(pulse.color.copy(alpha = .25f * fade), 9f, Offset(x, y))
                drawCircle(pulse.color.copy(alpha = .9f * fade), 4f, Offset(x, y))
                drawCircle(Color.White.copy(alpha = .85f * fade), 1.6f, Offset(x, y))
            }
        }
    }

    private inline fun at(i: Int, distance: Float, use: (Float, Float) -> Unit) {
        linkTraces.pointAt(i, distance, linkGeometry, currentZoomBand(), use)
    }

    private fun trim(camera: Viewport, viewport: Size) {
        if (worldPictures) return
        val z = camera.zoom
        val l = ((-camera.x - viewport.width) / z).toFloat(); val t = ((-camera.y - viewport.height) / z).toFloat()
        val r = ((viewport.width * 2 - camera.x) / z).toFloat(); val b = ((viewport.height * 2 - camera.y) / z).toFloat()
        var released = false
        for (i in 0 until cardBox.size / 4) if (!inside(cardBox, i, l, t, r, b)) {
            for (k in i * 2..i * 2 + 1) layers[k]?.let {
                graphics.releaseGraphicsLayer(it); layers[k] = null; live--; released = true
            }
        }
        if (released) { dirty[CARDS] = true; dirty[OVER] = true }
    }

    private class Part(val mesh: SurfaceGraphMesh, val batch: Int, val dash: SurfaceGraphDash?, val layer: GraphicsLayer) { var stale = true }

    protected companion object {
        const val GRID = 0; const val UNDER = 1; const val WIRES = 2; const val CARDS = 3; const val OVER = 4; const val LIT = 5; const val HOVER = 6
        const val DRAGGED = 7; const val DRAGGED_LIT = 8; const val FOCUS = 9; const val KINDS = 10
        const val REPLAY_HEADERS = KINDS; const val REPLAY_DETAILS = KINDS + 1
        const val REPLAY_BANNERS = KINDS + 2; const val REPLAY_LINK_LABELS = KINDS + 3
        const val REPLAY_MAP_LABELS = KINDS + 4; const val REPLAY_END_LABELS = KINDS + 5
        const val REPLAY_GROUPS = KINDS + 6
        val WARMUPS = floatArrayOf(.4f, 1f, 2.5f, .1f, .35f)
        val WorldPictureBudget = 2.milliseconds
        const val MaxPicturesPerFrame = 32
        const val MaxRetiredPerFrame = 64
        private val GLOWS = floatArrayOf(14f, .06f, 7f, .16f, 2.5f, .36f)
        private const val Above = (BlueprintEngine.GroupGap + BlueprintEngine.FrameSide).toFloat()
        private const val BannerGap = 8f
        private const val BannerPin = 12f

        /** The least room between a docked name and its frame. */
        const val DockInset = 4f
        private const val BannerHeight = 56f
        private const val TallBanner = 66f
        private const val MinNestedBannerHeightRatio = 1.5f
        private const val MaxBannerDownNudgeFactor = 2.5f
        private const val MaxBannerAvoidSteps = 24
        private const val CorridorBow = .08f
        private const val CorridorHubPull = .35f
        private const val CorridorAlpha = .5f
        private const val CorridorQuiet = .3f
        private const val TallyGap = 3f
        private val TallySpots = floatArrayOf(.5f, .36f, .64f, .25f, .75f)
        const val FadeAlpha = .65f
        const val FadeSaturation = .25f
        private const val HoverFadeAlpha = .26f
        private const val HoverFadeSaturation = .45f
        const val QuietCards = .4f
        private const val WireGap = 2f

        /** On a map with one strength for each wire, a lit wire fainter than this says nothing about itself. */
        private const val SpokenAlpha = .8f

        /** The lever of an open switch stands 32 degrees off its wire. */
        private const val LeverCos = 0.848f
        private const val LeverSin = 0.53f
        private const val LeverWidth = 1.15f
        private const val ContactRadius = 3.4f
        private val LabelShares = floatArrayOf(.5f, .62f, .38f, .74f, .26f, .86f, .14f)
        private val DashColors = listOf(.5f, 1f, 1f, 0f, 0f, .5f).map { Color.White.copy(alpha = it) }
        private const val FlowPhaseBuckets = 24
        private const val MaxWireParts = 4
        private const val OpaqueRgb = 0xFFFFFF
        private const val OpaqueAlpha = 0xFF000000.toInt()
    }
}
