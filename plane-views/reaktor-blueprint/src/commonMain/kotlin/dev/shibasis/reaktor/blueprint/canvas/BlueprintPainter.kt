package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.State
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.Blueprint
import dev.shibasis.reaktor.blueprint.atTime
import kotlin.time.Clock
import dev.shibasis.reaktor.blueprint.BlueprintAgent
import dev.shibasis.reaktor.blueprint.BlueprintBadgeStyle
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintChoice
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintFace
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintMapOptions
import dev.shibasis.reaktor.blueprint.BlueprintMark
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.BlueprintReading
import dev.shibasis.reaktor.blueprint.BlueprintRowLook
import dev.shibasis.reaktor.blueprint.BlueprintTitle
import dev.shibasis.reaktor.blueprint.BlueprintTier
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkPart
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.sculpt.CardCover
import dev.shibasis.reaktor.blueprint.canvas.sculpt.LandmarkSite
import dev.shibasis.reaktor.blueprint.canvas.sculpt.PlateRows
import dev.shibasis.reaktor.blueprint.canvas.sculpt.PlateStack
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptInk
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptPalette
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptSpec
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptTitles
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptedCards
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptedPlates
import dev.shibasis.reaktor.blueprint.canvas.sculpt.isTitleOnly
import dev.shibasis.reaktor.blueprint.canvas.sculpt.portStrips
import dev.shibasis.reaktor.blueprint.product.PictureCache
import dev.shibasis.reaktor.blueprint.product.trace.RepaintReason
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphEngine
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphPen
import dev.shibasis.reaktor.blueprint.routing.RouteOptions
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.time.TimeSource

internal class BlueprintType(private val ui: FontFamily, private val mono: FontFamily, private val base: TextStyle, private val labelFont: FontFamily = FontFamily.Monospace) {
    fun style(size: TextUnit, color: Color, mono: Boolean = false, weight: FontWeight = FontWeight.Normal) =
        base.merge(TextStyle(color = color, fontSize = size, lineHeight = (size.value * 1.25f).sp, fontWeight = weight, fontFamily = if (mono) this.mono else ui))

    fun label(color: Color) = base.merge(TextStyle(color = color, fontSize = MachineSignal.Type.label, fontFamily = labelFont))
}

internal fun blueprintEndpointLabelBounds(points: List<Offset>, end: Boolean, size: Size, gap: Float, clear: (Rect) -> Boolean): Rect? {
    if (points.size < 2) return null
    var total = 0f
    for (i in 1 until points.size) total += (points[i] - points[i - 1]).getDistance()
    var walked = 0f
    for (i in 1 until points.size) {
        val from = points[if (end) points.lastIndex - i + 1 else i - 1]
        val to = points[if (end) points.lastIndex - i else i]
        val delta = to - from
        val length = delta.getDistance()
        if (length <= 0f) continue
        if (walked > total / 2) break
        val direction = delta / length
        val along = gap + (kotlin.math.abs(direction.x) * size.width + kotlin.math.abs(direction.y) * size.height) / 2
        val across = gap + (kotlin.math.abs(direction.y) * size.width + kotlin.math.abs(direction.x) * size.height) / 2
        for (distance in listOf(along.coerceAtMost(length / 2), length / 2)) {
            if (walked + distance > total / 2) continue
            val centre = from + direction * distance
            for (side in listOf(-1f, 1f)) {
                val at = centre + Offset(-direction.y, direction.x) * (across * side)
                val box = Rect(at.x - size.width / 2, at.y - size.height / 2, at.x + size.width / 2, at.y + size.height / 2)
                if (clear(box)) return box
            }
        }
        walked += length
    }
    return null
}

private data class PaintKey(val look: BlueprintCardLook)

private fun Card.sameBody(other: Card) =
    id == other.id && width == other.width && height == other.height &&
        folded == other.folded && pinHeader == other.pinHeader && pins == other.pins

private val PaintNoClick: () -> Unit = {}
private val PaintChoice = BlueprintChoice(false, "") {}
private val PaintTitle: @androidx.compose.runtime.Composable (TextStyle) -> Unit = {}
private val PaintMark: @androidx.compose.runtime.Composable () -> Unit = {}

internal data class BlueprintTitleSlot(val bounds: Rect, val style: TextStyle, val centered: Boolean)
internal data class BlueprintMarkSlot(val mark: BlueprintMark, val bounds: Rect, val style: TextStyle?)
internal data class BlueprintHeaderSlots(val title: BlueprintTitleSlot?, val marks: List<BlueprintMarkSlot>)

private data class PlacedMark(val mark: BlueprintMark, val measured: Measured, val bounds: Rect) {
    fun slot() = BlueprintMarkSlot(mark, bounds, measured.text?.layoutInput?.style)
}
private data class FrameHeader(val title: BlueprintTitleSlot, val labels: List<Pair<TextLayoutResult, Float>>, val marks: List<PlacedMark>, val extent: Float, val meter: Rect? = null)
private class FramePlate(val key: BlueprintFrameLook, val entries: List<String>) {
    val headers = arrayOfNulls<FrameHeader>(entries.size + 1)
    var widths: FloatArray? = null
}

// Composition can replace handlers without changing anything in the recorded picture.
private fun BlueprintCardLook.paintKey(): PaintKey {
    fun BlueprintPinLook.withoutHandler() = if (choice == null && !selected && tag == null) this else
        copy(selected = false, tag = null, choice = choice?.let { PaintChoice })
    return PaintKey(copy(
        selected = false,
        tag = null,
        action = null,
        imageDescription = null,
        heldSince = null,
        leaseUntil = null,
        agent = agent?.copy(activity = BlueprintAgent.Activity.Assigned, otherAgents = 99),
        choice = choice?.let { PaintChoice },
        actions = actions.map { it.copy(onInvoke = PaintNoClick) },
        pins = pins.map { it?.withoutHandler() },
        rows = rows.map { row -> row.copy(content = row.content.withoutHandler(),
            onClick = row.onClick?.let { PaintNoClick }, trailingCells = row.trailingCells.map { it.withoutHandler() }) },
        titleContent = titleContent?.let { PaintTitle },
        markContent = if (markContent.isEmpty()) markContent else markContent.mapValues { PaintMark },
    ))
}

internal fun BlueprintCardLook.measurementKey(): Any = paintKey()

private fun BlueprintFrameLook.paintKey() = if (!hasHeaderContent) this else copy(
    titleContent = titleContent?.let { PaintTitle },
    markContent = if (markContent.isEmpty()) markContent else markContent.mapValues { PaintMark },
)
private data class CardMeasure(val look: BlueprintCardLook, val card: Card, val rows: PaintContent, val bodyHeight: Float, val columns: List<Float>)
/** Below this scale, cards remain in the mesh and hit index without measuring unreadable text. */
internal const val BlueprintDetailZoom = .18
internal const val BlueprintMapTitleZoom = .45
internal const val MapTextCache = 2048
internal const val MapMarkerBatch = 6
internal const val BlueprintLegibleText = 11.0
internal const val BlueprintOverviewCards = 512
internal const val CardLabelZoomThreshold = 0.56
internal const val CardLabelDetailSkipZoom = 0.45
private const val CorridorZoom = .22

/** A sculpted card is drawn at its design size here, so its title, print and ports are all at their own size. */
private const val ReadableSculptedZoom = 1.0

/** A page with rows is read from here on. */
private const val ReadablePageZoom = 0.8
private const val LandmarkLimit = 12

/** How far from the middle of the view, in screen pixels, a card still counts as the one in the middle. */
private const val MiddleReach = 24f
private const val CardLabelWidth = 240
private const val CardLabelLimit = 48
private const val InCardLabelMinWidth = 40f
private const val InCardLabelMinHeight = 18f
internal const val MaxPinColumnWidth = 220.0
internal const val MaxCodeCardWidth = 460.0
private const val MeshCardLabelMinWidth = 16f
private const val MeshCardLabelMinHeight = 7f

internal fun shouldShowScreenCardLabels(level: Int, zoom: Double, mapDetail: Boolean = true): Boolean =
    zoom.isFinite() && zoom > 0.0 && (level <= 1 || (!mapDetail && zoom < CardLabelZoomThreshold))

private data class CardPaint(val key: PaintKey, val smallest: Float, val measured: CardMeasure)
internal data class PaintStats(val retainedPixelBytes: Long, val releasedViews: Long)

private class Read(val text: Float, val title: BlueprintTitle)
private class Measured(val width: Float, val height: Float, val text: TextLayoutResult?)

internal class BlueprintPainter(
    graphics: GraphicsContext,
    private val measurer: TextMeasurer,
    private val type: BlueprintType,
    private val colors: dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors,
    private val denseOverview: Boolean = false,
    private val mapLayers: Boolean = false,
    private val mapDetail: Boolean = false,
    override val fixedFrameLabels: Boolean = false,
    pictureBudgetBytes: Long = PictureCache.DEFAULT_MAX_BYTES,
    zoomChangesSizeOnly: Boolean = false,
    private val options: BlueprintMapOptions = BlueprintMapOptions(),
) : SurfaceGraphEngine(graphics, scaled = true, pictureBudgetBytes = pictureBudgetBytes) {
    private val contrast = BlueprintContrastProfile.from(colors)
    override val sizeOnly = zoomChangesSizeOnly
    override var restingCeiling = 1f
        private set
    private val sculpted = if (zoomChangesSizeOnly) sculptedCards() else null
    private val tiers = options.tiers?.takeIf { zoomChangesSizeOnly }
    private val tiered = tiers?.let { sculptedPlates() }
    private val tier: BlueprintTier get() = presentation?.tier ?: BlueprintTier.Detail
    private var lookRevision = 0

    /** Where the last frame named cards that are too small to hold a title, on screen. */
    private val landmarkSpots = ArrayList<Pair<Int, Rect>>()
    private var cover = CardCover(emptyArray(), emptyList())
    private var mouse = false

    /** What the last frame showed. Picking, markers and hosts read it instead of working it out again. */
    var presentation: GraphPresentation? = null
        private set
    private var shownCamera: Viewport? = null

    /** Whether the view still shows the whole graph as it first opened, so that nothing in it is being looked at. */
    var untouched: () -> Boolean = { true }
    private val paintedTitles = ArrayList<PaintedTitle>()
    private val icons = HashMap<ImageVector, BlueprintIcon>()
    private val tint = colors.source
    private val accent = colors.controlAccent
    private val accentArgb = accent.toArgb()
    private val titleStyle = type.style(12.5.sp, colors.textStrong, mono = true, weight = FontWeight.SemiBold)
    private val subtitleStyles = arrayOf(type.style(MachineSignal.Type.body2, colors.textMuted), type.style(MachineSignal.Type.data, colors.textMuted, mono = true))
    private val chipStyle = type.style(MachineSignal.Type.data, colors.textStrong, mono = true)
    private val foldedStyle = type.style(MachineSignal.Type.label, colors.textMuted)
    private val pinTextMargin = 20f + MachineSignal.Space.s0_5.value
    private val headerStyles = arrayOf(
        type.style(if (zoomChangesSizeOnly) 15.sp else 13.sp, colors.textStrong, weight = FontWeight.SemiBold),
        type.style(11.sp, colors.textMuted), type.style(11.sp, colors.textMuted, mono = true))

    /** Whether the names of areas lie inside their frames in every view. */
    private val docksAlways = tiers != null || options.dockBelow == Dp.Infinity
    override val headerZoom = when {
        zoomChangesSizeOnly -> if (docksAlways) Double.MAX_VALUE else 1.0
        else -> min(BlueprintLegibleText / headerStyles[0].fontSize.value, 0.55)
    }
    private val gapColor = lerp(colors.canvas, colors.surface, contrast.frameFillAlpha)
    private val areaStyle = type.style(15.sp, colors.textStrong, weight = FontWeight.SemiBold)
    private val areaTallyStyle = type.style(11.sp, colors.textMuted)
    private val areaLabels = LinkedHashMap<Triple<String, String, Int>, Pair<TextLayoutResult, TextLayoutResult?>>()
    private val proseTitles = Blueprint.ProseTitles.map(::prose)
    private val eyebrowStyle = type.style(Blueprint.ProseMeta.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(letterSpacing = .6.sp)
    private val footerStyle = type.style(Blueprint.ProseMeta.sp, colors.textStrong)

    private fun prose(size: Double) = type.style(size.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = (size * ProseLeading).sp)

    private var layout: BlueprintLayout<*>? = null
    private var cards = emptyArray<Card>()
    private var cardSlots = emptyMap<String, Int>()
    private var keys = arrayOfNulls<Any>(0)
    private var keyLods = FloatArray(0)
    private var cardPaintKeys = arrayOfNulls<PaintKey>(0)
    private var cardTitleKeys = arrayOfNulls<TitleKey>(0)
    private var reads = arrayOfNulls<Read>(0)
    private var paints = arrayOfNulls<CardPaint>(0)
    private var markerKeys = arrayOfNulls<PaintKey>(0)
    private var looks: List<BlueprintCardLook?> = emptyList()
    private var glows: List<Color?> = emptyList()
    private var frameLooks: List<BlueprintFrameLook> = emptyList()
    private var framePaintKeys: List<BlueprintFrameLook> = emptyList()
    private var styles: List<LinkStyle> = emptyList()
    private var endpointLinks = IntArray(0)
    private val endpointObstacles = ArrayList<Rect>()
    private val endpointPlaced = ArrayList<Rect>()
    private val endpointSeen = HashSet<Pair<Offset, String>>()
    private var meshStyles = arrayOfNulls<LinkStyle>(0)
    private var rerouted = IntArray(64)
    private var selected: String? = null
    private var highlight: Set<String> = emptySet()
    private var grabbed: Set<String> = emptySet()
    private var aside: Set<String> = emptySet()
    private var hostZoomLevels: GraphLevels? = null
    private var hostZoomLevel: Int? = null
    private var summaryHaloLevel: Int = -1
    private var summaryHaloZoom: Float = Float.NaN
    private var released = false
    private var releasedViews = 0L
    val stats: PaintStats
        get() = PaintStats(retainedPixelBytes, releasedViews)

    /** How strongly a title is painted while its card is quiet. It stays readable in either theme. */
    private val quietInk = quietOpacity(colors.textStrong, listOf(colors.canvas, colors.surface, colors.card))

    init {
        dimPaint.alpha = quietInk
        hoverDimPaint.alpha = quietInk
    }

    override val quietPrint: Float get() = quietInk

    override fun wireInk(i: Int): Int =
        (styles.getOrNull(i)?.color?.takeIf { it.alpha > 0f && it != Color.Black } ?: colors.textStrong).toArgb()

    override fun chipFill(color: Color): Color = contrast.chipFill(color, colors)

    override val warmups = WARMUPS.size
    override val warmable get() = level > 0 && cards.isNotEmpty()
    override val canvas = colors.canvas
    override val grid = contrast.grid
    override val cardRadius = MachineSignal.Radius.node.value
    override val worldPictures = true
    override val farZoom get() = if (mapDetail) BlueprintMapTitleZoom else super.farZoom
    override val corridorZoom = if (mapLayers && !zoomChangesSizeOnly) CorridorZoom else 0.0
    override val corridorRgb = colors.textMuted.toArgb()
    override val corridorsQuiet get() = anyDim || selected != null

    fun sync(layout: BlueprintLayout<*>, looks: List<BlueprintCardLook?>, glows: List<Color?>, frameLooks: List<BlueprintFrameLook>, styles: List<LinkStyle>,
             selected: String?, highlight: Set<String>, labels: Map<String, String>, grabbed: Set<String> = emptySet(), aside: Set<String> = emptySet(),
             focusLabels: Boolean = false) {
        val fresh = layout != this.layout || layout !== this.layout &&
            !layout.cards.keys.asSequence().zip(cards.asSequence()).all { (id, card) -> id == card.id }
        val looksChanged = looks != this.looks
        val frameLooksChanged = frameLooks != this.frameLooks
        val stylesChanged = styles != this.styles
        val appearance = looksChanged || frameLooksChanged
        val oldSelected = this.selected
        val oldHighlight = this.highlight
        val oldAside = this.aside
        val oldLooks = this.looks
        val wasFocused = oldSelected != null || oldHighlight.isNotEmpty() || oldAside.isNotEmpty()
        val nowFocused = selected != null || highlight.isNotEmpty() || aside.isNotEmpty()
        val interaction = selected != oldSelected || highlight != oldHighlight || aside != oldAside
        val focusLabelsChanged = this.focusLabels != focusLabels
        val update = fresh || appearance || interaction || stylesChanged || labels != this.labels ||
            glows != this.glows || grabbed != this.grabbed || focusLabelsChanged
        this.focusLabels = focusLabels
        if (appearance && level == 0 && looks.indices.any { i ->
                val old = oldLooks.getOrNull(i)
                val next = looks[i]
                old?.tone != next?.tone || old?.fill != next?.fill || old?.outline != next?.outline ||
                    old?.selected != next?.selected
            }
        ) dirty[CARDS] = true
        if (fresh) scene(layout)
        if (grabbed != this.grabbed) { this.grabbed = grabbed; if (grabbed.isNotEmpty()) ready(grabbed) }
        val visibilityChanged = looks.size != oldLooks.size || looks.indices.any { (looks[it] == null) != (oldLooks.getOrNull(it) == null) }
        if (frameLooksChanged) {
            if (frameLooks.size != this.frameLooks.size || frameLooks.indices.any {
                frameLooks[it].lit != this.frameLooks[it].lit ||
                    frameLooks[it].accentBar != this.frameLooks[it].accentBar ||
                    frameLooks[it].muted != this.frameLooks[it].muted ||
                    frameLooks[it].selected != this.frameLooks[it].selected
            }
            ) dirty[UNDER] = true
            val nextFramePaintKeys = frameLooks.map { it.paintKey() }
            val paintKeysChanged = nextFramePaintKeys != framePaintKeys
            framePaintKeys = nextFramePaintKeys
            if (paintKeysChanged || visibilityChanged) invalidateFrameLabels()
        } else if (visibilityChanged) {
            invalidateFrameLabels()
        }
        val nextHostZoomLevels = frameLooks.firstNotNullOfOrNull { it.zoomLevels }
        if (nextHostZoomLevels != hostZoomLevels) {
            hostZoomLevels = nextHostZoomLevels
            hostZoomLevel = null
        }
        val marked = fresh || glows != this.glows || interaction
        this.aside = aside
        this.frameLooks = frameLooks; this.looks = looks; this.glows = glows; this.selected = selected; this.highlight = highlight; this.labels = labels
        if ((interaction || looksChanged) && (level == 1 || mapDetail)) dirty[UNDER] = true
        if (fresh || looksChanged) {
            syncCardKeys(oldLooks, fresh)
            lookRevision++
        }
        if (sizeOnly && (fresh || looksChanged)) {
            cover = CardCover(cards, looks)
            dirty[CARDS] = true
        }
        if (stylesChanged) {
            this.styles = styles
            restingCeiling = ceiling(styles)
            endpointLinks = styles.indices.filter { styles[it].startLabel != null || styles[it].endLabel != null }
                .sortedWith(compareByDescending<Int> { styles[it].lifted }.thenByDescending { styles[it].alpha }).toIntArray()
            if ((interaction && wasFocused != nowFocused) || focusLabelsChanged) {
                restyle {
                    val changed = meshStyles[it] != styles[it] || focusLabelsChanged
                    if (changed) dirty[HOVER] = true
                    changed
                }
            } else {
                restyleIncremental(isLifted = ::isFocusedLink) { i ->
                    val changed = meshStyles[i] != styles[i]
                    if (changed) dirty[HOVER] = true
                    changed
                }
            }
        } else if (focusLabelsChanged && styles.isNotEmpty()) {
            restyle { true }
        }
        if (interaction && styles.isNotEmpty() && !dirty[WIRES]) {
            dirty[HOVER] = true
            if (wasFocused != nowFocused) {
                restyle { true }
            } else {
                reliftFocusChange(oldSelected, oldHighlight)
            }
        }
        if (marked) mark()
        if (update) invalidate(when {
            fresh -> RepaintReason.Scene
            interaction -> RepaintReason.Interaction
            else -> RepaintReason.Appearance
        })
    }

    /** Uncased wires are a grain of the canvas. Together they never get bolder than the strongest of them. */
    private fun ceiling(styles: List<LinkStyle>): Float {
        val resting = styles.filterNot(LinkStyle::lifted)
        if (!sizeOnly || resting.any { it.cased || it.flowing }) return 1f
        return resting.maxOfOrNull(LinkStyle::alpha)?.takeIf { it > 0f } ?: 1f
    }

    private fun isFocusedLink(i: Int): Boolean {
        val style = styles.getOrNull(i) ?: return false
        val baseAlpha = (style.alpha * style.color.alpha).coerceIn(0f, 1f)
        if (baseAlpha <= 0f || style.muted) return false
        if (style.lifted) return true
        val focused = selected != null || highlight.isNotEmpty() || aside.isNotEmpty()
        if (!focused) return false
        if (baseAlpha < FocusedMuteFloor) return false
        if (baseAlpha >= ExplicitLitAlpha) return true
        val link = links.getOrNull(i) ?: return false
        val touchesSelected = selected != null && (link.from == selected || link.to == selected)
        val withinHighlight = highlight.size > 1 && link.from in highlight && link.to in highlight
        val singleHighlight = highlight.size == 1 && (link.from in highlight || link.to in highlight)
        return touchesSelected || withinHighlight || singleHighlight
    }

    private fun reliftFocusChange(oldSelected: String?, oldHighlight: Set<String>) {
        val demote = ArrayList<Int>()
        val promote = ArrayList<Int>()
        fun collectOld(id: String) {
            touchingLinks(id)?.forEach { i ->
                if (!isFocusedLink(i)) demote += i
            }
        }
        fun collectNew(id: String) {
            touchingLinks(id)?.forEach { i ->
                if (isFocusedLink(i)) promote += i
            }
        }
        if (oldSelected != null && oldSelected != selected) collectOld(oldSelected)
        oldHighlight.forEach { if (it !in highlight) collectOld(it) }
        val currentSelected = selected
        if (currentSelected != null && currentSelected != oldSelected) collectNew(currentSelected)
        highlight.forEach { if (it !in oldHighlight) collectNew(it) }
        if (demote.isEmpty() && promote.isEmpty()) return
        val ok = reliftLinks(demote.toIntArray(), demote.size, promote.toIntArray(), promote.size)
        if (!ok) restyle { true }
    }

    private fun syncCardKeys(oldLooks: List<BlueprintCardLook?>, fresh: Boolean) {
        if (cardPaintKeys.size != cards.size) {
            cardPaintKeys = arrayOfNulls(cards.size)
            cardTitleKeys = arrayOfNulls(cards.size)
        }
        for (i in cards.indices) {
            val next = looks.getOrNull(i)
            val prev = if (fresh) null else oldLooks.getOrNull(i)
            if (!fresh && next === prev) continue
            if (next == null) {
                cardPaintKeys[i] = null
                cardTitleKeys[i] = null
            } else {
                cardPaintKeys[i] = if (next.heldSince == null) next.paintKey() else null
                cardTitleKeys[i] = titleKey(i, next)
            }
        }
    }

    override fun visibleLinkAt(x: Float, y: Float, tolerance: Float): Int =
        linkIndexAt(x, y, tolerance) { true }

    fun paintedLinkAt(x: Float, y: Float, reach: Float): Link? =
        visibleLinkAt(x, y, reach).takeIf { it >= 0 }?.let(links::get)

    override fun onLayerEvicted(cardIndex: Int, slot: Int) {
        val at = cardIndex * 2 + slot
        if (at in keys.indices) keys[at] = null
        if (at in keyLods.indices) keyLods[at] = 0f
        if (at in reads.indices) reads[at] = null
    }

    override fun trimHidden() {
        super.trimHidden()
        keys.fill(null)
        keyLods.fill(0f)
        reads.fill(null)
        markerKeys.fill(null)
        paints.fill(null)
        plates.fill(null)
        plateHeaders.fill(null)
        areaLabels.clear()
        cardLabelTexts.clear()
        inCardLabelTexts.clear()
        compactTitleTexts.clear()
        summaryTexts.clear()
        subtitleLayouts.clear()
        titleLayouts.clear()
        sculpted?.titles?.clear()
        tiered?.shelf?.clear()
        agentHeights.clear()
        icons.clear()
        activeBannerScratch.clear()
        summarizedFramesPopulated = false
    }

    override fun release() {
        if (released) return
        released = true
        super.release()
        areaLabels.clear()
        cardLabelTexts.clear()
        inCardLabelTexts.clear()
        compactTitleTexts.clear()
        summaryTexts.clear()
        subtitleLayouts.clear()
        titleLayouts.clear()
        sculpted?.titles?.clear()
        tiered?.shelf?.clear()
        agentHeights.clear()
        icons.clear()
        activeBannerScratch.clear()
        summarizedFramesPopulated = false
        plates.fill(null)
        plateHeaders.fill(null)
        releasedViews++
    }

    private fun activeZoom(): Float {
        val candidate = camera?.zoom?.takeIf { it.isFinite() && it > 0.0 }
            ?: zoom.takeIf { it.isFinite() && it > 0.0 }
            ?: 1.0
        return candidate.toFloat()
    }

    private fun isSummaryPlateActiveAt(f: Int, z: Float): Boolean {
        if (level != 1 || !mapDetail || !z.isFinite() || z <= 0f) return false
        if (!isSummaryPlateCandidate(f)) return false
        val frame = frames.getOrNull(f) ?: return false
        return frame.width.toFloat() * z >= SummaryPlateMinWidth &&
            frame.height.toFloat() * z >= SummaryPlateMinHeight
    }

    private fun isCardSuppressedBySummaryPlate(i: Int, z: Float): Boolean {
        if (level != 1 || !mapDetail) return false
        val pf = nestedFrame(i)
        return pf >= 0 && isSummaryPlateActiveAt(pf, z)
    }

    private fun mark(z: Float = activeZoom()) {
        var touched = false; var any = false
        for (i in cards.indices) {
            val suppressed = isCardSuppressedBySummaryPlate(i, z)
            val glow = when {
                suppressed -> 0
                cards[i].id == selected && looks.getOrNull(i)?.image == null -> accentArgb
                else -> glows.getOrNull(i)?.toArgb() ?: 0
            }
            val faded = cards[i].id in aside
            if (halo[i] != glow || dim[i] != faded) { halo[i] = glow; dim[i] = faded; touched = true }
            any = any || faded
        }
        anyDim = any
        summaryHaloLevel = level
        summaryHaloZoom = z
        if (touched) {
            dirty[CARDS] = true
            if (level == 1 && mapDetail) dirty[UNDER] = true
        }
    }

    private fun syncSummaryPlateHalos(z: Float, levelChanged: Boolean) {
        if (!mapDetail || cards.isEmpty()) return
        val inMidZoom = level == 1
        val zoomShifted = inMidZoom && (summaryHaloZoom.isNaN() || kotlin.math.abs(z - summaryHaloZoom) >= 0.01f)
        if (levelChanged || summaryHaloLevel != level || zoomShifted) {
            mark(z)
        }
    }

    private fun scene(layout: BlueprintLayout<*>) {
        val last = this.layout
        renderTrace.sceneRevision++
        this.layout = layout
        if (last != null && carried(layout)) return
        val next = layout.cards.values.toTypedArray()
        val previous = HashMap<String, Int>(cards.size * 2).also { map -> cards.forEachIndexed { i, card -> map[card.id] = i } }
        val index = IntArray(next.size) { i -> previous[next[i].id]?.takeIf { cards[it].sameBody(next[i]) } ?: -1 }
        remap(index)
        keys = arrayOfNulls<Any>(next.size * 2).also { kept -> index.forEachIndexed { i, j -> if (j >= 0) { kept[i * 2] = keys[j * 2]; kept[i * 2 + 1] = keys[j * 2 + 1] } } }
        keyLods = FloatArray(next.size * 2).also { kept -> index.forEachIndexed { i, j -> if (j >= 0) { kept[i * 2] = keyLods[j * 2]; kept[i * 2 + 1] = keyLods[j * 2 + 1] } } }
        cardPaintKeys = arrayOfNulls<PaintKey>(next.size).also { kept -> index.forEachIndexed { i, j -> if (j >= 0 && j < cardPaintKeys.size) kept[i] = cardPaintKeys[j] } }
        cardTitleKeys = arrayOfNulls<TitleKey>(next.size).also { kept -> index.forEachIndexed { i, j -> if (j >= 0 && j < cardTitleKeys.size) kept[i] = cardTitleKeys[j] } }
        reads = arrayOfNulls<Read>(next.size * 2).also { kept -> index.forEachIndexed { i, j -> if (j >= 0) { kept[i * 2] = reads[j * 2]; kept[i * 2 + 1] = reads[j * 2 + 1] } } }
        paints = Array(next.size) { i -> paints.getOrNull(index[i]) }
        markerKeys = Array(next.size) { i -> markerKeys.getOrNull(index[i]) }
        areaLabels.clear()
        cardLabelTexts.clear()
        clusterOrderOf = null
        index.forEachIndexed { i, old ->
            if (old >= 0) movePictures(i, cards[old], next[i])
        }
        cards = next
        cardSlots = next.indices.associateBy { next[it].id }
        index(layout.frames, layout.links, FloatArray(next.size * 4).also { box -> next.forEachIndexed { i, c -> box.put(i, c.x, c.y, c.width, c.height) } })
        meshStyles = arrayOfNulls(layout.links.size)
    }

    private fun carried(layout: BlueprintLayout<*>): Boolean {
        if (layout.cards.size != cards.size || layout.links.size != links.size) return false
        val next = layout.cards.values.toTypedArray()
        for (i in next.indices) {
            val card = next[i]; val old = cards[i]
            if (!card.sameBody(old)) return false
        }
        var count = 0
        layout.links.forEachIndexed { i, link ->
            val old = links[i]
            if (link == old) return@forEachIndexed
            if (link.id != old.id || link.points.size != old.points.size ||
                link.from != old.from || link.to != old.to || link.fromPort != old.fromPort || link.toPort != old.toPort
            ) return false
            if (count == rerouted.size) rerouted = rerouted.copyOf(count * 2)
            rerouted[count++] = i
        }
        if (!reroute(layout.frames, layout.links, rerouted, count)) return false
        var moved = false
        for (i in next.indices) {
            val card = next[i]; val old = cards[i]
            if (card == old) continue
            moved = true
            val base = i * 4
            val oldLeft = cardBox[base]; val oldTop = cardBox[base + 1]
            val oldRight = cardBox[base + 2]; val oldBottom = cardBox[base + 3]
            cardBox.put(i, card.x, card.y, card.width, card.height)
            updateCardBounds(i, oldLeft, oldTop, oldRight, oldBottom)
            movePictures(i, old, card)
        }
        cards = next
        if (moved) { dirty[CARDS] = true; dirty[OVER] = true; invalidateFrameLabels() }
        return true
    }

    private fun movePictures(i: Int, old: Card, card: Card) {
        if (card.x == old.x && card.y == old.y) return
        for (slot in 0..1) {
            val at = i * 2 + slot
            val layer = layers[at] ?: continue
            if (!slid(layer, old, card)) keys[at] = null
        }
    }

    private fun slid(layer: GraphicsLayer, old: Card, card: Card): Boolean {
        val scale = (1f / layer.scaleX.coerceAtLeast(1f)).coerceIn(0.25f, 1f)
        val margin = MARGIN * scale
        val ox = floor(old.x - margin); val oy = floor(old.y - margin); val x = floor(card.x - margin); val y = floor(card.y - margin)
        layer.topLeft = IntOffset(x.toInt(), y.toInt())
        return old.x - ox == card.x - x && old.y - oy == card.y - y
    }

    private val zoomBand = dev.shibasis.reaktor.blueprint.canvas.markers.ZoomBand()

    fun draw(
        scope: DrawScope,
        camera: Viewport,
        viewport: Size,
        density: Float,
        shift: Float,
        pulses: List<CanvasPulse>,
        labelExclusions: List<Rect> = emptyList(),
        paintLevel: Int = zoomBand.level(camera.zoom, mapDetail, denseOverview && cards.size > BlueprintOverviewCards),
    ) {
        val activeHostLevels = hostZoomLevels
        val effectiveLevel = if (sizeOnly) {
            GraphPresentation.Detail
        } else if (activeHostLevels != null && mapDetail) {
            resolveZoomLevel(camera.zoom, activeHostLevels, hostZoomLevel).also { hostZoomLevel = it }
        } else {
            paintLevel
        }
        val levelChanged = level != effectiveLevel
        if (levelChanged) {
            dirty[UNDER] = true
            dirty[CARDS] = true
            if ((level == 0) != (effectiveLevel == 0)) dirty[WIRES] = true
        }
        level = effectiveLevel
        syncSummaryPlateHalos(camera.zoom.toFloat(), levelChanged)
        val nextTier = tiers?.let { BlueprintTier.entries[resolveZoomLevel(camera.zoom, it, presentation?.tier?.ordinal)] }
            ?: BlueprintTier.Detail
        if (nextTier != tier) dirty[CARDS] = true
        presentation = GraphPresentation(camera.zoom, effectiveLevel, sizeOnly, nextTier)
        shownCamera = camera
        this.shift = shift
        this.pulses = pulses
        this.labelExclusions = labelExclusions
        with(scope) { frame(camera, viewport, density) }
    }

    override fun DrawScope.overlay(camera: Viewport) {
        endpointPlaced.clear(); endpointSeen.clear()
        if (endpointLinks.isEmpty() || level == 0) return
        val z = camera.zoom.toFloat()
        val scale = z.coerceAtLeast(1f)
        val cx = camera.x.toFloat(); val cy = camera.y.toFloat()
        val left = -cx / z; val top = -cy / z
        val right = (viewport.width - cx) / z; val bottom = (viewport.height - cy) / z
        endpointObstacles.clear()
        val cardPad = 4f
        val headerPad = 4f
        val queryPad = 120f / z.coerceAtLeast(0.1f)
        forEachVisibleCard(left - queryPad, top - queryPad, right + queryPad, bottom + queryPad) { i ->
            if (shown(i)) {
                val base = i * 4
                val sx0 = cx + cardBox[base] * z
                val sy0 = cy + cardBox[base + 1] * z
                val sx1 = cx + cardBox[base + 2] * z
                val sy1 = cy + cardBox[base + 3] * z
                endpointObstacles += Rect(sx0 - cardPad, sy0 - cardPad, sx1 + cardPad, sy1 + cardPad)
                val headerBottom = min(sy1, sy0 + BlueprintEngine.HeaderHeight.toFloat() * z)
                endpointObstacles += Rect(sx0 - headerPad, sy0 - headerPad, sx1 + headerPad, headerBottom + headerPad)
            }
        }
        frames.forEach { frame ->
            endpointObstacles += Rect(
                cx + frame.x.toFloat() * z - 2f,
                cy + frame.y.toFloat() * z - 2f,
                cx + (frame.x + frame.width).toFloat() * z + 2f,
                cy + (frame.y + BlueprintEngine.FrameTop).toFloat() * z + 2f,
            )
        }
        placedFrameLabels.forEach { it?.let(endpointObstacles::add) }
        endpointObstacles += cardLabelsPlaced
        endpointObstacles += labelExclusions
        if (labels.isNotEmpty()) endpointObstacles += linkLabelBounds
        val padding = MachineSignal.Space.s0_5.value
        val gap = MachineSignal.Space.s1.value * scale
        val focused = selected != null || highlight.isNotEmpty()
        for (i in endpointLinks) {
            val style = styles.getOrNull(i) ?: continue
            val link = links.getOrNull(i) ?: continue
            val baseAlpha = (style.alpha * style.color.alpha).coerceIn(0f, 1f)
            if ((focusLabels || focused) && !isFocusedLink(i)) continue
            if (baseAlpha < .25f || !inside(linkBox, i, left, top, right, bottom)) continue
            val route = link.trace.map { (x, y) -> Offset(cx + x.toFloat() * z, cy + y.toFloat() * z) }
            for (end in listOf(false, true)) {
                val label = (if (end) style.endLabel else style.startLabel)?.takeIf { it.isNotBlank() } ?: continue
                val identity = (if (end) route.lastOrNull() else route.firstOrNull())?.let { it to label } ?: continue
                if (identity in endpointSeen) continue
                val ink = style.color.copy(alpha = (style.color.alpha * style.alpha).coerceIn(0f, 1f))
                val text = measurer.measure(label, type.label(ink), maxLines = 1)
                val size = Size(text.size.width + padding * 2, text.size.height + padding * 2)
                val box = blueprintEndpointLabelBounds(route, end, size * scale, gap) { candidate ->
                    candidate.left >= 0f && candidate.top >= 0f && candidate.right <= viewport.width && candidate.bottom <= viewport.height &&
                        endpointObstacles.none { it.overlaps(candidate) } && endpointPlaced.none { it.overlaps(candidate) }
                } ?: continue
                endpointPlaced += box; endpointSeen += identity
                withTransform({ translate(box.left, box.top); scale(scale, scale, Offset.Zero) }) {
                    drawRoundRect(colors.canvas.copy(alpha = style.alpha.coerceIn(0f, 1f)), Offset.Zero, size,
                        CornerRadius(min(MachineSignal.Radius.panel.value, size.height / 2)))
                    paint(text, padding, padding)
                }
            }
        }
    }

    private fun paint(i: Int): CardPaint? {
        val source = looks.getOrNull(i) ?: return null
        val look = if (source.heldSince == null) source else source.atTime(Clock.System.now().toEpochMilliseconds())
        val kept = paints[i]
        if (kept != null && kept.measured.card == cards[i] && kept.measured.look == look) return kept
        val precomputedKey = if (source.heldSince == null) cardPaintKeys.getOrNull(i) else null
        return measureCard(cards[i], look, kept, precomputedKey).also { paints[i] = it }
    }

    fun reading(): BlueprintReading {
        val camera = camera ?: return BlueprintReading(level, Double.POSITIVE_INFINITY, emptyMap())
        val z = camera.zoom.toFloat()
        val l = -camera.x.toFloat() / z; val t = -camera.y.toFloat() / z
        val r = l + viewport.width / z; val b = t + viewport.height / z
        var smallest = Float.POSITIVE_INFINITY
        var legible = 0
        val legibleText = BlueprintLegibleText * density / z
        val titles = HashMap<BlueprintTitle, Int>()
        val tiers = HashMap<BlueprintTier, Int>()
        forEachVisibleCard(l, t, r, b) { i ->
            if (!shown(i)) return@forEachVisibleCard
            val baseRead = if (level == 0) null else reads[i * 2 + level - 1]
            val read = if (i in cardLabelIndices) {
                Read(cardLabelStyle.fontSize.value / z, BlueprintTitle.Whole)
            } else {
                baseRead
            }
            if (read != null) smallest = min(smallest, read.text)
            if (read != null && read.text >= legibleText) legible++
            val title = read?.title ?: BlueprintTitle.Hidden
            titles[title] = (titles[title] ?: 0) + 1
            val tier = if (this.tiers != null) this.tier else if (level == 0 || read == null) BlueprintTier.Overview else BlueprintTier.Detail
            tiers[tier] = (tiers[tier] ?: 0) + 1
        }
        return BlueprintReading(level, (smallest * z).toDouble(), titles, tiers, legible, groupsInView, namedInView, unnamedInView.toList())
    }

    fun agentBounds(id: String): BlueprintBadgeBounds? {
        val i = cardSlots[id] ?: return null
        val agent = looks.getOrNull(i)?.agent ?: return null
        return agentBounds(cards[i], agent)
    }

    fun agentBounds(card: Card, agent: BlueprintAgent): BlueprintBadgeBounds {
        val inset = MachineSignal.Space.s3.value.toDouble()
        val gap = MachineSignal.AgentBadge.gap.value
        val height = agentHeight(agent, card.width.toFloat()).coerceAtMost(card.height.toFloat())
        return BlueprintBadgeBounds(
            card.x + inset, card.y + card.height - height + gap,
            card.width - inset * 2, height.toDouble() - gap * 2, 1.0, false,
        )
    }

    internal fun summaryPlateTargetAt(x: Float, y: Float): String? {
        if (level != 1 || !mapDetail || frames.isEmpty()) return null
        ensureFrameMemberCache()
        var hitFrame = -1
        forEachVisibleFrame(x, y, x, y) { f ->
            if (f <= hitFrame || !isSummaryPlateHitEligible(f)) return@forEachVisibleFrame
            val base = f * 4
            if (x >= frameBox[base] && x <= frameBox[base + 2] && y >= frameBox[base + 1] && y <= frameBox[base + 3]) {
                hitFrame = f
            }
        }
        if (hitFrame < 0) return null
        val members = frameMembers[hitFrame]
        for (memberIdx in members) {
            if (shown(memberIdx)) return cards[memberIdx].id
        }
        return null
    }

    fun cardAt(x: Float, y: Float): String? {
        val first = if (sizeOnly) landmarkAt(x, y) ?: portAt(x, y)?.first?.id else summaryPlateTargetAt(x, y)
        return first ?: cardIndex(x, y).takeIf { it >= 0 }?.let { cards[it].id }
    }

    fun pinAt(x: Float, y: Float): Pair<Card, Pin>? {
        if (sizeOnly) return portAt(x, y) ?: unitAt(x, y)
        val i = cardIndex(x, y).takeIf { it >= 0 && committed(it) != null } ?: return null
        return pin(i, x, y)?.let { cards[i] to it }
    }

    fun rowPinAt(x: Float, y: Float): Pair<Card, Pin>? {
        if (sizeOnly) return unitAt(x, y)
        val i = cardIndex(x, y).takeIf { it >= 0 && level == 2 } ?: return null
        return pin(i, x, y)?.let { cards[i] to it }
    }

    fun rowAt(x: Float, y: Float): BlueprintRowLook? = cardIndex(x, y).takeIf { it >= 0 && committed(it) != null }?.let { i ->
        val card = cards[i]
        looks.getOrNull(i)?.rows?.getOrNull(floor((y - card.y - card.pinHeader) / BlueprintEngine.RowHeight).toInt())
    }

    /** The nearest port whose drawn centre is within reach, so that a press lands on the port it looks like. */
    private fun portAt(x: Float, y: Float): Pair<Card, Pin>? {
        val shown = presentation?.takeIf { it.tier != BlueprintTier.Overview } ?: return null
        val reach = shown.portReach(touch = !mouse).toFloat()
        val under = cardIndex(x, y)
        var best: Pair<Card, Pin>? = null
        var least = reach * reach
        forEachVisibleCard(x - reach, y - reach, x + reach, y + reach) { i ->
            val card = cards[i]
            if (!shown(i) || cover.touches(i)) return@forEachVisibleCard
            card.pins.forEachIndexed { k, pin ->
                if (looks[i]?.pins?.getOrNull(k)?.connected != true) return@forEachIndexed
                if (!answers(i, pin, x, under, shown)) return@forEachIndexed
                val dx = x - (card.x + if (pin.provides) card.width else 0.0).toFloat()
                val dy = y - (card.y + pin.y).toFloat()
                if (dx * dx + dy * dy < least) {
                    least = dx * dx + dy * dy
                    best = card to pin
                }
            }
        }
        return best
    }

    /**
     * Whether a press at [x] on the card [under], or on none, can mean this port. A small card keeps its face for
     * itself, so its ports answer on their strips and in the gaps around it.
     */
    private fun answers(i: Int, pin: Pin, x: Float, under: Int, shown: GraphPresentation): Boolean {
        val card = cards[i]
        if (under < 0 || shown.ports(card.width)) return true
        val depth = if (pin.provides) card.x + card.width - x else x - card.x
        return under == i && depth <= shown.stripWidth
    }

    /** The row of an opened card under a point, as the pin that stands for it. */
    private fun unitAt(x: Float, y: Float): Pair<Card, Pin>? {
        val i = cardIndex(x, y).takeIf { it >= 0 } ?: return null
        val card = cards[i]
        val id = rowOf(i, y - card.y)?.id ?: return null
        val pin = card.pins.firstOrNull { it.key == id || it.id == id }
        return card to (pin ?: Pin(id, "", false, y - card.y, PortWiring.Unused))
    }

    private fun rowOf(i: Int, y: Double): BlueprintRowLook? {
        val look = looks.getOrNull(i) ?: return null
        if (tiered == null) {
            val row = floor((y - cards[i].pinHeader) / BlueprintEngine.RowHeight).toInt() - SculptSpec.HeaderRows
            return look.rows.getOrNull(row)
        }
        if (tier != BlueprintTier.Detail) return null
        return tiered.rowAt(y)?.let(PlateRows.shownRows(look)::getOrNull)
    }

    /** The card named by the label under a point, which can reach far beyond the card itself. */
    private fun landmarkAt(x: Float, y: Float): String? {
        val camera = shownCamera?.takeIf { landmarkSpots.isNotEmpty() } ?: return null
        val at = Offset((camera.x + x * camera.zoom).toFloat(), (camera.y + y * camera.zoom).toFloat())
        return landmarkSpots.firstOrNull { it.second.contains(at) }?.let { cards[it.first].id }
    }

    override fun pointed(x: Float, y: Float): Int {
        if (!sizeOnly) return cardIndex(x, y)
        return cardSlots[cardAt(x, y)] ?: -1
    }

    /** Called for each pointer event, so that a finger always gets the larger target. */
    fun pressing(touch: Boolean) {
        mouse = !touch
    }

    fun painted(): PaintedFrame? {
        val shown = presentation ?: return null
        val camera = shownCamera ?: return null
        val z = camera.zoom.toFloat()
        val left = -camera.x.toFloat() / z
        val top = -camera.y.toFloat() / z
        val seen = ArrayList<Int>()
        forEachVisibleCard(left, top, left + viewport.width / z, top + viewport.height / z) { i ->
            if (shown(i)) seen += i
        }
        fun at(x: Double, y: Double) =
            Offset((camera.x + x * camera.zoom).toFloat(), (camera.y + y * camera.zoom).toFloat())
        return PaintedFrame(
            camera = camera,
            presentation = shown,
            cards = seen.map(cards::get).map { card ->
                PaintedCard(card.id, Rect(at(card.x, card.y), at(card.x + card.width, card.y + card.height)))
            },
            titles = paintedTitles.toList(),
            ports = if (sizeOnly && shown.tier != BlueprintTier.Overview) {
                seen.filterNot(cover::touches).flatMap { ports(it, shown, ::at) }
            } else {
                emptyList()
            },
            wires = links.indices.mapNotNull { i ->
                val link = links[i]
                val style = shownStyle(i)?.takeIf { it.alpha > 0f && it.color.alpha > 0f && joinsShown(link) } ?: return@mapNotNull null
                val points = link.trace.map { (x, y) -> at(x, y) }
                PaintedWire(link.id, link.members, link.from, link.to, points, style.alpha, style.color)
            },
            areas = frames.mapIndexed { f, frame ->
                val box = Rect(at(frame.x, frame.y), at(frame.x + frame.width, frame.y + frame.height))
                PaintedArea(frame.key, box, placedFrameLabels.getOrNull(f)?.takeIf { bannering })
            }.filter { it.box.overlaps(Rect(Offset.Zero, viewport)) },
        )
    }

    /** The style a wire was last drawn with. Outside the drawn area, the one it would be drawn with now. */
    private fun shownStyle(i: Int): LinkStyle? = if (drawsLink(i)) meshStyles.getOrNull(i) else styles.getOrNull(i)

    private fun joinsShown(link: Link): Boolean =
        listOf(link.from, link.to).all { id -> cardOf(id).let { it < 0 || !cover.touches(it) } }

    private fun ports(i: Int, shown: GraphPresentation, at: (Double, Double) -> Offset): List<PaintedPort> {
        val card = cards[i]
        if (!shown.ports(card.width)) return strips(i, shown, at)
        return card.pins.filterIndexed { k, _ -> looks[i]?.pins?.getOrNull(k)?.connected == true }.map { pin ->
            val anchor = at(card.x + if (pin.provides) card.width else 0.0, card.y + pin.y)
            val size = shown.port(pin.provides)
            val box = Rect(anchor - Offset(size.width / 2, size.height / 2), size)
            PaintedPort(card.id, pin.key, pin.provides, anchor, box, shown.portReach(touch = !mouse) * shown.zoom)
        }
    }

    /** The strips of a small card, listed once for each port they stand for. */
    private fun strips(i: Int, shown: GraphPresentation, at: (Double, Double) -> Offset): List<PaintedPort> {
        val card = cards[i]
        val look = looks[i] ?: return emptyList()
        val reach = shown.portReach(touch = !mouse) * shown.zoom
        return listOf(false, true).flatMap { provides ->
            val edge = card.x + if (provides) card.width else 0.0
            val left = if (provides) edge - shown.stripWidth else edge
            portStrips(card, look, provides).flatMap { strip ->
                val box = Rect(at(left, card.y + strip.top), at(left + shown.stripWidth, card.y + strip.bottom))
                strip.pins.map { pin ->
                    PaintedPort(card.id, pin.key, provides, at(edge, card.y + pin.y), box, reach, strip = true)
                }
            }
        }
    }

    private fun committed(i: Int): CardPaint? =
        paints.getOrNull(i)?.takeIf { level == 2 && markerKeys[i] != null && shown(i) }

    fun drawn(id: String): Boolean {
        val i = cardSlots[id] ?: return false
        return if (sizeOnly) shown(i) else committed(i) != null
    }

    fun readableZoom(x: Double, y: Double, width: Double, height: Double): Double? {
        if (sizeOnly) return if (tiered == null) ReadableSculptedZoom else ReadablePageZoom
        val i = cards.indexOfFirst { it.x == x && it.y == y && it.width == width && it.height == height }
        if (i < 0) return null
        val measured = paint(i)?.measured ?: return null
        val rows = measured.rows
        if (rows.complete && rows.smallest.isFinite() && rows.smallest > 0) {
            return BlueprintLegibleText / rows.smallest * 1.120001
        }
        val titleFontSize = when (measured.look.face) {
            BlueprintFace.Prose -> proseTitles.last().fontSize.value.toDouble()
            BlueprintFace.Code -> titleStyle.fontSize.value.toDouble()
        }
        if (!titleFontSize.isFinite() || titleFontSize <= 0.0) return null
        return (BlueprintLegibleText / titleFontSize).coerceIn(0.78, 1.0)
    }

    override fun pinKey(i: Int, x: Float, y: Float) =
        if (sizeOnly) portAt(x, y)?.takeIf { it.first.id == cards[i].id }?.second?.key else pin(i, x, y)?.key

    private fun pin(i: Int, x: Float, y: Float): Pin? {
        val card = cards[i]; val look = looks.getOrNull(i) ?: return null
        if (paints.getOrNull(i) == null) return null
        val oneSided = card.pins.all { it.provides } || card.pins.none { it.provides }
        val half = BlueprintEngine.RowHeight / 2
        return card.pins.indices.firstOrNull { k -> val pin = card.pins[k]
            look.pins.getOrNull(k) != null && y - card.y - pin.y in -half..<half &&
                if (look.rows.any { it.id == pin.key && (it.onClick != null || card.pins.count { other -> other.key == pin.key } < 2) }) {
                    if (pin.provides) x - card.x >= card.width - BlueprintEngine.RowHeight else x - card.x < BlueprintEngine.RowHeight
                } else (oneSided || (x - card.x >= card.width / 2) == pin.provides)
        }?.let(card.pins::get)
    }

    override fun shown(i: Int) = looks.getOrNull(i) != null && !cover.hides(i)

    override fun prints(i: Int) = !cover.touches(i)

    /** A size-only map keeps each wire's own strength at every zoom, and hides wires to cards that lie covered. */
    private fun steadyPen(link: Link, style: LinkStyle, pen: SurfaceGraphPen): Boolean {
        if (style.color.alpha <= 0f || style.alpha <= 0f) return false
        val from = cardOf(link.from)
        val to = cardOf(link.to)
        if (from >= 0 && cover.touches(from) || to >= 0 && cover.touches(to)) return false
        pen.rgb = style.color.toArgb()
        pen.alpha = (style.alpha * style.color.alpha).coerceIn(0f, 1f)
        pen.width = style.width
        pen.lifted = style.lifted
        pen.lead = style.lifted
        pen.flowing = style.flowing
        pen.corner = RouteOptions.Corner.toFloat()
        pen.gap = if (!style.cased) 0 else (if (link.cross && link.part == LinkPart.Trunk) canvas else gapColor).toArgb()
        pen.open = style.open
        pen.point(style.head, link)
        (style.dash ?: style.encoding?.effectiveDash())?.let { (on, off) -> pen.on = on; pen.off = off }
        return true
    }

    override fun pen(i: Int, pen: SurfaceGraphPen): Boolean {
        val style = styles[i]; meshStyles[i] = style
        if (sizeOnly) return steadyPen(links[i], style, pen)
        val baseAlpha = (style.alpha * style.color.alpha).coerceIn(0f, 1f)
        if (baseAlpha <= 0f) return false
        val focused = selected != null || highlight.isNotEmpty() || aside.isNotEmpty()
        val isFocused = isFocusedLink(i)
        val encoded = style.encoding
        val preserveContrast = style.preserveContrast || encoded != null
        val resting = !focused && !style.lifted && !style.flowing && !preserveContrast && baseAlpha <= 0.65f
        val quietRestingCap = if (contrast.isLight) QuietRestingLinkAlphaLight else QuietRestingLinkAlphaDark
        val effectiveAlpha = when {
            style.muted -> baseAlpha
            preserveContrast -> max(baseAlpha, 0.88f)
            style.lifted -> baseAlpha
            isFocused -> max(baseAlpha, 0.94f)
            focused -> min(baseAlpha, contrast.focusedMutedLinkAlpha)
            resting && focusLabels -> min(baseAlpha, if (level == 0) QuietMacroRestingLinkAlpha else quietRestingCap)
            resting && level == 0 -> min(baseAlpha, MacroRestingLinkAlpha)
            resting && level == 1 -> min(baseAlpha, if (contrast.isLight) 0.10f else 0.13f)
            resting -> min(baseAlpha, contrast.restingLinkAlpha)
            else -> baseAlpha
        }
        val baseWidth = encoded?.screenWidthDp ?: style.width
        val effectiveWidth = when {
            isFocused -> max(baseWidth, 2.2f)
            resting && focusLabels -> min(baseWidth, 1.25f)
            resting -> min(baseWidth, 1.35f)
            else -> baseWidth
        }
        pen.rgb = style.color.toArgb()
        pen.alpha = effectiveAlpha
        pen.width = effectiveWidth
        pen.flowing = style.flowing
        pen.head = if (isFocused || !focusLabels) 10f else 7f
        pen.lead = if (focusLabels) isFocused else effectiveAlpha >= .88f
        pen.lifted = isFocused
        pen.steady = style.lifted || style.muted
        style.glow?.let { if (isFocused || !focused) { pen.glow = it.toArgb(); pen.glowWidth = style.glowWidth } }
        (style.dash ?: encoded?.effectiveDash())?.let { (on, off) -> pen.on = on; pen.off = off }
        return true
    }

    /** Gives a wire an arrowhead that ends where the port at its end begins, or at the card when it has no port there. */
    private fun SurfaceGraphPen.point(head: Float, link: Link) {
        if (head <= 0f) return
        this.head = head
        headFloor = ArrowFloor
        headBack = if (link.toPort == null) 0f else (presentation?.portHeight ?: GraphPresentation.PortHeight).toFloat() / 2
    }

    override fun hover(i: Int, pen: SurfaceGraphPen) {
        if (!sizeOnly) return hover(pen)
        if (pen.alpha <= 0f) return
        pen.width += 0.5f
        val light = styles[i].light
        pen.alpha = light?.strength ?: WireStrength.Focused
        if (light == null) return
        val leaves = hoveredCard.takeIf { it >= 0 }?.let { wireLeaves(i, cards[it].id) }
        if (leaves != null) pen.rgb = (if (leaves) light.leaving else light.arriving).toArgb()
        if (links[i].reachesLast) pen.point(light.head, links[i])
    }

    override fun hover(pen: SurfaceGraphPen) {
        val baseAlpha = pen.alpha
        super.hover(pen)
        pen.alpha = if (pen.steady || baseAlpha <= 0f) baseAlpha else max(baseAlpha, 0.92f)
    }

    private fun paintSummaryPlateBody(
        i: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        fringe: Float,
        tolerance: Float,
        look: BlueprintFrameLook,
    ) {
        val fw = x1 - x0
        val fh = y1 - y0
        val members = frameMembers[i]
        var allDimmed = true
        var anySelected = look.selected
        var anyHighlighted = false
        var firstTone: Color? = null
        var memberGlow: Color? = null
        for (memberIdx in members) {
            if (!shown(memberIdx)) continue
            if (!isCardDimmed(memberIdx)) allDimmed = false
            val cardLook = looks.getOrNull(memberIdx)
            if (cardLook != null) {
                if (firstTone == null) firstTone = cardLook.tone
                if (cardLook.selected || cards[memberIdx].id == selected) anySelected = true
                if (cardLook.outline != null) anyHighlighted = true
            }
            if (memberGlow == null) memberGlow = glows.getOrNull(memberIdx)
        }
        val tone = look.accentBar ?: look.lit ?: firstTone ?: accent
        val radius = min(SummaryPlateRadius, min(fw, fh) / 2f)
        if (memberGlow != null && !allDimmed) {
            val haloHalf = 2.0f
            stroker.roundRect(x0 - haloHalf, y0 - haloHalf, x1 + haloHalf, y1 + haloHalf, radius + haloHalf, tolerance)
            stroker.outline(solid, haloHalf, fringe, memberGlow.toArgb(), if (contrast.isLight) 0.20f else 0.28f)
        }
        val plateFill = lerp(colors.card, tone, if (allDimmed) 0.03f else if (contrast.isLight) 0.05f else 0.10f)
            .copy(alpha = if (allDimmed) 0.86f else 0.98f)
        stroker.roundRect(x0, y0, x1, y1, radius, tolerance)
        stroker.fill(solid, fringe, plateFill.toArgb(), min(fw, fh))
        val spineWidth = min(summaryPlateSpineWidth(contrast.isLight), fw * 0.25f)
        val spineColor = tone.copy(alpha = if (allDimmed) 0.34f else 0.96f)
        stroker.roundRect(
            x0 + 0.5f,
            y0 + 1.0f,
            x0 + 0.5f + spineWidth,
            y1 - 1.0f,
            min(spineWidth * 0.5f, radius),
            tolerance,
        )
        stroker.fill(solid, fringe, spineColor.toArgb(), min(spineWidth, fh))
        val borderColor = when {
            anySelected -> accent
            anyHighlighted -> accent
            else -> tone
        }
        val borderAlpha = when {
            anySelected -> 0.98f
            anyHighlighted -> 0.90f
            allDimmed -> if (contrast.isLight) 0.20f else 0.28f
            else -> if (contrast.isLight) BlueprintContrast.LightSummaryPlateBorderAlpha else BlueprintContrast.DarkSummaryPlateBorderAlpha
        }
        val borderHalf = (if (anySelected) 2.0f else if (anyHighlighted) 1.5f else if (contrast.isLight) 1.1f else 1.3f) / 2f
        stroker.roundRect(x0, y0, x1, y1, radius, tolerance)
        stroker.outline(solid, borderHalf, fringe, borderColor.toArgb(), borderAlpha)
    }

    override fun body(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {
        val look = frameLooks.getOrNull(i) ?: return
        val frame = frames[i]
        val fw = x1 - x0
        val fh = y1 - y0
        if (isSummaryPlateActiveAt(i, z)) {
            paintSummaryPlateBody(i, x0, y0, x1, y1, fringe, tolerance, look)
            return
        }
        val nested = frame.parent != null
        val isMuted = frames[i].muted || look.muted
        val edge = if (look.selected) accent else look.lit
        stroker.roundRect(x0, y0, x1, y1, MachineSignal.Radius.panel.value * z, tolerance)
        if (nested) {
            val tintWeight = when {
                isMuted -> if (contrast.isLight) 0.06f else 0.10f
                level == 0 -> if (contrast.isLight) 0.14f else 0.20f
                else -> if (contrast.isLight) 0.11f else 0.18f
            }
            val fillColor = edge?.let { lerp(colors.surfaceAlt, it, tintWeight) } ?: colors.surfaceAlt
            val fillAlpha = when {
                isMuted -> if (contrast.isLight) 0.80f else 0.78f
                level == 0 -> if (contrast.isLight) 0.86f else 0.88f
                else -> if (contrast.isLight) 0.92f else 0.92f
            }
            stroker.fill(solid, fringe, fillColor.copy(alpha = fillAlpha).toArgb(), min(fw, fh))
            val borderColor = when {
                look.selected -> accent
                isMuted -> lerp(contrast.frameOutlineColor, edge ?: contrast.frameOutlineColor, 0.55f)
                edge != null -> edge
                else -> contrast.frameOutlineColor
            }
            val outlineAlpha = when {
                look.selected -> 0.98f
                isMuted -> if (contrast.isLight) 0.62f else 0.56f
                level == 0 -> if (contrast.isLight) 0.56f else 0.58f
                else -> if (contrast.isLight) 0.84f else 0.86f
            }
            val strokePx = max(
                (if (look.selected) 2.2f else if (level == 0) 1.35f else 1.85f) * z,
                if (level == 0) 0.95f else 1.35f,
            )
            stroker.outline(solid, strokePx / 2f, fringe, borderColor.toArgb(), outlineAlpha)
            return
        }
        val fillAlpha = when {
            isMuted -> if (contrast.isLight) BlueprintContrast.LightFrameMutedFillAlpha else BlueprintContrast.DarkFrameMutedFillAlpha
            else -> if (contrast.isLight) BlueprintContrast.LightFrameFillAlpha else BlueprintContrast.DarkFrameFillAlpha
        }
        val frameTint = if (contrast.isLight) OverviewTint else OverviewTint * 0.85f
        stroker.fill(solid, fringe, (look.lit?.let { lerp(colors.surface, it, frameTint) } ?: colors.surface).copy(alpha = fillAlpha).toArgb(), min(fw, fh))
        val outlineAlpha = when {
            look.selected -> .96f
            level == 0 && edge != null -> if (contrast.isLight) .48f else .52f
            edge != null -> if (contrast.isLight) .78f else .76f
            else -> if (contrast.isLight) BlueprintContrast.LightFrameOutlineAlpha else BlueprintContrast.DarkFrameOutlineAlpha
        }
        val strokePx = max(
            (if (look.selected) 1.8f else if (level == 0) 1.15f else if (edge != null) 1.45f else 1.15f) * z,
            if (level == 0) 0.85f else 1.0f,
        )
        stroker.outline(solid, strokePx / 2f, fringe, (edge ?: contrast.frameOutlineColor).toArgb(), outlineAlpha)
    }

    override fun face(i: Int, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, fringe: Float, tolerance: Float) {
        val look = looks.getOrNull(i) ?: return
        (tiered?.box ?: sculpted?.box)?.let { box ->
            box.place(x0, y0, x1, y1)
            box.scale(z, fringe)
            box.strength = if (anyDim && isCardDimmed(i)) QuietCards else 1f
            val chosen = look.copy(selected = look.selected || cards[i].id == selected)
            val port = hoveredPort?.takeIf { hoveredCard == i }
            val lit = cards[i].pins.firstOrNull { it.key == port }
            tiered?.draw(solid, cards[i], chosen, tier, lit, cover.touches(i))
                ?: sculpted?.draw(solid, cards[i], chosen, lit, cover.touches(i))
            return
        }
        if (isCardSuppressedBySummaryPlate(i, z)) return
        val faded = isCardDimmed(i)
        val inNestedSource = mapDetail && nestedFrame(i) >= 0
        stroker.roundRect(x0, y0, x1, y1, cardRadius * z, tolerance)
        val tintStrength = if (inNestedSource) contrast.overviewCardTint * 0.62f else contrast.overviewCardTint
        val fill = lerp(look.fill ?: colors.card, look.tone, tintStrength)
        stroker.fill(solid, fringe, lerp(colors.card, fill, if (faded) FadedTint else 1f).toArgb(), min(x1 - x0, y1 - y0))
        val borderAlpha = when {
            look.selected -> 0.98f
            look.outline != null -> 0.90f
            faded -> if (contrast.isLight) 0.14f else 0.22f
            inNestedSource -> if (contrast.isLight) BlueprintContrast.LightNestedCardBorderAlpha else BlueprintContrast.DarkNestedCardBorderAlpha
            else -> if (contrast.isLight) BlueprintContrast.LightRestingCardBorderAlpha else BlueprintContrast.DarkRestingCardBorderAlpha
        }
        val strokeHalf = if (look.selected || look.outline != null) max(z * 0.75f, 0.85f) else max(z * 0.55f, 0.65f)
        stroker.outline(solid, strokeHalf, fringe, (look.outline ?: look.tone).toArgb(), borderAlpha)
    }

    override fun cardId(i: Int) = cards[i].id

    override fun endTitle(i: Int, to: Boolean) = cardOf(if (to) links[i].to else links[i].from).takeIf { it >= 0 }?.let { c ->
        (if (mapLayers) nestedFrame(c) else -1).takeIf { it >= 0 }?.let { frames[it].label } ?: looks.getOrNull(c)?.title
    }

    override fun headerKey(i: Int): Any? = when {
        !zoom.isNaN() && zoom < headerZoom -> null
        isSummaryPlateActiveAt(i, activeZoom()) -> null
        else -> framePaintKeys.getOrNull(i)
    }

    private fun cardMarks(look: BlueprintCardLook, room: Float, meta: TextUnit = MachineSignal.Type.label): List<Pair<BlueprintMark, Measured>> {
        val ordered = look.marks.distinct().sortedBy { it.kind != BlueprintMark.Kind.Badge }
        val controls = ordered.filter { it in look.markContent }
        val marks = if (look.markContent.isEmpty()) ordered else controls + ordered.filterNot { it in look.markContent }.take(1)
        var remaining = room
        return marks.mapNotNull { mark ->
            val measured = measureMark(mark, meta)
            if (measured.width > remaining) null else {
                remaining -= measured.width + 6f
                mark to measured
            }
        }
    }

    override fun DrawScope.header(i: Int, key: Any, x: Float, y: Float) = drawHeader(frames[i], key as BlueprintFrameLook, x, y)

    override fun pill(label: String, color: Color): GraphicsLayer {
        val text = measurer.measure(label, type.label(contrast.pillInk(color)), maxLines = 1)
        val w = text.size.width + 16f; val h = text.size.height + 6f
        val border = lerp(contrast.pillBorderColor, color, 0.42f)
        return graphics.createGraphicsLayer().also { layer ->
            layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(w).toInt(), ceil(h).toInt())) {
                drawRoundRect(contrast.pillSurfaceColor, Offset.Zero, Size(w, h), CornerRadius(h / 2))
                drawRoundRect(border, Offset(.5f, .5f), Size(w - 1f, h - 1f), CornerRadius(h / 2 - .5f), style = Stroke(1f))
                paint(text, 8f, 3f)
            }
        }
    }

    override fun chip(label: String, color: Color): GraphicsLayer {
        val ink = contrast.contrastInk(color, colors)
        val text = measurer.measure(label, type.style(11.sp, ink, weight = FontWeight.SemiBold), TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = 180))
        val w = text.size.width + 18f; val h = text.size.height + 8f
        return graphics.createGraphicsLayer().also { layer ->
            layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(w).toInt(), ceil(h + 2f).toInt())) {
                drawRoundRect(contrast.shadowColor, Offset(0f, 1.5f), Size(w, h), CornerRadius(h / 2))
                drawRoundRect(chipFill(color), Offset.Zero, Size(w, h), CornerRadius(h / 2))
                paint(text, 9f, 4f)
            }
        }
    }

    /** Where titles are painted at every zoom, an area's name can lie over them, so its plate lets nothing through. */
    private val plateColor = (if (contrast.isLight) colors.surface else colors.raised).copy(alpha = if (zoomChangesSizeOnly) 1f else .95f)
    private val plateCorner = CornerRadius(MachineSignal.Radius.panel.value)

    override fun banner(i: Int, own: Float, free: Float, zoom: Double, compact: Boolean): GraphicsLayer? {
        val frame = frames.getOrNull(i)?.takeIf { it.label.isNotBlank() } ?: return null
        val look = frameLooks.getOrNull(i) ?: return null
        if (fixedFrameLabels) {
            val plate = plate(i, frame)
            fun whole(captions: Int) = plate.headers[captions] ?: frameHeader(frame.copy(width = PlateRoom), look, PlateHeight, captions).also { plate.headers[captions] = it }
            val spare = own - whole(0).extent - 8f
            val captions = if (spare <= 0f || plate.entries.isEmpty()) 0 else (plate.widths ?: FloatArray(plate.entries.size) {
                measure(caption(plate.entries, it + 1), headerStyles[2], PlateRoom.toFloat()).size.width.toFloat()
            }.also { plate.widths = it }).indexOfLast { it <= spare } + 1
            val room = max(max(own, free), PlateFloor)
            val fits = whole(captions).extent <= room
            val tight = if (fits) 0f else floor(room / 8f) * 8f
            return bannerLayer(i, listOf(framePaintKeys[i], frame.label, tight, captions)) { layer ->
                val header = if (fits) whole(captions) else frameHeader(frame.copy(width = tight.toDouble()), look, PlateHeight, 0)
                val shown = if (fits) header.extent else min(header.extent, tight)
                plateHeaders[i] = header
                layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(shown).toInt(), ceil(PlateHeight).toInt())) {
                    drawRoundRect(plateColor, Offset.Zero, Size(shown, PlateHeight), plateCorner)
                    drawRect(look.lit ?: accent, Offset.Zero, Size(3f, PlateHeight))
                    drawHeader(header, 0f, 0f, PlateHeight, look)
                }
            }
        }
        val width = free
        val count = if (compact) "" else look.count
        val whole = retained(areaLabels, Triple(frame.label, count, Int.MAX_VALUE)) { areaText(frame.label, count, Int.MAX_VALUE) }
        val natural = max(whole.first.size.width, whole.second?.size?.width ?: 0) + 22f
        val shown = if (natural <= width) natural else max(48f, floor(width / 8f) * 8f)
        val (label, tally) = if (natural <= width) whole else retained(areaLabels, Triple(frame.label, count, shown.toInt())) {
            areaText(frame.label, count, (shown - 22f).toInt().coerceAtLeast(1))
        }
        val height = if (tally == null) 30f else 50f
        return bannerLayer(i, listOf(framePaintKeys[i], frame.label, shown, compact)) { layer ->
            layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(shown).toInt(), ceil(height).toInt())) {
                drawRoundRect(plateColor, Offset.Zero, Size(shown, height), plateCorner)
                drawRect(look.lit ?: accent, Offset.Zero, Size(3f, height))
                clipRect(0f, 0f, floor(shown - 6f), height) {
                    paint(label, 11f, 6f)
                    tally?.let { paint(it, 11f, 29f) }
                }
            }
        }
    }

    override fun docks(view: Size): Boolean = docksAlways || view.width < options.dockBelow.value

    /** A docked name keeps clear of its frame by a share of its own letters, so that it sits alike at every size. */
    override fun dockInset(i: Int, z: Float): Float = max(DockInset, dockedLetters(i, z) * DockedClear)

    /** Height of the letters of a docked name. They follow the room above the area's first card, within reason. */
    private fun dockedLetters(f: Int, z: Float): Float =
        (floor(headroom(f) * z * DockedShare * 2) / 2).coerceIn(GraphPresentation.TextFloor.toFloat(), DockedLetters)

    /** The style of a docked name: [letters] tall, or smaller where that puts all of it on one line. */
    private fun dockedStyle(name: String, letters: Float, room: Float): TextStyle {
        fun sized(size: Float) = type.style(size.sp, colors.textStrong, weight = FontWeight.SemiBold)
        val wide = measure(name, sized(letters), PlateRoom.toFloat()).size.width
        if (wide <= room) return sized(letters)
        return sized((letters * room / wide).coerceIn(GraphPresentation.TextFloor.toFloat(), letters))
    }

    /** Whether the full plate of a name would reach past a narrow area. It then goes without its bar and wide margins. */
    private fun isTight(name: String, own: Float): Boolean {
        if (own >= DockedTight) return false
        val smallest = type.style(GraphPresentation.TextFloor.sp, colors.textStrong, weight = FontWeight.SemiBold)
        return DockInset * 4 + DockedMark + wordRoom(name, smallest) > own
    }

    /** The room a docked name needs so that it breaks between words only. */
    private fun wordRoom(name: String, style: TextStyle): Float =
        name.split(WhitespacePattern).maxOf { measure(it, style, PlateRoom.toFloat()).size.width }.toFloat()

    /**
     * The name of an area inside its own frame. It lies on the area itself, without a plate of its own, as long as the
     * area keeps the room above its cards free. Its count follows on the same line where the frame has room for both.
     * A name held at the edge of the view is smaller, because it lies over the cards of its area.
     */
    override fun dockedBanner(i: Int, own: Float, free: Float, zoom: Double, pinned: Boolean): GraphicsLayer? {
        val frame = frames.getOrNull(i)?.takeIf { it.label.isNotBlank() } ?: return null
        val look = frameLooks.getOrNull(i) ?: return null
        val z = zoom.toFloat()
        val letters = dockedLetters(i, z).let { if (pinned) min(it, PinnedLetters) else it }
        val clear = dockInset(i, z)
        fun room(width: Float) = (floor((width - clear * 2) / 8f) * 8f).coerceIn(DockedRoom, PlateRoom.toFloat())
        val inside = room(own)
        val room = max(inside, room(free))
        val plated = pinned || headroom(i) * z < letters * DockedLine + clear
        val tight = plated && isTight(frame.label, own)
        return bannerLayer(i, listOf(framePaintKeys[i], frame.label, letters, inside, room, plated, tight)) { layer ->
            val inset = if (tight) DockInset else if (plated) DockInset * 2 else 0f
            val left = inset + if (tight) 0f else DockedMark
            val style = dockedStyle(frame.label, letters, room - left - inset)
            val name = measure(frame.label, style, max(room - left - inset, wordRoom(frame.label, style)), DockedLines)
            val count = measure(look.count, type.style((letters * DockedCount).coerceAtLeast(11f).sp, colors.textMuted), room)
                .takeIf { look.count.isNotBlank() && name.lineCount == 1 && left + name.size.width + DockedGap + it.size.width + inset <= inside }
            val wide = left + name.size.width + (count?.let { DockedGap + it.size.width } ?: 0f) + inset
            val tall = name.size.height + if (plated) DockInset else 0f
            layer.record(unit, LayoutDirection.Ltr, IntSize(ceil(wide).toInt(), ceil(tall).toInt())) {
                if (plated) {
                    drawRoundRect(plateColor, Offset.Zero, Size(wide, tall), plateCorner)
                    if (!contrast.isLight) {
                        drawRoundRect(colors.line.copy(alpha = 0.78f), Offset(.5f, .5f), Size(wide - 1f, tall - 1f), plateCorner, style = Stroke(1f))
                    }
                }
                val top = (tall - name.size.height) / 2
                val rise = name.size.height * 0.2f
                if (!tight) drawRoundRect(look.lit ?: accent, Offset(inset, top + rise), Size(DockedBar, name.size.height - rise * 2), CornerRadius(DockedBar / 2))
                paint(name, left, top)
                count?.let { paint(it, left + name.size.width + DockedGap, top + name.firstBaseline - it.firstBaseline) }
            }
        }
    }

    override fun bannerLift(height: Float, z: Float, clear: Boolean) = if (clear || level > 0) -height - 2f else super.bannerLift(height, z, clear)

    private val cardLabelStyle = type.style(11.5.sp, colors.textStrong, weight = FontWeight.SemiBold)
    private val inCardLabelStyles = arrayOf(
        type.style(12.5.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = 15.5.sp),
        type.style(11.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = 13.5.sp),
        type.style(9.5.sp, colors.textStrong, weight = FontWeight.Medium).copy(lineHeight = 11.5.sp),
    )
    private val inCardLabelDimStyles = arrayOf(
        type.style(12.5.sp, colors.textStrong.copy(alpha = quietInk), weight = FontWeight.SemiBold).copy(lineHeight = 15.5.sp),
        type.style(11.sp, colors.textStrong.copy(alpha = quietInk), weight = FontWeight.SemiBold).copy(lineHeight = 13.5.sp),
        type.style(9.5.sp, colors.textStrong.copy(alpha = quietInk), weight = FontWeight.Medium).copy(lineHeight = 11.5.sp),
    )
    private val summaryKickerStyle = type.style(10.sp, colors.textMuted, mono = false, weight = FontWeight.Medium)
    private val summaryKickerDimStyle = type.style(10.sp, colors.textMuted.copy(alpha = quietInk), mono = false, weight = FontWeight.Medium)
    private val summaryPartTagStyle = type.style(9.sp, colors.textStrong, mono = true, weight = FontWeight.SemiBold)
    private val summaryPartTagDimStyle = type.style(9.sp, colors.textStrong.copy(alpha = quietInk), mono = true, weight = FontWeight.SemiBold)
    private val summaryLineStyle = type.style(10.5.sp, colors.text, weight = FontWeight.Normal).copy(lineHeight = 13.5.sp)
    private val summaryLineDimStyle = type.style(10.5.sp, colors.text.copy(alpha = quietInk), weight = FontWeight.Normal).copy(lineHeight = 13.5.sp)
    private val compactTitleStyles = arrayOf(
        type.style(9.5.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = 11.2.sp),
        type.style(8.75.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = 10.2.sp),
    )
    private data class CompactTitleKey(val title: String, val widthBucket: Int, val styleIdx: Int, val maxLines: Int)
    private val compactTitleTexts = LinkedHashMap<CompactTitleKey, TextLayoutResult>()
    private data class InCardLabelKey(val title: String, val widthBucket: Int, val styleIndex: Int, val maxLines: Int, val dimmed: Boolean)
    private data class SummaryTextKey(val text: String, val widthBucket: Int, val kicker: Boolean, val dimmed: Boolean)
    private val summaryTexts = LinkedHashMap<SummaryTextKey, TextLayoutResult>()
    private val titledStyles = TitledFontSizes.map { size ->
        type.style(size.sp, colors.textStrong, weight = FontWeight.SemiBold).copy(lineHeight = (size * 1.18f).sp)
    }
    private val titledStyle = titledStyles.first()
    private val titledBadgeStyle = type.style(12.5.sp, colors.textMuted, weight = FontWeight.Medium)
    private val cardLabelTexts = LinkedHashMap<String, TextLayoutResult>()
    private val inCardLabelTexts = LinkedHashMap<InCardLabelKey, TextLayoutResult>()
    private val cardLabelsPlaced = ArrayList<Rect>()
    private val cardLabelIndices = HashSet<Int>()
    private val inCardTruncated = HashSet<Int>()
    private var cardLabelOrder = IntArray(0)
    private var cardLabelRank = IntArray(0)
    private var cardLabelOrderOf: Array<Card>? = null
    private var cardLabelLinksOf: List<Link>? = null
    private var clusterOrder = IntArray(0)
    private var clusterOrderOf: List<Frame>? = null
    private var framedCardsOf: Array<Card>? = null
    private var cardInNamedFrame = BooleanArray(0)
    private val visibleCardLabelScratch = ArrayList<Int>()
    private val cardLabelFramesNamed = HashSet<Int>()
    private var nestedOf: Array<Card>? = null
    private var nested = IntArray(0)
    private var frameCacheFrames: List<Frame>? = null
    private var frameCacheCards: Array<Card>? = null
    private var frameMembers: Array<IntArray> = emptyArray()
    private var frameNestedCandidate = BooleanArray(0)

    /** For each frame, the clear height above its first card. For each card, the smallest named frame it lies in. */
    private var frameHeadroom = FloatArray(0)
    private var cardArea = IntArray(0)
    private var summarizedFrameFlags = BooleanArray(0)
    private var summarizedFramesPopulated = false
    private var seenCardStamps = IntArray(0)
    private var seenCardTick = 0
    private val activeBannerScratch = ArrayList<Rect>()

    private fun ensureFrameMemberCache() {
        if (frameCacheFrames === frames && frameCacheCards === cards) return
        frameCacheFrames = frames
        frameCacheCards = cards
        frameMembers = Array(frames.size) { f ->
            val nodes = frames[f].nodes
            if (nodes.isEmpty()) IntArray(0) else {
                val buf = IntArray(nodes.size)
                var count = 0
                for (id in nodes) {
                    val slot = cardSlots[id]
                    if (slot != null) buf[count++] = slot
                }
                if (count == buf.size) buf else buf.copyOf(count)
            }
        }
        frameNestedCandidate = BooleanArray(frames.size) { f ->
            val frame = frames[f]
            frame.parent != null && frame.label.isNotBlank() && frameMembers[f].isNotEmpty()
        }
        if (summarizedFrameFlags.size != frames.size) {
            summarizedFrameFlags = BooleanArray(frames.size)
        } else {
            summarizedFrameFlags.fill(false)
        }
        summarizedFramesPopulated = false
        frameHeadroom = sharedHeadroom()
        cardArea = IntArray(cards.size) { -1 }
        frames.indices.filter { frames[it].label.isNotBlank() }.sortedByDescending { frames[it].width * frames[it].height }
            .forEach { f -> frameMembers[f].forEach { cardArea[it] = f } }
    }

    /**
     * The room each area keeps above the first card or area inside it. Areas in one row share the least of it, so that
     * their names come out in one size.
     */
    private fun sharedHeadroom(): FloatArray {
        val nested = HashMap<String, Double>()
        frames.forEach { frame -> frame.parent?.let { nested[it] = min(frame.y, nested[it] ?: frame.y) } }
        val rows = HashMap<Double, Float>()
        frames.forEachIndexed { f, frame ->
            val card = frameMembers[f].minOfOrNull { cards[it].y } ?: return@forEachIndexed
            val own = (min(card, nested[frame.key] ?: card) - frame.y).toFloat().coerceAtLeast(0f)
            rows[frame.y] = min(own, rows[frame.y] ?: own)
        }
        return FloatArray(frames.size) { f -> if (frameMembers[f].isEmpty()) 0f else rows[frames[f].y] ?: 0f }
    }

    private fun headroom(f: Int): Float {
        ensureFrameMemberCache()
        return frameHeadroom.getOrElse(f) { 0f }
    }

    private fun areaOf(i: Int): Int? {
        ensureFrameMemberCache()
        return cardArea.getOrNull(i)?.takeIf { it >= 0 }
    }

    private fun isSummaryPlateCandidate(f: Int): Boolean {
        ensureFrameMemberCache()
        if (!frameNestedCandidate.getOrElse(f) { false }) return false
        val members = frameMembers[f]
        for (memberIdx in members) {
            if (shown(memberIdx)) return true
        }
        return false
    }

    private fun isSummaryPlateHitEligible(f: Int): Boolean {
        if (!isSummaryPlateCandidate(f)) return false
        return !summarizedFramesPopulated || summarizedFrameFlags.getOrElse(f) { false }
    }

    private fun isCardInNamedFrame(i: Int): Boolean {
        if (framedCardsOf !== cards) {
            val flags = BooleanArray(cards.size)
            frames.forEach { frame ->
                if (frame.label.isNotBlank()) {
                    frame.nodes.forEach { id -> cardSlots[id]?.let { flags[it] = true } }
                }
            }
            cardInNamedFrame = flags
            framedCardsOf = cards
        }
        return cardInNamedFrame.getOrElse(i) { false }
    }

    private fun nestedFrame(i: Int): Int {
        if (nestedOf !== cards) {
            val owner = IntArray(cards.size) { -1 }
            val index = HashMap<String, Int>(cards.size * 2).also { map -> cards.forEachIndexed { k, card -> map[card.id] = k } }
            frames.indices.filter { frames[it].parent != null && frames[it].label.isNotBlank() }
                .sortedByDescending { frames[it].width * frames[it].height }
                .forEach { f -> frames[f].nodes.forEach { id -> index[id]?.let { owner[it] = f } } }
            nested = owner
            nestedOf = cards
        }
        return nested.getOrElse(i) { -1 }
    }

    private fun sculptPalette() = SculptPalette(
        colors.card, colors.canvas, contrast.frameOutlineColor, colors.controlAccent, contrast.shadowColor, contrast.isLight,
    )

    private fun sculptInk() = SculptInk(colors.textStrong, colors.textMuted, colors.line, colors.controlAccent)

    private fun sculptedCards() = SculptedCards(stroker, sculptPalette(), sculptInk(), type, ::measure)

    private fun sculptedPlates() = SculptedPlates(stroker, sculptPalette(), sculptInk(), type, ::measure) { vector, at, side, tone ->
        icon(vector).draw(this, at.x, at.y, side, tone)
    }

    /** Writes on every plate or page in view. Tiles seen from afar are named by landmarks instead. */
    private fun DrawScope.plateWords(plates: SculptedPlates, camera: Viewport) {
        cardLabelsPlaced.clear()
        paintedTitles.clear()
        plates.shelf.begin(moves = moving)
        if (tier == BlueprintTier.Overview) return
        val z = camera.zoom.toFloat()
        val left = -camera.x.toFloat() / z
        val top = -camera.y.toFloat() / z
        plates.box.scale(z, 1f)
        val stack = plates.stack(z, tier)
        forEachVisibleCard(left, top, left + viewport.width / z, top + viewport.height / z) { i ->
            if (shown(i)) uncovered(cover.over(i), camera) { plateWords(plates, i, camera, stack) }
        }
        if (plates.shelf.late) later(RepaintReason.DeferredLabel)
    }

    /** Draws what is left to see of a card that lies under the opened cards [over] it. */
    private fun DrawScope.uncovered(over: List<Int>, camera: Viewport, draw: DrawScope.() -> Unit) {
        if (over.isEmpty()) return draw()
        val top = screenBox(over.first(), camera)
        clipRect(top.left, top.top, top.right, top.bottom, ClipOp.Difference) { uncovered(over.drop(1), camera, draw) }
    }

    private fun DrawScope.plateWords(plates: SculptedPlates, i: Int, camera: Viewport, stack: PlateStack) {
        val look = looks[i] ?: return
        screenBox(i, camera).let { plates.box.place(it.left, it.top, it.right, it.bottom) }
        val strength = if (isCardDimmed(i) && !matters(i)) quietInk else 1f
        val seen = Rect(Offset.Zero, viewport)
        val title = with(plates.print) { draw(look, plates.box, stack, seen, strength) } ?: return
        if (cover.over(i).any { screenBox(it, camera).overlaps(title.box) }) return
        cardLabelsPlaced += title.box
        paintedTitles += PaintedTitle(cards[i].id, look.title, title.box, title.size.toDouble(), strength)
    }

    /** Names the cards that matter now, then the most prominent ones for which there is room. */
    private fun DrawScope.plateLandmarks(plates: SculptedPlates, camera: Viewport) {
        landmarkSpots.clear()
        if (tier != BlueprintTier.Overview) return
        val z = camera.zoom.toFloat()
        val origin = Offset(camera.x.toFloat(), camera.y.toFloat())
        val chosen = setOfNotNull(cardSlots[selected], hoveredCard.takeIf { it >= 0 })
        val asked = (chosen + highlight.mapNotNull(cardSlots::get).sorted() + chosen.flatMap(::neighbours)).filter(::shown)
        val planned = plates.landmarks.plan(z to lookRevision) { prominent().map { landmarkSite(it, z) } }
        val labels = asked.distinct().take(LandmarkLimit).mapNotNull { plates.landmarks.only(landmarkSite(it, z)) } + planned
        for (label in labels) {
            val i = label.site.card
            val box = label.box.translate(origin)
            if (!box.overlaps(Rect(Offset.Zero, viewport)) || landmarkSpots.any { it.first == i }) continue
            if (i !in chosen && !isFree(box)) continue
            val strength = if (isCardDimmed(i) && i !in asked) quietInk else 1f
            with(plates.landmarks) { draw(label, origin, i in chosen, strength) }
            landmarkSpots += i to box
            cardLabelsPlaced += box
            paintedTitles += PaintedTitle(cards[i].id, label.site.title, box, GraphPresentation.TextFloor, strength)
        }
        if (plates.shelf.late) later(RepaintReason.DeferredLabel)
    }

    private fun prominent(): List<Int> = cards.indices
        .filter { shown(it) && (looks[it]?.plate?.prominence ?: 0) > 0 }
        .sortedByDescending { looks[it]?.plate?.prominence }

    /** The cards at the far ends of the wires that are drawn from card [i]. */
    private fun neighbours(i: Int): List<Int> = touchingLinks(cards[i].id).orEmpty()
        .filter { styles[it].alpha > 0f }
        .flatMap { listOf(links[it].from, links[it].to) }
        .mapNotNull(cardSlots::get)

    private fun landmarkSite(i: Int, z: Float): LandmarkSite {
        val at = i * 4
        val tile = Rect(cardBox[at] * z, cardBox[at + 1] * z, cardBox[at + 2] * z, cardBox[at + 3] * z)
        val look = looks[i]
        return LandmarkSite(i, look?.title.orEmpty(), look?.tone ?: accent, tile, areaOf(i)?.let { landmarkArea(it, z) })
    }

    /** The part of an area that its landmarks may cover: all of it below its docked name. */
    private fun landmarkArea(f: Int, z: Float): Rect {
        val at = f * 4
        val name = dockedLetters(f, z) * DockedLine + dockInset(f, z) * 2
        val top = min(frameBox[at + 1] * z + name, frameBox[at + 3] * z)
        return Rect(frameBox[at] * z, top, frameBox[at + 2] * z, frameBox[at + 3] * z)
    }

    override fun DrawScope.cardTitles(camera: Viewport): Float {
        tiered?.let {
            plateWords(it, camera)
            return 0f
        }
        val sculpt = sculpted ?: return 0f
        val shown = presentation ?: return 0f
        val z = camera.zoom.toFloat()
        val left = -camera.x.toFloat() / z
        val top = -camera.y.toFloat() / z
        cardLabelsPlaced.clear()
        paintedTitles.clear()
        sculpt.titles.begin(moves = moving)
        sculpt.box.scale(z, 1f)
        forEachVisibleCard(left, top, left + viewport.width / z, top + viewport.height / z) { i ->
            if (!shown(i) || cover.touches(i)) return@forEachVisibleCard
            title(sculpt, i, camera)
        }
        if (sculpt.titles.late) later(RepaintReason.DeferredLabel)
        return shown.secondary(SculptSpec.PrintSize)
    }

    private fun DrawScope.title(sculpt: SculptedCards, i: Int, camera: Viewport) {
        val look = looks[i] ?: return
        val z = camera.zoom.toFloat()
        val x = camera.x.toFloat() + cardBox[i * 4] * z
        val y = camera.y.toFloat() + cardBox[i * 4 + 1] * z
        val titleOnly = look.isTitleOnly()
        val rawCardH = cardBox[i * 4 + 3] - cardBox[i * 4 + 1]
        val cardH = if (titleOnly) rawCardH else rawCardH.coerceAtMost(SculptSpec.ClosedHeight)
        sculpt.box.place(x, y, camera.x.toFloat() + cardBox[i * 4 + 2] * z, y + cardH * z)
        val quiet = isCardDimmed(i)
        if (titleOnly && sculpt.box.width < CompactTitleOnlyMaxWidth) {
            if (sculpt.box.width < CompactTitleOnlyHideWidth || sculpt.box.height < CompactTitleOnlyMinHeight) return
            val padX = if (look.shape == dev.shibasis.reaktor.blueprint.BlueprintCardShape.Spine) {
                max(SculptSpec.Spine * z, 2f) + 3.5f
            } else {
                4.5f
            }
            val innerW = (sculpt.box.width - padX - 4f).coerceAtLeast(1f)
            val innerH = (sculpt.box.height - 4f).coerceAtLeast(1f)
            val styleIdx = if (sculpt.box.width >= 76f) 0 else 1
            val style = compactTitleStyles[styleIdx]
            val lineH = style.lineHeight.value
            val maxLines = ((innerH + 1f) / lineH).toInt().coerceIn(1, 3)
            val widthBucket = ((innerW.toInt() / 4) * 4).coerceAtLeast(12)
            val layout = retained(compactTitleTexts, CompactTitleKey(look.title, widthBucket, styleIdx, maxLines)) {
                measurer.measure(look.title, style, TextOverflow.Ellipsis, maxLines = maxLines, constraints = Constraints(maxWidth = widthBucket))
            }
            val alpha = if (matters(i)) 1f else if (quiet) quietInk else 1f
            val top = sculpt.box.top + ((sculpt.box.height - layout.size.height) * 0.5f).coerceAtLeast(2f)
            val left = sculpt.box.left + padX
            clipRect(left, sculpt.box.top + 1f, sculpt.box.right - 3f, sculpt.box.bottom - 1f) {
                if (alpha >= 0.999f) {
                    paint(layout, left, top)
                } else {
                    translate(left, top) {
                        layout.multiParagraph.paint(drawContext.canvas, style.color.copy(alpha = alpha))
                    }
                }
            }
            val placed = Rect(left, top, left + layout.size.width, top + layout.size.height)
            cardLabelsPlaced += placed
            paintedTitles += PaintedTitle(cards[i].id, look.title, placed, style.fontSize.value.toDouble(), alpha)
            return
        }
        val shown = SculptTitles.opacity(sculpt.box.width)
        if (shown <= 0f) return
        val alpha = if (matters(i)) 1f else shown * if (quiet) quietInk else 1f
        val lead = SculptSpec.lead(z, emptyRing = look.ring?.arcs.isNullOrEmpty())
        with(sculpt.titles) { draw(look.title, sculpt.box, lead, alpha, titleOnly = titleOnly) }?.let { placed ->
            val size = max(sculpt.titles.lastFontSize, GraphPresentation.TextFloor)
            cardLabelsPlaced += placed
            paintedTitles += PaintedTitle(cards[i].id, look.title, placed, size, alpha)
        }
        val glyph = (if (look.ring == null) SculptSpec.LoneIconSize else SculptSpec.IconSize) * z
        if (glyph < SculptSpec.IconFloor) return
        val tone = look.tone.copy(alpha = if (quiet) QuietCards else 1f)
        val iconX = x + SculptSpec.RingX * z - glyph / 2
        val iconY = if (titleOnly) sculpt.box.top + sculpt.box.height / 2f - glyph / 2 else y + SculptSpec.RingY * z - glyph / 2
        look.icon?.let { icon(it).draw(this, iconX, iconY, glyph, tone) }
    }

    /** A chosen, highlighted or hovered card keeps its title at full strength. */
    private fun matters(i: Int): Boolean = i == hoveredCard || cards[i].id == selected || cards[i].id in highlight

    /**
     * Names the cards that matter now when they are too small to hold a title. The chosen card always comes first.
     * With none of those, a view that was moved names the card it is centred on.
     */
    private fun DrawScope.landmarks(sculpt: SculptedCards, camera: Viewport) {
        val chosen = listOfNotNull(cardSlots[selected], hoveredCard.takeIf { it >= 0 })
        val listed = chosen + highlight.mapNotNull(cardSlots::get).sorted()
        val wanted = listed.ifEmpty { listOfNotNull(middleCard(camera)) }
        wanted.asSequence().distinct().filter { nameless(it, camera) }.take(LandmarkLimit).forEach { i ->
            val title = looks[i]?.title ?: return@forEach
            val box = screenBox(i, camera)
            val must = highlight.isEmpty() || i in chosen
            val placed = with(sculpt.titles) { landmark(title, box, colors.surface, must, ::isFree) } ?: return@forEach
            cardLabelsPlaced += placed
            paintedTitles += PaintedTitle(cards[i].id, title, placed, GraphPresentation.TextFloor, 1f)
        }
    }

    /** Whether a card is in view and too small to hold its title. */
    private fun nameless(i: Int, camera: Viewport): Boolean {
        if (!shown(i) || !screenBox(i, camera).overlaps(Rect(Offset.Zero, viewport))) return false
        val screenW = cards[i].width.toFloat() * camera.zoom.toFloat()
        val screenH = cards[i].height.toFloat() * camera.zoom.toFloat()
        val titleOnly = looks.getOrNull(i)?.isTitleOnly() == true
        return if (titleOnly) {
            screenW < CompactTitleOnlyHideWidth || screenH < CompactTitleOnlyMinHeight
        } else {
            SculptTitles.opacity(screenW) <= 0f
        }
    }

    private fun screenBox(i: Int, camera: Viewport): Rect {
        val z = camera.zoom.toFloat()
        val x = camera.x.toFloat()
        val y = camera.y.toFloat()
        val at = i * 4
        return Rect(x + cardBox[at] * z, y + cardBox[at + 1] * z, x + cardBox[at + 2] * z, y + cardBox[at + 3] * z)
    }

    /** Whether a label at [spot] would lie below the bars over the view and on nothing else that is written there. */
    private fun isFree(spot: Rect): Boolean = spot.top >= insets[1] && cardLabelsPlaced.none(spot::overlaps) &&
        !covered(spot.left, spot.top, spot.right, spot.bottom)

    /** The card in the middle of a view that was moved, once the view rests. Names would flicker by while it moves. */
    private fun middleCard(camera: Viewport): Int? {
        if (untouched()) return null
        val z = camera.zoom.toFloat()
        val x = ((insets[0] + viewport.width - insets[2]) / 2 - camera.x.toFloat()) / z
        val y = ((insets[1] + viewport.height - insets[3]) / 2 - camera.y.toFloat()) / z
        val reach = MiddleReach / z
        var nearest = -1
        var least = Float.MAX_VALUE
        forEachVisibleCard(x - reach, y - reach, x + reach, y + reach) { i ->
            val dx = (cardBox[i * 4] + cardBox[i * 4 + 2]) / 2 - x
            val dy = (cardBox[i * 4 + 1] + cardBox[i * 4 + 3]) / 2 - y
            if (shown(i) && dx * dx + dy * dy < least) {
                least = dx * dx + dy * dy
                nearest = i
            }
        }
        if (nearest < 0 || !nameless(nearest, camera)) return null
        if (moving) later(RepaintReason.DeferredLabel)
        return nearest.takeUnless { moving }
    }

    override fun DrawScope.cardLabels(camera: Viewport) {
        tiered?.let { return plateLandmarks(it, camera) }
        sculpted?.let { return landmarks(it, camera) }
        cardLabelsPlaced.clear()
        cardLabelIndices.clear()
        inCardTruncated.clear()
        cardLabelFramesNamed.clear()
        val meshBand = level == 0
        if (cards.isEmpty() || !shouldShowScreenCardLabels(level, camera.zoom, mapDetail)) return
        if (cardLabelOrderOf !== cards || cardLabelLinksOf !== links) {
            val degree = IntArray(cards.size)
            for (link in links) {
                cardSlots[link.from]?.let { degree[it]++ }
                cardSlots[link.to]?.let { degree[it]++ }
            }
            fun extent(i: Int) = if (fixedFrameLabels) cards[i].width * cards[i].height
                else nestedFrame(i).takeIf { it >= 0 }?.let { frames[it].width * frames[it].height } ?: (cards[i].width * cards[i].height)
            cardLabelOrder = cards.indices.sortedWith(
                compareByDescending<Int> { degree[it] }
                    .thenByDescending { extent(it) }
                    .thenBy { it },
            ).toIntArray()
            cardLabelRank = IntArray(cards.size).also { ranks ->
                cardLabelOrder.forEachIndexed { rank, idx -> ranks[idx] = rank }
            }
            cardLabelOrderOf = cards
            cardLabelLinksOf = links
        }
        val left = insets[0]; val top = insets[1]; val right = viewport.width - insets[2]; val bottom = viewport.height - insets[3]
        if (right <= left || bottom <= top || camera.zoom <= 0.0) return

        val wl = ((left - camera.x) / camera.zoom).toFloat()
        val wt = ((top - camera.y) / camera.zoom).toFloat()
        val wr = ((right - camera.x) / camera.zoom).toFloat()
        val wb = ((bottom - camera.y) / camera.zoom).toFloat()
        visibleCardLabelScratch.clear()
        forEachVisibleCard(wl, wt, wr, wb) { visibleCardLabelScratch += it }

        // Pass 1: Crisp screen-space titles, Planner/Executor agent icons, and progress bars
        // rendered strictly INSIDE each visible card's own bounds (zero overflow onto neighbors).
        val allowInCard = level <= 1
        if (allowInCard && visibleCardLabelScratch.isNotEmpty()) {
            fun DrawScope.drawScreenAgentGlyph(
                agent: dev.shibasis.reaktor.blueprint.BlueprintAgent?,
                fallbackIcon: ImageVector?,
                fallbackTone: Color,
                gx: Float,
                gy: Float,
                sizePx: Float,
                ringColor: Color?,
                alpha: Float,
            ) {
                val side = sizePx.toInt().coerceAtLeast(1)
                val ix = gx.toInt()
                val iy = gy.toInt()
                val img = agent?.image
                if (img != null) {
                    val crop = min(img.width, img.height)
                    val clip = Path().apply {
                        if (agent.person) {
                            addOval(Rect(ix.toFloat(), iy.toFloat(), (ix + side).toFloat(), (iy + side).toFloat()))
                        } else {
                            addRoundRect(RoundRect(ix.toFloat(), iy.toFloat(), (ix + side).toFloat(), (iy + side).toFloat(), CornerRadius(3.5f)))
                        }
                    }
                    clipPath(clip) {
                        drawImage(
                            image = img,
                            srcOffset = IntOffset((img.width - crop) / 2, (img.height - crop) / 2),
                            srcSize = IntSize(crop, crop),
                            dstOffset = IntOffset(ix, iy),
                            dstSize = IntSize(side, side),
                            alpha = alpha,
                            filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
                        )
                    }
                    if (ringColor != null) {
                        drawPath(clip, ringColor.copy(alpha = alpha * 0.9f), style = Stroke(1.25f))
                    }
                } else if (fallbackIcon != null) {
                    val bg = Rect(ix.toFloat(), iy.toFloat(), (ix + side).toFloat(), (iy + side).toFloat())
                    drawRoundRect(colors.surface.copy(alpha = alpha * 0.85f), bg.topLeft, bg.size, CornerRadius(3.5f))
                    drawRoundRect(fallbackTone.copy(alpha = alpha * 0.65f), bg.topLeft, bg.size, CornerRadius(3.5f), style = Stroke(1f))
                    val pad = (sizePx * 0.16f).coerceAtLeast(1.5f)
                    icon(fallbackIcon).draw(this, gx + pad, gy + pad, (sizePx - pad * 2f).coerceAtLeast(6f), fallbackTone.copy(alpha = alpha))
                }
            }

            fun DrawScope.drawScreenProgressBar(
                bx: Float,
                by: Float,
                bw: Float,
                bh: Float,
                progress: Float,
                tone: Color,
                alpha: Float,
            ) {
                if (bw < 8f || bh < 2f) return
                val radius = CornerRadius(bh / 2f)
                drawRoundRect(colors.canvas.copy(alpha = alpha * 0.62f), Offset(bx, by), Size(bw, bh), radius)
                drawRoundRect(colors.line.copy(alpha = alpha * 0.55f), Offset(bx, by), Size(bw, bh), radius, style = Stroke(0.75f))
                val clamped = progress.coerceIn(0f, 1f)
                if (clamped > 0f) {
                    val fillW = max(bh, bw * clamped).coerceAtMost(bw)
                    drawRoundRect(tone.copy(alpha = alpha), Offset(bx, by), Size(fillW, bh), radius)
                }
            }

            ensureFrameMemberCache()
            summarizedFrameFlags.fill(false)
            summarizedFramesPopulated = true
            val viewportRect = Rect(left, top, right, bottom)
            val zFloat = camera.zoom.toFloat()
            if (level == 1 && mapDetail && frames.isNotEmpty()) {
                val spineW = summaryPlateSpineWidth(contrast.isLight)
                for (f in frames.indices) {
                    if (!isSummaryPlateActiveAt(f, zFloat)) continue
                    val frame = frames[f]
                    val fx0 = (camera.x + frame.x * camera.zoom).toFloat()
                    val fy0 = (camera.y + frame.y * camera.zoom).toFloat()
                    val fx1 = (camera.x + (frame.x + frame.width) * camera.zoom).toFloat()
                    val fy1 = (camera.y + (frame.y + frame.height) * camera.zoom).toFloat()
                    if (fx1 <= left || fy1 <= top || fx0 >= right || fy0 >= bottom) continue
                    val memberIndices = frameMembers[f]
                    val plateRect = Rect(fx0, fy0, fx1, fy1)
                    activeBannerScratch.clear()
                    for (banner in placedFrameLabels) {
                        if (banner != null && banner.overlaps(plateRect)) activeBannerScratch += banner
                    }
                    val visibleRect = computeSummaryPlateVisibleRect(
                        plateRect = plateRect,
                        viewportRect = viewportRect,
                        exclusions = labelExclusions,
                        banners = activeBannerScratch,
                    ) ?: continue
                    val padX = if (visibleRect.width >= 112f) 11f else 7f
                    val padY = if (visibleRect.height >= 72f) 10f else 6f
                    val innerL = max(fx0 + spineW + 1f, visibleRect.left) + padX
                    val innerR = visibleRect.right - padX
                    val innerT = visibleRect.top + padY
                    val innerB = visibleRect.bottom - padY
                    val innerW = innerR - innerL
                    val innerH = innerB - innerT
                    if (innerW < 24f || innerH < 12f) continue
                    val fLook = frameLooks.getOrNull(f)
                    var allDimmed = true
                    var firstTone: Color? = null
                    var shownParts = 0
                    for (memberIdx in memberIndices) {
                        if (!shown(memberIdx)) continue
                        shownParts++
                        if (!isCardDimmed(memberIdx)) allDimmed = false
                        if (firstTone == null) firstTone = looks.getOrNull(memberIdx)?.tone
                    }
                    val alpha = if (allDimmed) 0.34f else 1f
                    val tone = fLook?.accentBar ?: fLook?.lit ?: firstTone ?: accent
                    var titleRendered = false
                    fun DrawScope.paintSummaryPlateText() {
                        val plateProgress = fLook?.progress?.takeIf { it > 0f }
                        val barReserve = if (plateProgress != null && innerH >= 32f && innerW >= 24f) 9f else 0f
                        val textBottom = innerB - barReserve
                        var cursorY = innerT
                        val widthBucket = ((innerW.toInt() / 8) * 8).coerceAtLeast(16)
                        // Unified hierarchy matching single-resource cards:
                        // 1) Title FIRST (bold luminous) + neat compact "N parts" tag on top-right
                        val partsTagText = if (shownParts > 1 && innerW >= 124f && textBottom - innerT >= 40f) "$shownParts parts" else null
                        val partsTagLayout = partsTagText?.let { tag ->
                            measurer.measure(tag, if (allDimmed) summaryPartTagDimStyle else summaryPartTagStyle, maxLines = 1)
                        }
                        val partsTagW = partsTagLayout?.let { it.size.width + 10f } ?: 0f
                        val partsTagH = partsTagLayout?.let { it.size.height + 4f } ?: 0f
                        val titleMaxW = if (partsTagLayout != null && innerW - partsTagW - 8f >= 64f) innerW - partsTagW - 8f else innerW
                        val titleWidthBucket = ((titleMaxW.toInt() / 8) * 8).coerceAtLeast(16)
                        val titleStyleIdx = when {
                            innerW >= 120f && textBottom - innerT >= 56f -> 0
                            innerW >= 68f && textBottom - innerT >= 30f -> 1
                            else -> 2
                        }
                        val titleStyle = if (allDimmed) inCardLabelDimStyles[titleStyleIdx] else inCardLabelStyles[titleStyleIdx]
                        val lineH = titleStyle.lineHeight.value.coerceAtLeast(11f)
                        val titleRoomH = (textBottom - cursorY).coerceAtLeast(0f)
                        if (titleRoomH < lineH * 0.85f) return
                        val maxTitleLines = if (fLook?.summary.isNullOrEmpty()) min(3, (titleRoomH / lineH).toInt().coerceAtLeast(1)) else min(2, (titleRoomH / lineH).toInt().coerceAtLeast(1))
                        val titleLayout = retained(inCardLabelTexts, InCardLabelKey(frame.label, titleWidthBucket, titleStyleIdx, maxTitleLines, allDimmed)) {
                            measurer.measure(frame.label, titleStyle, TextOverflow.Ellipsis, maxLines = maxTitleLines, constraints = Constraints(maxWidth = titleWidthBucket))
                        }
                        if (cursorY + titleLayout.size.height > textBottom + 2f) return
                        paint(titleLayout, innerL, cursorY)
                        if (partsTagLayout != null && innerW - partsTagW - 8f >= 64f) {
                            val tagX = innerR - partsTagW
                            val tagY = cursorY + ((lineH - partsTagH) * 0.5f).coerceAtLeast(0f)
                            val tagBg = lerp(colors.surface, tone, if (contrast.isLight) 0.12f else 0.22f).copy(alpha = alpha * 0.92f)
                            drawRoundRect(tagBg, Offset(tagX, tagY), Size(partsTagW, partsTagH), CornerRadius(4f))
                            drawRoundRect(tone.copy(alpha = alpha * 0.58f), Offset(tagX + 0.5f, tagY + 0.5f), Size(partsTagW - 1f, partsTagH - 1f), CornerRadius(3.5f), style = Stroke(0.85f))
                            paint(partsTagLayout, tagX + 5f, tagY + 2f)
                        }
                        titleRendered = true
                        cursorY += titleLayout.size.height + 3.5f
                        if (titleLayout.hasVisualOverflow) {
                            for (memberIdx in memberIndices) inCardTruncated += memberIdx
                        }
                        // 2) Author / unit count subtitle SECOND (cleanly spaced below title, never colliding with top border)
                        val meta = fLook?.count?.takeIf { it.isNotBlank() }
                        if (meta != null && cursorY + 12f <= textBottom && innerW >= 68f) {
                            val showMetaIcon = innerW >= 104f
                            val iconSize = 10.5f
                            val iconGap = if (showMetaIcon) iconSize + 4.5f else 0f
                            val kickerBucket = (((innerW - iconGap).toInt() / 8) * 8).coerceAtLeast(16)
                            val kickerText = retained(summaryTexts, SummaryTextKey(meta, kickerBucket, kicker = true, dimmed = allDimmed)) {
                                measurer.measure(meta, if (allDimmed) summaryKickerDimStyle else summaryKickerStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = kickerBucket))
                            }
                            if (cursorY + kickerText.size.height <= textBottom + 1f) {
                                if (showMetaIcon) {
                                    icon(fLook.icon).draw(this, innerL, cursorY + ((kickerText.size.height - iconSize) * 0.5f).coerceAtLeast(0f), iconSize, tone.copy(alpha = alpha * 0.92f))
                                }
                                paint(kickerText, innerL + iconGap, cursorY)
                                cursorY += kickerText.size.height + 5f
                            }
                        }
                        // 3) Subtle divider + 4) Up to 3 crisp topic/summary bullets
                        val topics = fLook?.summary.orEmpty()
                        if (topics.isNotEmpty() && textBottom - cursorY >= 18f && innerW >= 80f) {
                            drawLine(
                                lerp(colors.line, tone, 0.28f).copy(alpha = alpha * if (contrast.isLight) 0.34f else 0.44f),
                                Offset(innerL, cursorY),
                                Offset(innerR, cursorY),
                                strokeWidth = 0.85f,
                            )
                            cursorY += 5.5f
                            val lineBucket = (((innerW - 10f).toInt() / 8) * 8).coerceAtLeast(16)
                            val lineStyle = if (allDimmed) summaryLineDimStyle else summaryLineStyle
                            for (topic in topics) {
                                if (cursorY + 12f > textBottom) break
                                val topicLayout = retained(summaryTexts, SummaryTextKey(topic, lineBucket, kicker = false, dimmed = allDimmed)) {
                                    measurer.measure(topic, lineStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = lineBucket))
                                }
                                if (cursorY + topicLayout.size.height > textBottom + 1f) break
                                drawCircle(tone.copy(alpha = alpha * 0.85f), 2.2f, Offset(innerL + 2.5f, cursorY + topicLayout.size.height * 0.5f))
                                paint(topicLayout, innerL + 9f, cursorY)
                                cursorY += topicLayout.size.height + 3f
                            }
                        }
                        if (plateProgress != null && barReserve > 0f) {
                            drawScreenProgressBar(innerL, innerB - 4.5f, innerW, 4.5f, plateProgress, tone, alpha)
                        }
                    }
                    clipRect(visibleRect.left, visibleRect.top, visibleRect.right, visibleRect.bottom) {
                        if (activeBannerScratch.isEmpty()) {
                            paintSummaryPlateText()
                        } else {
                            fun DrawScope.clipOut(idx: Int) {
                                if (idx >= activeBannerScratch.size) paintSummaryPlateText()
                                else {
                                    val b = activeBannerScratch[idx]
                                    clipRect(b.left - 2f, b.top - 2f, b.right + 2f, b.bottom + 2f, ClipOp.Difference) {
                                        clipOut(idx + 1)
                                    }
                                }
                            }
                            clipOut(0)
                        }
                    }
                    if (titleRendered) {
                        summarizedFrameFlags[f] = true
                        for (memberIdx in memberIndices) cardLabelIndices += memberIdx
                    }
                }
            }

            if (seenCardStamps.size < cards.size) seenCardStamps = IntArray(cards.size)
            val stamp = ++seenCardTick
            if (stamp == 0) {
                seenCardStamps.fill(0)
                seenCardTick = 1
            }
            val currentStamp = seenCardTick
            for (k in 0 until visibleCardLabelScratch.size) {
                val i = visibleCardLabelScratch[k]
                if (i !in cards.indices || seenCardStamps[i] == currentStamp || !shown(i)) continue
                seenCardStamps[i] = currentStamp
                val parentFrame = nestedFrame(i)
                if (level == 1 && mapDetail && parentFrame >= 0 && summarizedFrameFlags.getOrElse(parentFrame) { false }) continue
                val look = looks.getOrNull(i) ?: continue
                val title = look.title
                val x0 = (camera.x + cardBox[i * 4].toDouble() * camera.zoom).toFloat()
                val y0 = (camera.y + cardBox[i * 4 + 1].toDouble() * camera.zoom).toFloat()
                val x1 = (camera.x + cardBox[i * 4 + 2].toDouble() * camera.zoom).toFloat()
                val y1 = (camera.y + cardBox[i * 4 + 3].toDouble() * camera.zoom).toFloat()
                val sw = x1 - x0; val sh = y1 - y0
                if (x1 <= left || y1 <= top || x0 >= right || y0 >= bottom) continue
                val stripePx = (TitledStripe * camera.zoom.toFloat()).coerceIn(3f, 6f)
                val cardClip = Rect(max(left, x0 + stripePx), max(top, y0 + 1f), min(right, x1 - 1f), min(bottom, y1 - 1f))
                if (cardClip.width <= 4f || cardClip.height <= 4f) continue
                activeBannerScratch.clear()
                for (banner in placedFrameLabels) {
                    if (banner != null && banner.overlaps(cardClip)) activeBannerScratch += banner
                }
                val hasObstacleOverlap = activeBannerScratch.isNotEmpty() || labelExclusions.any { it.overlaps(cardClip) }
                val effectiveClip = if (!hasObstacleOverlap) {
                    cardClip
                } else {
                    computeSummaryPlateVisibleRect(
                        plateRect = cardClip,
                        viewportRect = viewportRect,
                        exclusions = labelExclusions,
                        banners = activeBannerScratch,
                    ) ?: continue
                }
                if (covered(effectiveClip.left, effectiveClip.top, effectiveClip.right, effectiveClip.bottom)) continue
                val dimmed = isCardDimmed(i)
                val alpha = if (dimmed) 0.28f else 1f
                val agent = look.agent
                val planner = agent?.planner?.takeIf { !it.label.equals(agent.label, ignoreCase = true) || it.person != agent.person }

                // Compact badge mode for small level-0 overview cards: only draw agent avatar glyphs when
                // an agent actually owns the card (never stamp boxed fallback document icons on passive cards).
                val cw = effectiveClip.width
                val ch = effectiveClip.height
                if (sw < InCardLabelMinWidth || sh < InCardLabelMinHeight || cw < 24f || ch < 14f) {
                    if (agent != null && cw >= 16f && ch >= 14f) {
                        val iconSide = min(14f, min(cw - 4f, ch - (if (look.progress != null) 6f else 3f)))
                        if (iconSide >= 9f) {
                            clipRect(effectiveClip.left, effectiveClip.top, effectiveClip.right, effectiveClip.bottom) {
                                val barH = if (look.progress != null && ch >= 18f) 3f else 0f
                                val gx = effectiveClip.left + ((cw - iconSide) * 0.5f).coerceAtLeast(1f)
                                val gy = effectiveClip.top + ((ch - barH - iconSide) * 0.5f).coerceAtLeast(1f)
                                drawScreenAgentGlyph(agent, look.icon, look.tone, gx, gy, iconSide, look.tone.takeIf { agent.activity == dev.shibasis.reaktor.blueprint.BlueprintAgent.Activity.Live }, alpha)
                                if (barH > 0f && look.progress != null) {
                                    drawScreenProgressBar(effectiveClip.left + 2f, effectiveClip.bottom - barH - 2f, cw - 4f, barH, look.progress, look.tone, alpha)
                                }
                            }
                        }
                    } else if (look.progress != null && look.progress > 0f && cw >= 14f && ch >= 10f) {
                        clipRect(effectiveClip.left, effectiveClip.top, effectiveClip.right, effectiveClip.bottom) {
                            val barH = if (ch >= 18f) 3f else 2f
                            drawScreenProgressBar(effectiveClip.left + 2f, effectiveClip.bottom - barH - 2f, cw - 4f, barH, look.progress, look.tone, alpha)
                        }
                    }
                    continue
                }

                val padX = if (cw >= 72f) 8f else 5f
                val padY = if (ch >= 44f) 8f else 4f
                val innerLeft = max(x0 + stripePx, effectiveClip.left) + padX
                val innerRight = effectiveClip.right - padX
                val innerTop = effectiveClip.top + padY
                val innerBottom = effectiveClip.bottom - padY
                val innerW = innerRight - innerLeft
                val innerH = innerBottom - innerTop
                if (innerW < 18f || innerH < 10f) continue

                val hasProgress = look.progress != null && look.progress > 0f
                val hasFooter = ch >= 30f && (agent != null || hasProgress)
                val iconSide = when {
                    ch >= 56f && cw >= 84f -> 16f
                    ch >= 40f -> 14f
                    else -> 12f
                }
                val footerH = when {
                    !hasFooter -> 0f
                    agent != null -> iconSide + 3f
                    else -> 8f
                }
                val titleAreaH = (innerH - footerH - if (hasFooter) 3f else 0f).coerceAtLeast(0f)

                clipRect(effectiveClip.left, effectiveClip.top, effectiveClip.right, effectiveClip.bottom) {
                    val showRichSummary = level == 1 && mapDetail && agent == null && ch >= 56f && cw >= 68f
                    if (title.isNotBlank() && titleAreaH >= 10f) {
                        val styleIndex = when {
                            cw >= 108f && titleAreaH >= 32f -> 0
                            cw >= 66f && titleAreaH >= 20f -> 1
                            else -> 2
                        }
                        val style = if (dimmed) inCardLabelDimStyles[styleIndex] else inCardLabelStyles[styleIndex]
                        val lineHeightPx = style.lineHeight.value.coerceAtLeast(11f)
                        val maxAllowedLines = if (showRichSummary) 2 else if (styleIndex == 0) 3 else 2
                        val maxLines = min(maxAllowedLines, (titleAreaH / lineHeightPx).toInt().coerceAtLeast(1))
                        val widthBucket = ((innerW.toInt() / 8) * 8).coerceAtLeast(16)
                        val text = retained(inCardLabelTexts, InCardLabelKey(title, widthBucket, styleIndex, maxLines, dimmed)) {
                            measurer.measure(title, style, TextOverflow.Ellipsis, maxLines = maxLines, constraints = Constraints(maxWidth = widthBucket))
                        }
                        val drawY = if (showRichSummary) innerTop else innerTop + ((titleAreaH - text.size.height) * 0.5f).coerceAtLeast(0f)
                        paint(text, innerLeft, drawY)
                        cardLabelIndices += i
                        if (text.hasVisualOverflow) inCardTruncated += i
                        if (showRichSummary) {
                            var cursorY = drawY + text.size.height + 3f
                            val contentBottom = innerTop + titleAreaH
                            if (look.subtitle.isNotBlank() && cursorY + 11f <= contentBottom) {
                                val metaLayout = retained(summaryTexts, SummaryTextKey(look.subtitle, widthBucket, kicker = true, dimmed = dimmed)) {
                                    measurer.measure(look.subtitle, if (dimmed) summaryKickerDimStyle else summaryKickerStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = widthBucket))
                                }
                                paint(metaLayout, innerLeft, cursorY)
                                cursorY += metaLayout.size.height + 4f
                            }
                            if (look.summary.isNotEmpty() && contentBottom - cursorY >= 18f && cw >= 88f) {
                                drawLine(
                                    lerp(colors.line, look.tone, 0.28f).copy(alpha = alpha * if (contrast.isLight) 0.34f else 0.44f),
                                    Offset(innerLeft, cursorY),
                                    Offset(innerRight, cursorY),
                                    strokeWidth = 0.85f,
                                )
                                cursorY += 5.5f
                                val lineBucket = (((innerW - 10f).toInt() / 8) * 8).coerceAtLeast(16)
                                val lineStyle = if (dimmed) summaryLineDimStyle else summaryLineStyle
                                for (topic in look.summary) {
                                    if (cursorY + 12f > contentBottom) break
                                    val topicLayout = retained(summaryTexts, SummaryTextKey(topic, lineBucket, kicker = false, dimmed = dimmed)) {
                                        measurer.measure(topic, lineStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = lineBucket))
                                    }
                                    if (cursorY + topicLayout.size.height > contentBottom + 1f) break
                                    drawCircle(look.tone.copy(alpha = alpha * 0.85f), 2.2f, Offset(innerLeft + 2.5f, cursorY + topicLayout.size.height * 0.5f))
                                    paint(topicLayout, innerLeft + 9f, cursorY)
                                    cursorY += topicLayout.size.height + 3f
                                }
                            }
                        }
                    }

                    if (hasFooter) {
                        if (agent != null) {
                            val footerY = innerBottom - iconSide
                            var cursorX = innerLeft
                            val showDual = planner != null && innerW >= iconSide * 2f + 22f
                            if (showDual && planner != null) {
                                drawScreenAgentGlyph(planner, look.icon, colors.textMuted, cursorX, footerY, iconSide, colors.lineStrong, alpha * 0.92f)
                                cursorX += iconSide + 2f
                                val cy = footerY + iconSide * 0.5f
                                drawLine(colors.textMuted.copy(alpha = alpha * 0.75f), Offset(cursorX, cy - 2.5f), Offset(cursorX + 3f, cy), strokeWidth = 1.2f)
                                drawLine(colors.textMuted.copy(alpha = alpha * 0.75f), Offset(cursorX + 3f, cy), Offset(cursorX, cy + 2.5f), strokeWidth = 1.2f)
                                cursorX += 5f
                            }
                            val activeRing = when (agent.activity) {
                                dev.shibasis.reaktor.blueprint.BlueprintAgent.Activity.Live -> look.tone
                                dev.shibasis.reaktor.blueprint.BlueprintAgent.Activity.Assigned,
                                dev.shibasis.reaktor.blueprint.BlueprintAgent.Activity.Claimed -> look.tone.copy(alpha = 0.75f)
                                else -> colors.line
                            }
                            drawScreenAgentGlyph(agent, look.icon, look.tone, cursorX, footerY, iconSide, activeRing, alpha)
                            cursorX += iconSide + 5f

                            val progress = look.progress
                            val barW = innerRight - cursorX
                            if (progress != null && barW >= 14f) {
                                val barH = if (iconSide >= 15f) 5.5f else 4.5f
                                val barY = footerY + (iconSide - barH) * 0.5f
                                drawScreenProgressBar(cursorX, barY, barW, barH, progress, look.tone, alpha)
                            }
                        } else if (look.progress != null && innerW >= 14f) {
                            val barH = 4.5f
                            drawScreenProgressBar(innerLeft, innerBottom - barH - 1f, innerW, barH, look.progress, look.tone, alpha)
                        }
                    }
                }
            }
        }

        // Helper for elevated floating callout pill (used strictly for hovered/selected card or unframed tiny mesh cards).
        fun placeCalloutPill(i: Int, priority: Boolean = false) {
            if (!priority && cardLabelsPlaced.size >= CardLabelLimit) return
            if (!shown(i)) return
            val look = looks.getOrNull(i) ?: return
            val title = if (mapDetail) nestedFrame(i).takeIf { it >= 0 }?.let { frames[it].label } ?: look.title else look.title
            if (title.isBlank()) return
            val x0 = (camera.x + cardBox[i * 4].toDouble() * camera.zoom).toFloat()
            val y0 = (camera.y + cardBox[i * 4 + 1].toDouble() * camera.zoom).toFloat()
            val x1 = (camera.x + cardBox[i * 4 + 2].toDouble() * camera.zoom).toFloat()
            val y1 = (camera.y + cardBox[i * 4 + 3].toDouble() * camera.zoom).toFloat()
            if (x1 < left || y1 < top || x0 > right || y0 > bottom) return
            if (!priority && (x1 - x0 < MeshCardLabelMinWidth || y1 - y0 < MeshCardLabelMinHeight)) return
            val text = retained(cardLabelTexts, title) {
                measurer.measure(title, cardLabelStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = CardLabelWidth))
            }
            val width = text.size.width + 14f; val height = text.size.height + 6f
            val preferredY = if (priority && y0 - height - 4f >= top) y0 - height - 4f else y0
            val x = if (x0 + width <= right) max(x0, left) else max(left, min(x0, right - width))
            val y = if (preferredY + height <= bottom) max(preferredY, top) else max(top, min(preferredY, bottom - height))
            if (x + width > right || y + height > bottom) return
            val box = Rect(x, y, x + width, y + height)
            if (labelExclusions.any { it.overlaps(box) }) return
            if (!priority && (cardLabelsPlaced.any { it.overlaps(box) } || covered(box.left, box.top, box.right, box.bottom))) return
            cardLabelsPlaced += box
            cardLabelIndices += i
            val isSelected = look.selected || cards[i].id == selected
            drawRoundRect(colors.canvas.copy(alpha = .35f), Offset(x, y + 1.5f), Size(width, height), CornerRadius(4.5f))
            drawRoundRect(colors.surface.copy(alpha = .98f), Offset(x, y), Size(width, height), CornerRadius(4f))
            drawRoundRect(
                if (isSelected) accent.copy(alpha = .85f) else colors.line.copy(alpha = .65f),
                Offset(x + .5f, y + .5f),
                Size(width - 1f, height - 1f),
                CornerRadius(3.5f),
                style = Stroke(1f),
            )
            drawRect(if (isSelected) accent else look.tone, Offset(x, y), Size(3f, height))
            paint(text, x + 8f, y + 3f)
        }

        // Pass 2: Focused hover/selection callout pill when card is tiny or its in-card label truncated.
        val chosen = selected?.let(cardSlots::get) ?: -1
        if (chosen >= 0 && (chosen !in cardLabelIndices || chosen in inCardTruncated)) {
            placeCalloutPill(chosen, priority = true)
        }
        val hoveredIdx = hoveredCard.takeIf { it in cards.indices && it != chosen } ?: -1
        if (hoveredIdx >= 0 && (hoveredIdx !in cardLabelIndices || hoveredIdx in inCardTruncated)) {
            placeCalloutPill(hoveredIdx, priority = true)
        }

        // Pass 3: At ultra-low mesh zoom (level == 0) or non-mapDetail low zoom, show cluster pills
        // for unnamed frames and bounded overview pills only for tiny cards that have no in-card label.
        if (meshBand && frames.isNotEmpty()) {
            if (clusterOrderOf !== frames) {
                clusterOrder = frames.indices
                    .filter { frames[it].label.isNotBlank() && frames[it].nodes.isNotEmpty() }
                    .sortedByDescending { frames[it].width * frames[it].height }
                    .toIntArray()
                clusterOrderOf = frames
            }
            val clusterBudget = min(CardLabelLimit, cardLabelsPlaced.size + CardLabelLimit / 2)
            for (f in clusterOrder) {
                if (cardLabelsPlaced.size >= clusterBudget) break
                val frame = frames[f]
                val x0 = (camera.x + frame.x * camera.zoom).toFloat()
                val y0 = (camera.y + frame.y * camera.zoom).toFloat()
                val x1 = (camera.x + (frame.x + frame.width) * camera.zoom).toFloat()
                val y1 = (camera.y + (frame.y + frame.height) * camera.zoom).toFloat()
                if (x1 < left || y1 < top || x0 > right || y0 > bottom) continue
                if (x1 - x0 < MeshCardLabelMinWidth || y1 - y0 < MeshCardLabelMinHeight) continue
                if (placedFrameLabels.getOrNull(f) != null) continue
                val look = frameLooks.getOrNull(f)
                val countSuffix = look?.count?.takeIf { it.isNotBlank() }
                val pillTitle = if (frame.parent != null) frame.label else if (countSuffix != null) "${frame.label} · $countSuffix" else frame.label
                val text = retained(cardLabelTexts, pillTitle) {
                    measurer.measure(pillTitle, cardLabelStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = CardLabelWidth))
                }
                val width = text.size.width + 14f; val height = text.size.height + 6f
                val px = max(x0, left); val py = max(y0, top)
                if (px + width > right || py + height > bottom || py > y1) continue
                val box = Rect(px, py, px + width, py + height)
                if (cardLabelsPlaced.any { it.overlaps(box) } ||
                    labelExclusions.any { it.overlaps(box) } ||
                    covered(box.left, box.top, box.right, box.bottom)
                ) continue
                cardLabelsPlaced += box
                cardLabelFramesNamed += f
                drawRoundRect(colors.surface.copy(alpha = .96f), Offset(px, py), Size(width, height), CornerRadius(4f))
                drawRoundRect(colors.line.copy(alpha = .5f), Offset(px + .5f, py + .5f), Size(width - 1f, height - 1f), CornerRadius(3.5f), style = Stroke(1f))
                drawRect(look?.lit ?: accent, Offset(px, py), Size(3f, height))
                paint(text, px + 8f, py + 3f)
            }
        }
        val allowOverflowPills = meshBand || (!mapDetail && level == 2)
        if (!allowOverflowPills || cardLabelsPlaced.size >= CardLabelLimit || visibleCardLabelScratch.isEmpty()) return
        if (visibleCardLabelScratch.size > 1) visibleCardLabelScratch.sortBy { cardLabelRank[it] }
        if (highlight.isNotEmpty()) {
            var prev = -1
            for (k in 0 until visibleCardLabelScratch.size) {
                if (cardLabelsPlaced.size >= CardLabelLimit) return
                val i = visibleCardLabelScratch[k]
                if (i == prev || i == chosen || i == hoveredIdx || i in cardLabelIndices) continue
                prev = i
                if (cards[i].id in highlight) placeCalloutPill(i, priority = true)
            }
        }
        var prev = -1
        for (k in 0 until visibleCardLabelScratch.size) {
            if (cardLabelsPlaced.size >= CardLabelLimit) return
            val i = visibleCardLabelScratch[k]
            if (i == prev || i == chosen || i == hoveredIdx || i in cardLabelIndices) continue
            prev = i
            if (meshBand && isCardInNamedFrame(i)) continue
            if (highlight.isEmpty() || cards[i].id !in highlight) placeCalloutPill(i)
        }
    }

    private fun areaText(label: String, count: String, room: Int) = Constraints(maxWidth = room).let { fit ->
        measurer.measure(label, areaStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = fit) to
            count.takeIf { it.isNotBlank() }?.let { measurer.measure(it, areaTallyStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = fit) }
    }

    override fun DrawScope.warm(step: Int): Boolean {
        val layer = layers.firstOrNull { it != null } ?: return false
        prime(layer, WARMUPS[step])
        return true
    }

    private fun lodScale(): Float {
        if (level == 2) return 1f
        val z = camera?.zoom ?: return 1f
        return when {
            z >= 0.65 -> 1f
            z >= 0.38 -> 0.75f
            else -> 0.5f
        }
    }

    override fun pictureBytes(i: Int): Long {
        val card = cards[i]
        val scale = lodScale()
        val margin = MARGIN * scale
        fun span(start: Double, length: Double): Long {
            val offset = (start - floor(start - margin)).toFloat()
            return ceil(length * scale + offset + margin).toLong() + 1L
        }
        return span(card.x, card.width) * span(card.y, card.height) * 4L
    }

    private fun title(i: Int, look: BlueprintCardLook): String =
        nestedFrame(i).takeIf { it >= 0 && frames[it].nodes.firstOrNull() == cards[i].id }
            ?.let { frames[it].label } ?: look.title

    private fun titledBadge(name: String, look: BlueprintCardLook): String? =
        look.folded?.takeIf { it.isNotBlank() }
            ?: look.eyebrow?.takeIf { it.isNotBlank() && !it.equals(name, ignoreCase = true) }
            ?: look.subtitle.takeIf { it.isNotBlank() && it.length <= 24 && !it.equals(name, ignoreCase = true) }

    private data class TitleKey(val name: String, val badge: String?, val tone: Color, val fill: Color?, val outline: Color?)

    private fun titleKey(i: Int, look: BlueprintCardLook): TitleKey {
        val name = title(i, look)
        return TitleKey(name, titledBadge(name, look), look.tone, look.fill, look.outline)
    }

    override fun current(i: Int, slot: Int): Boolean {
        val at = i * 2 + slot
        if (layers[at] == null) return false
        val look = looks.getOrNull(i) ?: return false
        if (keyLods[at] != lodScale()) return false
        if (mapDetail && slot == 0 && isCardSuppressedBySummaryPlate(i, activeZoom())) {
            return keys[at] === SuppressedCardKey
        }
        val baseKey: Any = if (mapDetail && slot == 0) {
            cardTitleKeys.getOrNull(i) ?: titleKey(i, look).also { if (i in cardTitleKeys.indices) cardTitleKeys[i] = it }
        } else if (look.heldSince == null) {
            cardPaintKeys.getOrNull(i) ?: look.paintKey().also { if (i in cardPaintKeys.indices) cardPaintKeys[i] = it }
        } else {
            paint(i)?.key ?: return false
        }
        return keys[at] == baseKey
    }

    override fun record(i: Int, slot: Int, deadline: TimeSource.Monotonic.ValueTimeMark?) {
        val look = looks.getOrNull(i) ?: return
        val card = cards[i]
        val suppressed = mapDetail && slot == 0 && isCardSuppressedBySummaryPlate(i, activeZoom())
        val paint = if (sizeOnly || mapDetail && slot == 0) null else { paint(i) ?: return }
        val scale = lodScale()
        val installed = if (suppressed) {
            tile(i, slot, card.x, card.y, 1.0, 1.0, 0.0) { _, _ -> }
        } else if (scale == 1f) {
            tile(i, slot, card.x, card.y, card.width, card.height, MARGIN) { x, y ->
                drawFace(i, look, paint, x, y)
            }
        } else {
            tile(i, slot, card.x, card.y, card.width * scale, card.height * scale, MARGIN * scale) { x, y ->
                withTransform({ scale(scale, scale, Offset.Zero) }) {
                    drawFace(i, look, paint, x, y)
                }
            }
        }
        if (!installed) return
        val at = i * 2 + slot
        layers[at]?.apply {
            pivotOffset = Offset.Zero
            scaleX = if (suppressed || scale == 1f) 1f else 1f / scale
            scaleY = scaleX
        }
        keys[at] = if (suppressed) SuppressedCardKey
        else if (sizeOnly) cardPaintKeys.getOrNull(i) ?: look.paintKey()
        else paint?.key ?: cardTitleKeys.getOrNull(i) ?: titleKey(i, look)
        keyLods[at] = scale
        presented(i, slot, paint)
    }

    private fun presented(i: Int, slot: Int, paint: CardPaint?) {
        val at = i * 2 + slot
        val text = paint?.smallest ?: titledStyle.fontSize.value
        if (reads[at]?.text != text) reads[at] = Read(text, BlueprintTitle.Whole)
        if (paint != null) markerKeys[i] = paint.key
    }

    override fun DrawScope.direct(i: Int, slot: Int) {
        val look = looks.getOrNull(i) ?: return
        val paint = if (mapDetail && slot == 0) null else { paint(i) ?: return }
        renderTrace.directDraws++
        translate(cardBox[i * 4], cardBox[i * 4 + 1]) { drawFace(i, look, paint, 0f, 0f) }
        presented(i, slot, paint)
    }

    override fun DrawScope.placeholder(i: Int, slot: Int) = direct(i, slot)

    private fun DrawScope.drawFace(i: Int, look: BlueprintCardLook, paint: CardPaint?, x: Float, y: Float) {
        val card = cards[i]
        sculpted?.let { return with(it.print) { draw(card, look, x, y) } }
        if (paint == null) return drawTitled(i, card, look, title(i, look), x, y)
        val face = paint.key.look
        val measured = paint.measured
        if (face.face == BlueprintFace.Prose) {
            drawProse(card, face, x, y, measured.bodyHeight, measured.columns)
        } else {
            drawDetail(card, face, x, y, measured.bodyHeight, measured.columns)
        }
    }

    override fun DrawScope.interaction(i: Int, slot: Int) {
        if (slot == 0 && isCardSuppressedBySummaryPlate(i, activeZoom())) return
        val look = looks.getOrNull(i) ?: return
        val card = cards[i]
        val x = cardBox[i * 4]
        val y = cardBox[i * 4 + 1]
        if (look.selected || card.id == selected) {
            drawBorder(true, look.outline, x, y, card.width.toFloat(), card.height.toFloat())
        }
        if (slot != 1) return
        look.rows.forEachIndexed { index, row ->
            if (row.content.selected) selection(x, y + BlueprintEngine.pinY(index, card.pinHeader).toFloat(),
                card.width.toFloat())
        }
        look.pins.forEachIndexed { k, row ->
            if (row?.selected == true) selectedPin(card, look, k, x, y)
        }
    }

    private fun DrawScope.selectedPin(card: Card, look: BlueprintCardLook, index: Int, x: Float, y: Float) {
        val pin = card.pins.getOrNull(index) ?: return
        val oneSided = card.pins.all { it.provides } || card.pins.none { it.provides }
        val width = if (look.face == BlueprintFace.Code) codePinWidth(card, pin)
            else card.width.toFloat() / if (oneSided) 1 else 2
        val left = x + if (pin.provides) card.width.toFloat() - width else 0f
        val middle = y + pin.y.toFloat()
        val isShared = look.rows.any { it.id == pin.key }
        if (!isShared) selection(left, middle, width)
        val pinLook = look.pins.getOrNull(index)
        if (!isShared || pinLook?.connected == true) {
            val portX = if (pin.provides) {
                left + width - DetailRowGeometry.RightPortCenterInset
            } else {
                left + DetailRowGeometry.LeftPortCenterInset
            }
            drawCircle(accent.copy(alpha = .35f), 7f, Offset(portX, middle))
        }
    }

    private fun DrawScope.selection(left: Float, middle: Float, width: Float) {
        val height = BlueprintEngine.RowHeight.toFloat()
        drawRoundRect(
            accent.copy(alpha = .16f),
            Offset(left + 3f, middle - height / 2 + 1f),
            Size(width - 6f, height - 2f),
            CornerRadius(4f),
        )
    }

    private fun actionWidth(look: BlueprintCardLook, scale: Float = 1f): Float =
        if (look.actions.isEmpty()) 0f else (MachineSignal.Editor.controlHeight.value * look.actions.size + MachineSignal.Editor.controlGap.value) * scale

    private fun cellWidth(cell: BlueprintPinLook, mono: Boolean = true): Float {
        val glyph = if (cell.icon == null) 0f else MachineSignal.Editor.smallIconSize.value + MachineSignal.Editor.controlGap.value
        val marks = cell.marks.sumOf { measureMark(it).width.toDouble() + BlueprintEngine.RowHeight / 8 }.toFloat()
        val style = if (cell.chip) chipStyle else type.style(MachineSignal.Type.data, cell.textColor, mono = mono)
        val text = measurer.measure(cell.text, style, maxLines = 1).size.width
        return text + glyph + marks + if (cell.chip) 8f else 0f
    }

    private fun rowColumns(look: BlueprintCardLook): List<Float> {
        val count = look.rows.maxOfOrNull { it.trailingCells.size + 1 } ?: 0
        if (count < 2) return emptyList()
        val widths = MutableList(count) { 0f }
        look.rows.forEach { row ->
            (listOf(row.content) + row.trailingCells).forEachIndexed { index, cell -> widths[index] = max(widths[index], cellWidth(cell)) }
        }
        return widths
    }

    fun body(node: dev.shibasis.reaktor.blueprint.BlueprintNode, look: BlueprintCardLook): dev.shibasis.reaktor.blueprint.BlueprintBody {
        fun width(value: String, style: TextStyle) = measurer.measure(value, style, maxLines = 1).size.width.toDouble()
        val marks = look.marks.sumOf { measureMark(it).width.toDouble() + MachineSignal.Editor.controlGap.value }
        val folded = look.folded?.let { width(it, foldedStyle) + MachineSignal.Space.s2.value } ?: 0.0
        var w = if (look.face == BlueprintFace.Prose) BlueprintEngine.CardWidth else maxOf(BlueprintEngine.CardWidth,
            width(look.title, titleStyle) + BlueprintEngine.RowHeight * 2 + marks + actionWidth(look),
            width(look.subtitle, subtitleStyles[if (look.subtitleMono) 1 else 0]) + BlueprintEngine.RowHeight + folded)
        fun rowWidth(row: BlueprintPinLook, sharedRow: Boolean = false): Double {
            val margin = if (sharedRow) DetailRowGeometry.SharedHorizontalMargin.toDouble() else pinTextMargin.toDouble()
            return cellWidth(row, mono = !sharedRow).toDouble() + margin
        }
        val specs = node.inputs + node.outputs
        val shared = look.rows.mapTo(hashSetOf()) { it.id }
        val inputCount = node.inputs.size
        var widestInput = 0.0
        var widestOutput = 0.0
        look.pins.forEachIndexed { index, row ->
            val pinLook = row ?: return@forEachIndexed
            val spec = specs.getOrNull(index) ?: return@forEachIndexed
            if (spec.key in shared) return@forEachIndexed
            val measured = rowWidth(pinLook)
            if (index < inputCount) widestInput = maxOf(widestInput, measured)
            else widestOutput = maxOf(widestOutput, measured)
        }
        val pinsWidth = if (widestInput > 0.0 && widestOutput > 0.0) {
            widestInput.coerceAtMost(MaxPinColumnWidth) + widestOutput.coerceAtMost(MaxPinColumnWidth)
        } else {
            maxOf(widestInput, widestOutput).coerceAtMost(MaxCodeCardWidth)
        }
        val columns = rowColumns(look)
        val sharedWidth = if (columns.isEmpty()) look.rows.maxOfOrNull { rowWidth(it.content, sharedRow = true) } ?: 0.0
            else columns.sum().toDouble() + MachineSignal.Space.s3.value * (columns.size - 1) + BlueprintEngine.RowHeight * 2
        val widestRow = maxOf(pinsWidth, sharedWidth)
        w = maxOf(w, widestRow)
        if (look.face == BlueprintFace.Code && columns.isEmpty()) {
            w = w.coerceAtMost(MaxCodeCardWidth + actionWidth(look))
        }
        var h = BlueprintEngine.cardHeight(node.copy(body = null, rows = if (look.face == BlueprintFace.Prose) null else node.rows))
        if (look.rows.isNotEmpty()) h = maxOf(h, node.pinHeader + look.rows.size * BlueprintEngine.RowHeight + node.pinFooter)
        if (look.face == BlueprintFace.Prose) {
            val style = proseTitles.first()
            w = maxOf(BlueprintEngine.CardWidth, widestRow, look.title.split(WhitespacePattern).maxOfOrNull { width(it, style) }?.plus(ProseInset + MachineSignal.Space.s3.value + actionWidth(look)) ?: 0.0)
            val room = (w - ProseInset - MachineSignal.Space.s3.value - actionWidth(look)).toFloat()
            val title = measurer.measure(look.title, style, constraints = Constraints(maxWidth = room.toInt()))
            val top = MachineSignal.Space.s6.value + MachineSignal.Space.s0_5.value
            h = maxOf(h + (proseSubtitle(look, room)?.wrapHeight() ?: 0f), title.size.height + top + proseFooter(look, room).toDouble())
        }
        look.agent?.takeIf { it.companions.isNotEmpty() }?.let {
            w = maxOf(w, MachineSignal.Space.s3.value * 2.0 + MachineSignal.AgentBadge.size.value * (it.companions.size + 1) + MachineSignal.AgentBadge.gap.value * it.companions.size)
        }
        look.image?.let { image -> h = maxOf(h, BlueprintEngine.HeaderHeight + w * image.height / image.width) }
        look.agent?.let { h += agentHeight(it, w.toFloat()) }
        return dev.shibasis.reaktor.blueprint.BlueprintBody(ceil(w), ceil(h - node.pinHeader))
    }

    private fun agentHeight(agent: BlueprintAgent, width: Float): Float =
        retained(agentHeights, agent.copy(activity = BlueprintAgent.Activity.Assigned, otherAgents = 99) to width) {
            measuredAgentHeight(agent, width)
        }

    private fun measuredAgentHeight(agent: BlueprintAgent, width: Float): Float {
        if (agent.companions.isNotEmpty()) return MachineSignal.AgentBadge.size.value + MachineSignal.AgentBadge.gap.value * 2
        val hasPlanner = agent.planner != null && (!agent.planner.label.equals(agent.label, ignoreCase = true) || agent.planner.person != agent.person)
        val plannerRoom = if (hasPlanner) MachineSignal.AgentBadge.size.value + 14f else 0f
        val room = (width - MachineSignal.Space.s3.value * 2 - MachineSignal.AgentBadge.size.value - MachineSignal.AgentBadge.gap.value - plannerRoom).coerceAtLeast(48f)
        val style = type.style(MachineSignal.Type.body2, colors.textStrong)
        val states = BlueprintAgent.Activity.entries
            .map { agentBadgeState(agent.copy(activity = it, otherAgents = max(agent.otherAgents, 99))) }.filter(String::isNotBlank)
        val lines = listOfNotNull(states.maxOfOrNull { measure(it, style, room, 64).size.height },
            agentBadgeTuple(agent).takeIf(String::isNotBlank)?.let { measure(it, style, room, 64).size.height })
        val progressBar = 9f
        val text = lines.sum().toFloat() + MachineSignal.AgentBadge.gap.value * (lines.size - 1).coerceAtLeast(0) + progressBar
        return max(MachineSignal.AgentBadge.size.value, text) + MachineSignal.AgentBadge.gap.value * 2
    }

    private fun measureCard(card: Card, look: BlueprintCardLook, kept: CardPaint?, precomputedKey: PaintKey? = null): CardPaint {
        val key = precomputedKey ?: look.paintKey()
        val measured = kept?.takeIf { it.key == key }?.measured
            ?.takeIf { it.card.sameBody(card) }
            ?.copy(look = look, card = card) ?: worldMeasure(card, look)
        return CardPaint(key, measured.rows.smallest.toFloat(), measured)
    }

    private fun worldMeasure(card: Card, look: BlueprintCardLook): CardMeasure {
        renderTrace.faceMeasurements++
        val agentHeight = look.agent?.let { agentHeight(it, card.width.toFloat()) } ?: 0f
        val bodyHeight = (card.height.toFloat() - agentHeight).coerceAtLeast(0f)
        val columns = rowColumns(look)
        val content = rowContent(if (agentHeight == 0f) card else card.copy(height = bodyHeight.toDouble()), look, columns)
        val rows = if (look.agent == null) content else content.copy(height = card.height,
            smallest = min(content.smallest, MachineSignal.Type.body2.value.toDouble()), complete = content.complete && bodyHeight > 0)
        return CardMeasure(look, card, rows, bodyHeight, columns)
    }

    private fun codePinWidth(card: Card, pin: dev.shibasis.reaktor.blueprint.Pin): Float =
        card.width.toFloat() / if (card.pins.any {
            it.provides != pin.provides && kotlin.math.abs(it.y - pin.y) < BlueprintEngine.RowHeight
        }) 2 else 1

    private fun rowContent(card: Card, look: BlueprintCardLook, columns: List<Float>): PaintContent {
        val w = card.width.toFloat(); val h = card.height.toFloat()
        val texts = ArrayList<TextLayoutResult>()
        var smallest = Float.POSITIVE_INFINITY
        fun text(value: String, style: TextStyle, width: Float, lines: Int = 1): TextLayoutResult {
            val result = measure(value, style, width, lines)
            if (value.isNotEmpty()) { texts += result; smallest = min(smallest, style.fontSize.value) }
            return result
        }
        fun mark(value: BlueprintMark, meta: TextUnit = MachineSignal.Type.label) {
            measureMark(value, meta).text?.let { result -> texts += result; smallest = min(smallest, result.layoutInput.style.fontSize.value) }
        }
        var fits = true
        fun row(content: BlueprintPinLook, width: Float, middle: Double, sharedRow: Boolean = false) {
            val trailingMarks = if (sharedRow) content.marks.filter { it.kind != BlueprintMark.Kind.Dot } else content.marks
            val markWidth = trailingMarks.sumOf { measureMark(it).width.toDouble() + BlueprintEngine.RowHeight / 8 }.toFloat()
            val glyphWidth = if (content.icon == null) 0f else MachineSignal.Editor.smallIconSize.value + MachineSignal.Editor.controlGap.value
            val horizontalMargin = if (sharedRow) DetailRowGeometry.SharedHorizontalMargin else pinTextMargin
            val chipPad = if (content.chip) 8f else 0f
            if (width < horizontalMargin + markWidth + glyphWidth + chipPad) fits = false
            val rowStyle = if (content.chip) chipStyle else type.style(MachineSignal.Type.data, content.textColor, mono = !sharedRow)
            if (text(content.text, rowStyle, width - horizontalMargin - markWidth - glyphWidth - chipPad).size.height > BlueprintEngine.RowHeight) fits = false
            trailingMarks.forEach { mark(it) }
            if (middle + BlueprintEngine.RowHeight / 2 > h) fits = false
        }
        if (columns.isNotEmpty() && columns.sum() + MachineSignal.Space.s3.value * (columns.size - 1) + BlueprintEngine.RowHeight * 2 > w) fits = false
        look.rows.forEachIndexed { index, content ->
            val middle = BlueprintEngine.pinY(index, card.pinHeader)
            if (columns.isEmpty()) row(content.content, w, middle, sharedRow = true)
            else (listOf(content.content) + content.trailingCells).forEachIndexed { cell, value -> row(value, columns[cell] + pinTextMargin, middle) }
        }
        when (look.face) {
            BlueprintFace.Code -> {
                val marks = codeMarks(look, w)
                marks.forEach { (value, _) -> mark(value) }
                if (text(look.title, titleStyle, codeTitleWidth(look, w, marks)).size.height > 26) fits = false
                val folded = look.folded?.let { text(it, foldedStyle, w / 2) }
                if (text(look.subtitle, subtitleStyles[if (look.subtitleMono) 1 else 0], w - 18f - (folded?.let { it.size.width + 8f } ?: 0f)).size.height + 29 > h) fits = false
                if (folded != null && folded.size.height + 30 > h) fits = false
                card.pins.forEachIndexed { k, pin -> look.pins.getOrNull(k)?.takeIf { look.rows.none { it.id == pin.key } }?.let { content ->
                    row(content, codePinWidth(card, pin), pin.y)
                } }
            }
            BlueprintFace.Prose -> {
                val room = w - ProseInset - 12f - actionWidth(look)
                val marks = cardMarks(look, room - 48f, Blueprint.ProseMeta.sp)
                val used = markWidth(marks, 6f)
                if (used > room - 48f) fits = false
                marks.forEach { (value, _) -> mark(value, Blueprint.ProseMeta.sp) }
                look.eyebrow?.let { text(it.uppercase(), eyebrowStyle, room - used) }
                val title = proseTitle(card, look, room, h)
                if (title == null || title.size.height + 34f > h - proseFooter(look, room)) fits = false
                title?.let { texts += it; smallest = min(smallest, it.layoutInput.style.fontSize.value) }
                proseSubtitle(look, room)?.let { texts += it; smallest = min(smallest, it.layoutInput.style.fontSize.value) }
            }
        }
        return PaintContent(card.width, card.height, smallest.toDouble(), fits && texts.none { it.hasVisualOverflow })
    }

    private fun icon(vector: ImageVector) = icons.getOrPut(vector) { BlueprintIcon(vector) }

    private fun measure(value: String, style: TextStyle, width: Float, lines: Int = 1): TextLayoutResult =
        measurer.measure(value, style, TextOverflow.Ellipsis, maxLines = lines, constraints = Constraints(maxWidth = width.coerceIn(0f, 32760f).toInt()))

    private fun words(value: String, style: TextStyle, width: Float, lines: Int = 1): TextLayoutResult? {
        val whole = measure(value, style, width, lines)
        if (!whole.hasVisualOverflow) return whole
        val clipped = measurer.measure(value, style, TextOverflow.Clip, maxLines = lines, constraints = Constraints(maxWidth = width.coerceIn(0f, 32760f).toInt()))
        val end = clipped.getLineEnd(min(lines, clipped.lineCount) - 1)
        if (end <= 0) return null
        val split = end >= value.length || value[end].isWhitespace() || value[end - 1].isWhitespace()
        var shown = (if (split) value.take(end) else value.take(end).substringBeforeLast(' ', "")).trimEnd { it.isWhitespace() || it in Joiners }
        while (shown.isNotEmpty()) {
            measure("$shown…", style, width, lines).takeUnless { it.hasVisualOverflow }?.let { return it }
            shown = shown.substringBeforeLast(' ', "").trimEnd { it.isWhitespace() || it in Joiners }
        }
        return null
    }

    private fun headerPath(x: Float, y: Float, w: Float) = Path().apply {
        addRoundRect(RoundRect(x, y, x + w, y + 26f, topLeftCornerRadius = CornerRadius(MachineSignal.Radius.node.value), topRightCornerRadius = CornerRadius(MachineSignal.Radius.node.value)))
    }

    private fun cardBody(look: BlueprintCardLook) = look.fill ?: lerp(colors.card, look.tone, CardTint)

    private fun measureMark(mark: BlueprintMark, meta: TextUnit = MachineSignal.Type.label): Measured = when (mark.kind) {
        BlueprintMark.Kind.Dot -> Measured(7f, 7f, null)
        BlueprintMark.Kind.Tag -> {
            val ink = contrast.contrastInk(mark.color, colors)
            measurer.measure(mark.text.uppercase(), type.style(meta, ink, weight = FontWeight.Bold), maxLines = 1)
                .let { Measured(it.size.width + 8f, it.size.height + 2f, it) }
        }
        BlueprintMark.Kind.Badge -> measurer.measure(mark.text, type.style(meta, colors.textStrong), maxLines = 1)
            .let { Measured(it.size.width + BlueprintBadgeStyle.HorizontalPadding * 2 + BlueprintBadgeStyle.DotRoom, max(BlueprintBadgeStyle.MinHeight, it.size.height.toFloat()), it) }
        BlueprintMark.Kind.Pill -> measurer.measure(mark.text, type.style(meta, colors.textStrong, mono = true), maxLines = 1)
            .let { Measured(it.size.width + 10f, it.size.height + 2f, it) }
    }

    private fun DrawScope.drawMark(mark: BlueprintMark, measured: Measured, x: Float, y: Float) {
        val size = Size(measured.width, measured.height)
        when (mark.kind) {
            BlueprintMark.Kind.Dot, BlueprintMark.Kind.Tag -> drawRoundRect(mark.color, Offset(x, y), size, CornerRadius(3f))
            BlueprintMark.Kind.Badge -> drawRoundRect(mark.color.copy(alpha = BlueprintBadgeStyle.Tint), Offset(x, y), size, CornerRadius(BlueprintBadgeStyle.Radius))
            BlueprintMark.Kind.Pill -> drawRoundRect(mark.color.copy(alpha = .28f), Offset(x, y), size, CornerRadius(8f))
        }
        if (mark.kind == BlueprintMark.Kind.Badge) {
            drawCircle(mark.color, BlueprintBadgeStyle.DotRadius, Offset(x + BlueprintBadgeStyle.HorizontalPadding + BlueprintBadgeStyle.DotRadius, y + measured.height / 2))
        }
        measured.text?.let {
            val left = if (mark.kind == BlueprintMark.Kind.Badge) x + BlueprintBadgeStyle.HorizontalPadding + BlueprintBadgeStyle.DotRoom else x + (measured.width - it.size.width) / 2
            paint(it, left, y + (measured.height - it.size.height) / 2)
        }
    }

    private fun markWidth(marks: List<Pair<BlueprintMark, Measured>>, gap: Float) =
        marks.sumOf { (_, measured) -> measured.width.toDouble() + gap }.toFloat()

    private fun codeTitleLeft(look: BlueprintCardLook): Float =
        if (look.choice != null || look.icon != null) 28f else 10f

    private fun codeMarks(look: BlueprintCardLook, width: Float) =
        cardMarks(look, width - (codeTitleLeft(look) + 8f) - 48f - actionWidth(look))

    private fun codeTitleWidth(look: BlueprintCardLook, width: Float, marks: List<Pair<BlueprintMark, Measured>>) =
        width - (codeTitleLeft(look) + 8f) - markWidth(marks, 6f) - actionWidth(look)

    private fun placedMark(mark: BlueprintMark, measured: Measured, left: Float, center: Float) =
        PlacedMark(mark, measured, Rect(Offset(left, center - measured.height / 2), Size(measured.width, measured.height)))

    private fun codeMarkSlots(look: BlueprintCardLook, marks: List<Pair<BlueprintMark, Measured>>, titleWidth: Float): List<PlacedMark> {
        var left = codeTitleLeft(look) + max(titleWidth, 0f) + 6f
        return marks.map { (mark, measured) ->
            placedMark(mark, measured, left, 13f).also { left += measured.width + 6f }
        }
    }

    private fun DrawScope.drawHeaderMarks(marks: List<PlacedMark>, x: Float, y: Float) {
        marks.forEach { (mark, measured, bounds) -> drawMark(mark, measured, x + bounds.left, y + bounds.top) }
    }

    fun cardHeaderSlots(card: Card, look: BlueprintCardLook, dimmed: Boolean): BlueprintHeaderSlots {
        val width = card.width.toFloat()
        val title: BlueprintTitleSlot?
        val marks: List<PlacedMark>
        if (look.face == BlueprintFace.Prose) {
            val right = width - 12f - actionWidth(look)
            val room = right - ProseInset
            marks = proseMarks(look, right)
            title = look.titleContent?.let {
                val bodyHeight = (card.height.toFloat() - (look.agent?.let { agentHeight(it, width) } ?: 0f)).coerceAtLeast(0f)
                val text = proseTitle(card, look, room, bodyHeight)
                val style = text?.layoutInput?.style ?: proseTitles.last()
                BlueprintTitleSlot(Rect(ProseInset, 34f, right, proseTitleBottom(card, look, bodyHeight)), style, centered = false)
            }
        } else {
            val measured = codeMarks(look, width)
            val room = codeTitleWidth(look, width, measured)
            val titleLeft = codeTitleLeft(look)
            marks = codeMarkSlots(look, measured, room)
            title = look.titleContent?.let { BlueprintTitleSlot(Rect(titleLeft, 0f, titleLeft + room, 26f), titleStyle, centered = true) }
        }
        val shownTitle = if (!dimmed) title else title?.let {
            it.copy(style = it.style.copy(color = it.style.color.copy(alpha = it.style.color.alpha * dimPaint.alpha)))
        }
        return BlueprintHeaderSlots(shownTitle, marks.filter { it.mark in look.markContent }.map(PlacedMark::slot))
    }

    private fun DrawScope.drawDetail(card: Card, look: BlueprintCardLook, x: Float, y: Float, bodyHeight: Float, columns: List<Float>) {
        val w = card.width.toFloat(); val h = card.height.toFloat()
        val outline = Path().apply { addRoundRect(RoundRect(x, y, x + w, y + h, CornerRadius(MachineSignal.Radius.node.value))) }
        drawPath(outline, if (look.image != null) look.fill ?: colors.card else cardBody(look))
        if (look.image == null) {
            drawPath(headerPath(x, y, w), cardBody(look))
            clipPath(outline) { drawRect(look.tone, Offset(x, y), Size(DetailStripe, h)) }
            if (look.rows.isNotEmpty() || card.pins.isNotEmpty()) {
                drawLine(colors.line.copy(alpha = 0.24f), Offset(x + DetailStripe, y + card.pinHeader.toFloat() - 2f), Offset(x + w - 1f, y + card.pinHeader.toFloat() - 2f), strokeWidth = 0.75f)
            }
        }
        if (look.choice == null) look.icon?.let { icon(it).draw(this, x + 8f, y + 6f, 14f, look.tone) }
        val marks = codeMarks(look, w)
        val titleWidth = codeTitleWidth(look, w, marks)
        if (look.titleContent == null) {
            val title = measure(look.title, titleStyle, titleWidth)
            paint(title, x + codeTitleLeft(look), y + (26f - title.size.height) / 2)
        }
        drawHeaderMarks(codeMarkSlots(look, marks, titleWidth), x, y)
        val folded = look.folded?.let { measure(it, foldedStyle, w / 2) }
        paint(measure(look.subtitle, subtitleStyles[if (look.subtitleMono) 1 else 0], w - 18f - (folded?.let { it.size.width + 8f } ?: 0f)), x + 10f, y + 29f)
        drawScreenshot(look.image, x, y, w, bodyHeight, look.muted)
        look.image?.let { image ->
            look.imageHighlight?.intersect(Rect(0f, 0f, 1f, 1f))?.takeUnless { it.isEmpty }?.let { rect ->
                val bounds = screenshotBounds(image, x, y, w, bodyHeight)
                drawRect(accent.copy(alpha = .22f), Offset(bounds.left + rect.left * bounds.width, bounds.top + rect.top * bounds.height),
                    Size(rect.width * bounds.width, rect.height * bounds.height))
            }
        }
        drawRows(card, look, x, y, columns)
        folded?.let { paint(it, x + w - 8f - it.size.width, y + 30f) }
        drawProgress(look, x, y, w, bodyHeight)
        drawBorder(look.selected, look.outline, x, y, w, h)
    }

    private fun DrawScope.drawProgress(look: BlueprintCardLook, x: Float, y: Float, w: Float, h: Float) {
        // When an agent badge is mounted, BlueprintAgentBadge renders the progress bar right beside the icon;
        // draw the card-bottom progress track when no agent badge owns it (or for non-agent cards).
        if (!ProseFooter.hasTrack(look)) return
        look.progress?.let { progress ->
            val gap = ProseFooter.TrackInset
            val height = ProseFooter.TrackHeight
            val trackW = (w - gap * 2).coerceAtLeast(1f)
            val top = y + ProseFooter.trackTop(h)
            val radius = CornerRadius(height / 2f)
            drawRoundRect(colors.canvas.copy(alpha = 0.52f), Offset(x + gap, top), Size(trackW, height), radius)
            val clamped = progress.coerceIn(0f, 1f)
            if (clamped > 0f) {
                drawRoundRect(look.tone, Offset(x + gap, top), Size(max(height, trackW * clamped).coerceAtMost(trackW), height), radius)
            }
        }
    }

    private fun DrawScope.drawRows(card: Card, look: BlueprintCardLook, x: Float, y: Float, columns: List<Float>) {
        val oneSided = card.pins.all { it.provides } || card.pins.none { it.provides }
        look.rows.forEachIndexed { index, row ->
            val middle = y + BlueprintEngine.pinY(index, card.pinHeader).toFloat()
            if (columns.isEmpty()) drawRowContent(false, row.content, x, middle, card.width.toFloat(), sharedRow = true)
            else {
                var left = x + BlueprintEngine.RowHeight.toFloat()
                (listOf(row.content) + row.trailingCells).forEachIndexed { cell, content ->
                    drawRowContent(false, content, left - pinTextMargin + MachineSignal.Space.s0_5.value, middle, columns[cell] + pinTextMargin)
                    left += columns[cell] + MachineSignal.Space.s3.value
                }
            }
        }
        val rowIds = look.rows.mapTo(HashSet()) { it.id }
        card.pins.forEachIndexed { k, pin -> look.pins.getOrNull(k)?.let { row ->
            val width = if (look.face == BlueprintFace.Code) codePinWidth(card, pin) else card.width.toFloat() / if (oneSided) 1 else 2
            val left = x + if (pin.provides) card.width.toFloat() - width else 0f
            if (pin.key in rowIds) {
                if (row.connected) drawPinAnchor(pin.provides, row, left, y + pin.y.toFloat(), width)
            } else {
                drawPin(pin.provides, row, left, y + pin.y.toFloat(), width)
            }
        } }
    }

    private fun DrawScope.drawTitled(i: Int, card: Card, look: BlueprintCardLook, name: String, x: Float, y: Float) {
        val w = card.width.toFloat(); val h = card.height.toFloat()
        val radius = CornerRadius(MachineSignal.Radius.node.value)
        if (isCardSuppressedBySummaryPlate(i, activeZoom())) return
        val bodyFill = lerp(look.fill ?: colors.card, look.tone, if (contrast.isLight) 0.05f else 0.10f)
        val outline = Path().apply { addRoundRect(RoundRect(x, y, x + w, y + h, radius)) }
        drawPath(outline, bodyFill)
        clipPath(outline) { drawRect(look.tone, Offset(x, y), Size(TitledStripe, h)) }
        val restingAlpha = if (contrast.isLight) BlueprintContrast.LightTitledBorderAlpha else BlueprintContrast.DarkTitledBorderAlpha
        drawBorder(false, look.outline ?: look.tone.copy(alpha = restingAlpha), x, y, w, h, bold = false)
        // At level == 1, Pass 1 of cardLabels() draws crisp, Retina-sharp screen-space titles clipped
        // strictly inside each card's screen bounds, so skip blurry world-space text here to prevent double-text.
        if (shouldShowScreenCardLabels(1, camera?.zoom ?: 1.0, mapDetail)) return
        val contentLeft = x + TitledStripe + TitledInset
        val textWidth = (w - TitledStripe - TitledInset * 2).toInt().coerceAtLeast(1)
        val badgeText = titledBadge(name, look)
        val badgeLayout = badgeText?.takeIf { h >= 64f }?.let {
            measurer.measure(it, titledBadgeStyle, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = textWidth))
        }
        val badgeHeight = badgeLayout?.let { it.size.height + 6f } ?: 0f
        val availableHeight = (h - TitledVerticalInset * 2 - badgeHeight).coerceAtLeast(1f)
        val formatted = formatTitledLabel(name)
        val maxLines = if (availableHeight >= 46f) 2 else 1
        var lastMeasured: TextLayoutResult? = null
        var titleLayout: TextLayoutResult? = null
        for (candidate in titledStyles) {
            val lines = min(maxLines, (availableHeight / candidate.lineHeight.value).toInt().coerceAtLeast(1))
            val measured = measurer.measure(formatted, candidate, TextOverflow.Ellipsis, maxLines = lines, constraints = Constraints(maxWidth = textWidth))
            lastMeasured = measured
            if (!measured.hasVisualOverflow && measured.size.height <= availableHeight) {
                titleLayout = measured
                break
            }
        }
        val finalTitle = titleLayout ?: lastMeasured ?: return
        val totalHeight = finalTitle.size.height + badgeHeight
        val startY = y + ((h - totalHeight) / 2f).coerceAtLeast(TitledVerticalInset)
        paint(finalTitle, contentLeft, startY)
        badgeLayout?.let { badge ->
            val pillW = min(textWidth.toFloat(), badge.size.width + 10f)
            val pillH = badge.size.height + 4f
            val pillY = startY + finalTitle.size.height + 4f
            drawRoundRect(
                colors.surface.copy(alpha = .72f),
                Offset(contentLeft, pillY),
                Size(pillW, pillH),
                CornerRadius(4f),
            )
            paint(badge, contentLeft + 5f, pillY + 2f)
        }
    }

    private fun DrawScope.drawBorder(selected: Boolean, outline: Color?, x: Float, y: Float, w: Float, h: Float, bold: Boolean = false) {
        val border = when { selected -> 2.4f; bold -> 2.6f; outline != null -> 1.8f; else -> if (contrast.isLight) 1.2f else 1.4f }
        val restingEdge = if (contrast.isLight) contrast.cardBorderColor else lerp(colors.line, colors.lineStrong, 0.36f).copy(alpha = 0.86f)
        val edge = outline ?: if (selected) accent else restingEdge
        drawRoundRect(edge, Offset(x + border / 2, y + border / 2), Size(w - border, h - border), CornerRadius(MachineSignal.Radius.node.value - border / 2), style = Stroke(border))
        if (selected && outline != null) drawRoundRect(colors.textStrong, Offset(x + 4f, y + 4f), Size(w - 8f, h - 8f), CornerRadius((MachineSignal.Radius.node.value - 4f).coerceAtLeast(0f)), style = Stroke(1.6f))
    }

    private fun DrawScope.proseBody(look: BlueprintCardLook, x: Float, y: Float, w: Float, h: Float) {
        val outline = Path().apply { addRoundRect(RoundRect(x, y, x + w, y + h, CornerRadius(MachineSignal.Radius.node.value))) }
        drawPath(outline, cardBody(look))
        clipPath(outline) { drawRect(look.tone, Offset(x, y), Size(Stripe, h)) }
    }

    /** Where the title has to end: above the first pin that prints a row, or above the foot. A bare pin prints nothing. */
    private fun proseTitleBottom(card: Card, look: BlueprintCardLook, height: Float): Float =
        card.pins.filterIndexed { k, pin -> pin.y > BlueprintEngine.HeaderHeight && look.pins.getOrNull(k) != null }
            .minOfOrNull { it.y - BlueprintEngine.RowHeight / 2 - BlueprintEngine.RowHeight / 3 }?.toFloat()
            ?: (height - proseFooter(look, card.width.toFloat() - ProseInset - 12f - actionWidth(look)))

    private val subtitleLayouts = LinkedHashMap<Pair<String, Float>, TextLayoutResult?>()
    private val titleLayouts = LinkedHashMap<List<Any?>, TextLayoutResult?>()
    private val agentHeights = LinkedHashMap<Pair<dev.shibasis.reaktor.blueprint.BlueprintAgent, Float>, Float>()

    private fun <K, V> retained(cache: LinkedHashMap<K, V>, key: K, measure: () -> V): V {
        if (cache.containsKey(key)) return cache.getValue(key)
        val result = measure()
        cache[key] = result
        if (cache.size > MapTextCache) cache.remove(cache.keys.first())
        return result
    }

    private fun proseSubtitle(look: BlueprintCardLook, room: Float): TextLayoutResult? =
        retained(subtitleLayouts, look.subtitle to room) { look.subtitle.takeIf(String::isNotEmpty)?.let { measure(it, footerStyle, room, SubtitleLines) } }

    private fun proseFooter(look: BlueprintCardLook, room: Float): Float =
        ProseFooter.room(look, proseSubtitle(look, room)?.wrapHeight() ?: 0f)

    private fun TextLayoutResult.wrapHeight(): Float = getLineBottom(lineCount - 1) - getLineBottom(0)

    private fun proseTitle(card: Card, look: BlueprintCardLook, width: Float, height: Float): TextLayoutResult? =
        retained(titleLayouts, listOf(look.title, width, proseTitleBottom(card, look, height))) {
            Blueprint.ProseTitles.indices.firstNotNullOfOrNull { k ->
                measure(look.title, proseTitles[k], width, ProseLines[k]).takeUnless {
                    it.hasVisualOverflow || it.size.height + 34f > proseTitleBottom(card, look, height)
                }
            }
        }

    private fun proseMarks(look: BlueprintCardLook, right: Float): List<PlacedMark> {
        val marks = cardMarks(look, right - ProseInset - 48f, Blueprint.ProseMeta.sp)
        var at = right
        return buildList {
            for ((mark, measured) in marks.asReversed()) {
                if (at - measured.width < ProseInset + 48f) break
                at -= measured.width
                add(placedMark(mark, measured, at, 18f))
                at -= 6f
            }
        }
    }

    private fun DrawScope.drawProse(card: Card, look: BlueprintCardLook, x: Float, y: Float, bodyHeight: Float, columns: List<Float>) {
        val w = card.width.toFloat(); val h = card.height.toFloat()
        proseBody(look, x, y, w, h)
        drawScreenshot(look.image, x, y, w, bodyHeight, look.muted)
        look.icon?.let { icon(it).draw(this, x + MachineSignal.Space.s2.value, y + MachineSignal.Space.s2.value, MachineSignal.Editor.smallIconSize.value, look.tone) }
        val left = x + ProseInset
        val right = w - 12f - actionWidth(look)
        val room = right - ProseInset
        val marks = proseMarks(look, right)
        drawHeaderMarks(marks, x, y)
        val eyebrowLeft = if (look.icon != null) {
            MachineSignal.Space.s2.value + MachineSignal.Editor.smallIconSize.value + MachineSignal.Space.s1.value
        } else {
            ProseInset
        }
        val eyebrowWidth = (marks.lastOrNull()?.let { it.bounds.left - 6f } ?: right) - eyebrowLeft
        look.eyebrow?.let { eyebrow -> words(eyebrow.uppercase(), eyebrowStyle, eyebrowWidth)?.let { paint(it, x + eyebrowLeft, y + 11f) } }
        if (look.titleContent == null) {
            val maxBottom = proseTitleBottom(card, look, bodyHeight)
            val fitted = proseTitle(card, look, room, bodyHeight)
            val title = fitted ?: (ProseLines.last() downTo 1).firstNotNullOfOrNull { maxLines ->
                words(look.title, proseTitles.last(), room, maxLines)
                    ?.takeIf { maxLines == 1 || it.size.height + 34f <= maxBottom }
            }
            title?.let { paint(it, left, y + 34f) }
        }
        proseSubtitle(look, room)?.let { paint(it, left, y + ProseFooter.textTop(look, bodyHeight, it.wrapHeight())) }
        drawRows(card, look, x, y, columns)
        drawProgress(look, x, y, w, bodyHeight)
        drawBorder(look.selected, look.outline, x, y, w, h)
    }

    private fun DrawScope.drawScreenshot(image: androidx.compose.ui.graphics.ImageBitmap?, x: Float, y: Float, w: Float, h: Float, muted: Boolean) {
        image ?: return
        if (h <= BlueprintEngine.HeaderHeight) return
        val bounds = screenshotBounds(image, x, y, w, h)
        val path = Path().apply { addRoundRect(RoundRect(x, y, x + w, y + h, CornerRadius(MachineSignal.Radius.node.value))) }
        clipPath(path) {
            drawImage(image, dstOffset = IntOffset(bounds.left.toInt(), bounds.top.toInt()),
                dstSize = IntSize(bounds.width.toInt().coerceAtLeast(1), bounds.height.toInt().coerceAtLeast(1)),
                alpha = if (muted) .25f else 1f, filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
        }
    }

    private fun screenshotBounds(image: androidx.compose.ui.graphics.ImageBitmap, x: Float, y: Float, w: Float, h: Float): Rect {
        val top = BlueprintEngine.HeaderHeight.toFloat()
        val scale = min(w / image.width, (h - top).coerceAtLeast(0f) / image.height)
        val width = image.width * scale
        val height = image.height * scale
        return Rect(x + (w - width) / 2, y + top, x + (w + width) / 2, y + top + height)
    }

    private fun DrawScope.drawPin(provides: Boolean, pin: BlueprintPinLook, x: Float, middle: Float, width: Float) {
        if (pin.connected) drawPinAnchor(provides, pin, x, middle, width)
        drawRowContent(provides, pin, x, middle, width)
    }

    private fun DrawScope.drawPinAnchor(provides: Boolean, pin: BlueprintPinLook, x: Float, middle: Float, width: Float) {
        if (pin.choice != null) return
        val centerX = if (provides) {
            x + width - DetailRowGeometry.RightPortCenterInset
        } else {
            x + DetailRowGeometry.LeftPortCenterInset
        }
        val dot = Offset(centerX, middle)
        val strokeRadius = DetailRowGeometry.PortRadius - DetailRowGeometry.PortStrokeWidth / 2f
        if (pin.filled) {
            drawCircle(pin.color, DetailRowGeometry.PortRadius, dot)
        } else {
            drawCircle(colors.card, strokeRadius, dot)
            drawCircle(pin.color, strokeRadius, dot, style = Stroke(DetailRowGeometry.PortStrokeWidth))
        }
    }

    private fun DrawScope.drawRowContent(provides: Boolean, pin: BlueprintPinLook, x: Float, middle: Float, width: Float, sharedRow: Boolean = false) {
        val gap = BlueprintEngine.RowHeight.toFloat() / 8
        val (dotMarks, trailingMarksRaw) = if (sharedRow) {
            pin.marks.partition { it.kind == BlueprintMark.Kind.Dot }
        } else {
            emptyList<BlueprintMark>() to pin.marks
        }
        val lanes = if (sharedRow) DetailRowGeometry.sharedRowLanes(x, middle, width, dotMarks.size) else null
        if (lanes != null && dotMarks.isNotEmpty()) {
            val tickRadius = CornerRadius(DetailRowGeometry.TickWidth / 2f)
            lanes.ticks.forEachIndexed { idx, rect ->
                drawRoundRect(
                    dotMarks[idx].color,
                    Offset(rect.left, rect.top),
                    Size(rect.width, rect.height),
                    tickRadius,
                )
            }
        }
        val marks = trailingMarksRaw.map { it to measureMark(it) }
        val markWidth = marks.sumOf { it.second.width.toDouble() }.toFloat() + gap * marks.size
        val glyphSize = MachineSignal.Editor.smallIconSize.value
        val glyphWidth = if (pin.icon == null) 0f else glyphSize + MachineSignal.Editor.controlGap.value
        val chipPad = if (pin.chip) 8f else 0f
        val availableWidth = if (lanes != null) {
            (lanes.textRight - lanes.textLeft - markWidth - glyphWidth - chipPad).coerceAtLeast(0f)
        } else {
            (width - pinTextMargin - markWidth - glyphWidth - chipPad).coerceAtLeast(BlueprintEngine.RowHeight.toFloat())
        }
        val rowStyle = if (pin.chip) chipStyle else type.style(MachineSignal.Type.data, pin.textColor, mono = !sharedRow)
        val text = measure(pin.text, rowStyle, availableWidth)
        val box = text.size.width + chipPad
        val left = when {
            provides -> x + width - 20f - box - markWidth
            lanes != null -> lanes.textLeft + glyphWidth
            else -> x + 20f + glyphWidth
        }
        pin.icon?.let { icon(it).draw(this, left - glyphWidth, middle - glyphSize / 2, glyphSize, pin.color) }
        val top = middle - text.size.height / 2f
        if (pin.chip) drawRoundRect(pin.color.copy(alpha = .2f), Offset(left, top), Size(box, text.size.height.toFloat()), CornerRadius(3f))
        paint(text, left + if (pin.chip) 4f else 0f, top)
        var markLeft = left + box + gap
        marks.forEach { (mark, measured) ->
            drawMark(mark, measured, markLeft, middle - measured.height / 2)
            markLeft += measured.width + gap
        }
    }

    private fun captions(frame: Frame) = frame.detail.filter { it.isNotBlank() && it != frame.label }

    private fun caption(entries: List<String>, shown: Int) =
        entries.take(shown).joinToString(" · ") + if (shown in 1 until entries.size) " · +${entries.size - shown}" else ""

    private fun plate(i: Int, frame: Frame): FramePlate {
        if (platesOf !== frames) { plates = arrayOfNulls(frames.size); plateHeaders = arrayOfNulls(frames.size); platesOf = frames }
        plates[i]?.let { if (it.key == framePaintKeys[i]) return it }
        return FramePlate(framePaintKeys[i], captions(frame)).also { plates[i] = it }
    }

    private fun frameHeader(frame: Frame, look: BlueprintFrameLook, height: Float = BlueprintEngine.FrameTop.toFloat(), captions: Int = -1): FrameHeader {
        val left = 34f
        val right = frame.width.toFloat() - 12f
        val controls = look.marks.filter { it in look.markContent }.distinct().map { it to measureMark(it) }
        val textRight = right - markWidth(controls, 8f)
        val entries = captions(frame)
        val titleRoom = (textRight - left).coerceAtLeast(0f)
        val titleText = measure(frame.label, headerStyles[0], titleRoom)
        val titleWidth = if (look.titleContent == null) titleText.size.width.toFloat() else {
            val infoRoom = listOf(look.count, entries.joinToString(" · ")).mapIndexed { i, value ->
                measure(value, headerStyles[i + 1], titleRoom).size.width + 8f
            }.sum().coerceAtMost(titleRoom / 3f)
            minOf(maxOf(titleText.size.width.toFloat(), BlueprintEngine.CardWidth.toFloat() / 3f), titleRoom - infoRoom)
        }
        val title = BlueprintTitleSlot(Rect(left, 0f, left + titleWidth, height), headerStyles[0], centered = true)
        var at = title.bounds.right + 8f
        val labels = ArrayList<Pair<TextLayoutResult, Float>>()
        if (look.titleContent == null) labels += titleText to left
        fun place(value: String, style: TextStyle) {
            val text = measure(value, style, PlateRoom.toFloat()).takeIf { it.size.width <= textRight - at }
            text?.let { labels += it to at }
            at += (text?.size?.width ?: 0) + 8f
        }
        place(look.count, headerStyles[1])
        val meter = look.progress?.let { Rect(at, (height - MeterHeight) / 2, at + MeterWidth, (height + MeterHeight) / 2) }?.takeIf { it.right <= textRight }
        meter?.let { at = it.right + 8f }
        val whole = if (captions >= 0) captions.coerceAtMost(entries.size)
            else (entries.size downTo 1).firstOrNull { measure(caption(entries, it), headerStyles[2], PlateRoom.toFloat()).size.width <= textRight - at } ?: 0
        place(caption(entries, whole), headerStyles[2])
        val marks = buildList {
            for (mark in look.marks) {
                if (at >= textRight) break
                if (mark in look.markContent) continue
                val measured = measureMark(mark)
                if (controls.isNotEmpty() && at + measured.width > textRight) continue
                add(placedMark(mark, measured, at, height / 2))
                at += measured.width + 8f
            }
            at = minOf(at, textRight + 8f)
            controls.forEach { (mark, measured) ->
                if (at >= left && at + measured.width <= right) add(placedMark(mark, measured, at, height / 2))
                at += measured.width + 8f
            }
        }
        val extent = maxOf(title.bounds.right, labels.filter { it.first.size.width > 0 }.maxOfOrNull { (text, x) -> x + text.size.width } ?: 0f, marks.maxOfOrNull { it.bounds.right } ?: 0f, meter?.right ?: 0f) + 12f
        return FrameHeader(title, labels, marks, extent, meter)
    }

    private fun slots(header: FrameHeader, look: BlueprintFrameLook) = BlueprintHeaderSlots(header.title.takeIf { look.titleContent != null },
        header.marks.filter { it.mark in look.markContent }.map(PlacedMark::slot))

    fun frameHeaderSlots(frame: Frame, look: BlueprintFrameLook): BlueprintHeaderSlots =
        slots(frameHeader(frame, look, height = if (frame.parent != null) NestedHeaderBandHeight else BlueprintEngine.FrameTop.toFloat()), look)

    fun frameLabelSlots(i: Int, look: BlueprintFrameLook): BlueprintHeaderSlots? = plateHeaders.getOrNull(i)?.let { slots(it, look) }

    val frameLabels = object : State<List<Rect?>> { override val value get() = placedFrameLabels }
    private var plates = arrayOfNulls<FramePlate>(0)
    private var plateHeaders = arrayOfNulls<FrameHeader>(0)
    private var platesOf: List<Frame>? = null

    private fun DrawScope.drawHeader(frame: Frame, look: BlueprintFrameLook, x: Float, y: Float) {
        if (frame.parent != null) {
            val bandH = NestedHeaderBandHeight
            val w = frame.width.toFloat()
            val isMuted = frame.muted || look.muted
            val tone = when {
                look.selected -> accent
                isMuted -> lerp(contrast.frameOutlineColor, look.lit ?: contrast.frameOutlineColor, 0.55f)
                else -> look.lit ?: contrast.frameOutlineColor
            }
            val radius = CornerRadius(MachineSignal.Radius.panel.value)
            val strokeW = if (look.selected) 2f else 1.4f
            val inset = strokeW / 2f
            val bandPath = Path().apply {
                addRoundRect(
                    RoundRect(
                        left = x + inset,
                        top = y + inset,
                        right = x + w - inset,
                        bottom = y + bandH - inset,
                        topLeftCornerRadius = radius,
                        topRightCornerRadius = radius,
                    ),
                )
            }
            val bandFill = lerp(
                if (contrast.isLight) colors.surface else colors.raised,
                tone,
                if (isMuted) 0.08f else if (contrast.isLight) 0.14f else 0.20f,
            )
            drawPath(bandPath, bandFill)
            clipPath(bandPath) {
                drawRect(
                    tone.copy(alpha = if (isMuted) 0.52f else 0.90f),
                    Offset(x + inset, y + inset),
                    Size(4f, bandH - inset * 2f),
                )
            }
            val borderAlpha = when {
                look.selected -> 0.96f
                isMuted -> if (contrast.isLight) 0.58f else 0.46f
                else -> if (contrast.isLight) 0.78f else 0.72f
            }
            drawPath(bandPath, tone.copy(alpha = borderAlpha), style = Stroke(strokeW))
            drawLine(
                tone.copy(alpha = if (isMuted) 0.34f else 0.48f),
                Offset(x + inset, y + bandH - 0.5f),
                Offset(x + w - inset, y + bandH - 0.5f),
                strokeWidth = 1f,
            )
            drawHeader(frameHeader(frame, look, height = bandH), x, y, bandH, look)
            return
        }
        val height = BlueprintEngine.FrameTop.toFloat()
        val header = frameHeader(frame, look, height = height)
        val scrimW = min(frame.width.toFloat() - 8f, header.extent).coerceAtLeast(0f)
        if (scrimW > 24f) {
            val tone = look.lit ?: contrast.frameOutlineColor
            val scrimFill = lerp(colors.surface, tone, 0.08f).copy(alpha = if (contrast.isLight) 0.88f else 0.84f)
            drawRoundRect(
                scrimFill,
                Offset(x + 4f, y + 5f),
                Size(scrimW, height - 10f),
                CornerRadius(MachineSignal.Radius.panel.value),
            )
        }
        drawHeader(header, x, y, height, look)
    }

    private fun DrawScope.drawHeader(header: FrameHeader, x: Float, y: Float, height: Float, look: BlueprintFrameLook) {
        icon(look.icon).draw(this, x + 12f, y + (height - 14f) / 2, 14f, look.lit ?: tint)
        header.labels.forEach { (text, at) -> paint(text, x + at, y + (height - text.size.height) / 2) }
        header.meter?.let { drawMeter(it.translate(x, y), look.progress ?: 0f, look.lit ?: tint) }
        drawHeaderMarks(header.marks, x, y)
    }

    /** A bar that is filled up to a [share]. Any progress at all shows, however small. */
    private fun DrawScope.drawMeter(bounds: Rect, share: Float, color: Color) {
        val round = CornerRadius(bounds.height / 2)
        drawRoundRect(colors.textMuted.copy(alpha = .28f), bounds.topLeft, bounds.size, round)
        val filled = bounds.width * share.coerceIn(0f, 1f)
        if (filled > 0f) drawRoundRect(color, bounds.topLeft, Size(max(filled, bounds.height), bounds.height), round)
    }

    private companion object {
        const val MARGIN = 2.0
        const val MeterWidth = 72f
        const val MeterHeight = 5f

        /** Share of the room above an area's cards that its docked name fills, and the largest letters it gets. */
        const val DockedShare = 0.5f
        const val DockedLetters = 22f

        /** The largest letters of a docked name while it is held at the edge of the view. */
        const val PinnedLetters = 14f
        const val DockedLine = 1.25f
        const val DockedClear = 0.42f
        const val DockedLines = 2
        const val DockedCount = 0.72f
        const val DockedGap = 10f
        const val DockedBar = 3f

        /** The bar in the colour of the area, with the space after it. */
        const val DockedMark = 9f

        /** Only an area narrower than this can be too narrow for the plate of its name. */
        const val DockedTight = 160f

        /** The narrowest a docked name is squeezed, even in a frame that is narrower still. */
        const val DockedRoom = 64f

        /** The shortest arrowhead that can still be seen, in pixels. */
        const val ArrowFloor = 7f
        const val Stripe = 5f
        const val DetailStripe = 3.5f
        const val ProseInset = 17f
        const val ProseLeading = 1.25
        const val CardTint = .10f
        const val OverviewTint = .16f
        const val FadedTint = .28f
        const val TitledTint = .24f
        const val TitledInset = 12f
        const val TitledVerticalInset = 10f
        const val TitledStripe = 8f
        val TitledFontSizes = floatArrayOf(26f, 22f, 19f, 16f, 14f)
        val ProseLines = intArrayOf(3, 4, 5)
        const val SubtitleLines = 2
        const val Joiners = ",;:·–-"
        const val PlateHeight = 28f
        const val PlateFloor = 96f
        const val PlateRoom = 16000.0
        const val MacroRestingLinkAlpha = 0.20f
        const val QuietMacroRestingLinkAlpha = 0.11f
        const val QuietRestingLinkAlphaLight = 0.14f
        const val QuietRestingLinkAlphaDark = 0.16f
        const val FocusedMuteFloor = 0.20f
        const val ExplicitLitAlpha = 0.85f
        const val NestedHeaderBandHeight = 32f
        const val SummaryPlateMinWidth = 32f
        const val SummaryPlateMinHeight = 22f
        const val SummaryPlateRadius = 6f
        const val CompactTitleOnlyMaxWidth = 104f
        const val CompactTitleOnlyHideWidth = 56f
        const val CompactTitleOnlyMinHeight = 18f
        val SuppressedCardKey = Any()
        val WhitespacePattern = Regex("\\s+")
    }
}

internal data class RowTickRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

internal data class RowPortCircle(val centerX: Float, val centerY: Float, val radius: Float) {
    val left: Float get() = centerX - radius
    val right: Float get() = centerX + radius
}

internal data class SharedRowLanes(
    val ticks: List<RowTickRect>,
    val leftPort: RowPortCircle,
    val textLeft: Float,
    val textRight: Float,
    val rightPort: RowPortCircle,
)

/** Disjoint horizontal and vertical lanes for shared detail rows guaranteeing zero overlap. */
internal object DetailRowGeometry {
    const val TickLeftInset = 2.0f
    const val TickWidth = 2.5f
    const val SingleTickHalfHeight = 5.0f
    const val SplitTickHeight = 4.75f
    const val SplitTickHalfGap = 0.75f
    const val LeftPortCenterInset = 11.5f
    const val RightPortCenterInset = 10.0f
    const val PortRadius = 3.2f
    const val PortStrokeWidth = 1.2f
    const val TextLeftInset = 19.0f
    const val TextRightInset = 22.0f
    const val SharedHorizontalMargin = TextLeftInset + TextRightInset

    fun sharedRowLanes(x: Float, middle: Float, width: Float, tickCount: Int): SharedRowLanes {
        val clamped = tickCount.coerceIn(0, 2)
        val tickX = x + TickLeftInset
        val ticks = when (clamped) {
            0 -> emptyList()
            1 -> listOf(RowTickRect(tickX, middle - SingleTickHalfHeight, TickWidth, SingleTickHalfHeight * 2f))
            else -> listOf(
                RowTickRect(tickX, middle - SplitTickHalfGap - SplitTickHeight, TickWidth, SplitTickHeight),
                RowTickRect(tickX, middle + SplitTickHalfGap, TickWidth, SplitTickHeight),
            )
        }
        val leftPort = RowPortCircle(x + LeftPortCenterInset, middle, PortRadius)
        val rightPort = RowPortCircle(x + width - RightPortCenterInset, middle, PortRadius)
        val textLeft = x + TextLeftInset
        val textRight = max(textLeft, x + width - TextRightInset)
        return SharedRowLanes(ticks, leftPort, textLeft, textRight, rightPort)
    }
}

internal fun summaryPlateSpineWidth(isLight: Boolean): Float = if (isLight) 3.0f else 2.5f

internal fun resolveZoomLevel(zoom: Double, levels: GraphLevels, previous: Int?): Int = when (previous) {
    0 -> if (zoom >= levels.farIn) 2 else if (zoom >= levels.meshIn) 1 else 0
    1 -> if (zoom < levels.meshOut) 0 else if (zoom >= levels.farIn) 2 else 1
    2 -> if (zoom < levels.meshOut) 0 else if (zoom < levels.farOut) 1 else 2
    else -> if (zoom < (levels.meshIn + levels.meshOut) / 2.0) 0 else if (zoom < (levels.farIn + levels.farOut) / 2.0) 1 else 2
}

/**
 * Intersects a summary plate with the visible viewport and carves out overlapping banners or UI
 * exclusions, picking the largest remaining readable rectangle so parent titles remain anchored.
 */
internal fun computeSummaryPlateVisibleRect(
    plateRect: Rect,
    viewportRect: Rect,
    exclusions: List<Rect>,
    banners: List<Rect>,
): Rect? {
    var current = Rect(
        max(plateRect.left, viewportRect.left),
        max(plateRect.top, viewportRect.top),
        min(plateRect.right, viewportRect.right),
        min(plateRect.bottom, viewportRect.bottom),
    )
    if (current.width <= 16f || current.height <= 12f) return null
    fun carve(obstacle: Rect): Rect? {
        if (!current.overlaps(obstacle)) return current
        val pad = 2f
        val topSlice = Rect(current.left, current.top, current.right, min(current.bottom, obstacle.top - pad))
        val bottomSlice = Rect(current.left, max(current.top, obstacle.bottom + pad), current.right, current.bottom)
        val leftSlice = Rect(current.left, current.top, min(current.right, obstacle.left - pad), current.bottom)
        val rightSlice = Rect(max(current.left, obstacle.right + pad), current.top, current.right, current.bottom)
        var best: Rect? = null
        var bestArea = 0f
        for (candidate in arrayOf(bottomSlice, topSlice, rightSlice, leftSlice)) {
            if (candidate.width > 16f && candidate.height > 12f) {
                val area = candidate.width * candidate.height
                if (area > bestArea) {
                    bestArea = area
                    best = candidate
                }
            }
        }
        return best
    }
    for (ex in exclusions) {
        current = carve(ex) ?: return null
    }
    for (banner in banners) {
        current = carve(banner) ?: return null
    }
    return current.takeIf { it.width > 16f && it.height > 12f }
}

/**
 * Inserts zero-width break opportunities after identifier delimiters and before camelCase boundaries
 * so dense map titles wrap on clean semantic tokens instead of splitting mid-word.
 */
internal fun formatTitledLabel(raw: String): String {
    if (raw.length <= 6) return raw
    val out = StringBuilder(raw.length + 8)
    for (i in raw.indices) {
        val ch = raw[i]
        if (i > 0) {
            val prev = raw[i - 1]
            val camelBoundary = prev.isLowerCase() && ch.isUpperCase()
            val acronymBoundary = i + 1 < raw.length && prev.isUpperCase() && ch.isUpperCase() && raw[i + 1].isLowerCase()
            if (camelBoundary || acronymBoundary) out.append('\u200B')
        }
        out.append(ch)
        if ((ch == '.' || ch == '/' || ch == '-' || ch == '_' || ch == ':') &&
            i + 1 < raw.length && !raw[i + 1].isWhitespace()
        ) {
            out.append('\u200B')
        }
    }
    return out.toString()
}
