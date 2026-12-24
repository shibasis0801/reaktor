package dev.shibasis.reaktor.blueprint

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.blueprint.canvas.sculpt.SculptSpec
import dev.shibasis.reaktor.blueprint.canvas.Area
import dev.shibasis.reaktor.blueprint.canvas.BlueprintAgentBadge
import dev.shibasis.reaktor.blueprint.canvas.BlueprintBadgeBounds
import dev.shibasis.reaktor.blueprint.canvas.BlueprintHeaderSlots
import dev.shibasis.reaktor.blueprint.canvas.BlueprintIcon
import dev.shibasis.reaktor.blueprint.canvas.markers.ZoomBand
import dev.shibasis.reaktor.blueprint.canvas.BlueprintOverviewCards
import dev.shibasis.reaktor.blueprint.canvas.BlueprintPainter
import dev.shibasis.reaktor.blueprint.canvas.BlueprintTextMeasurer
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.CanvasPulse
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.GraphHops
import dev.shibasis.reaktor.blueprint.canvas.GraphMarkers
import dev.shibasis.reaktor.blueprint.canvas.GraphNavigation
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import dev.shibasis.reaktor.blueprint.canvas.GraphView
import dev.shibasis.reaktor.blueprint.canvas.HopCursor
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.canvas.MapMarkerBatch
import dev.shibasis.reaktor.blueprint.canvas.MapTextCache
import dev.shibasis.reaktor.blueprint.canvas.Said
import dev.shibasis.reaktor.blueprint.canvas.at
import dev.shibasis.reaktor.blueprint.canvas.blueprintMotionCycle
import dev.shibasis.reaktor.blueprint.canvas.blueprintMotionEnabled
import dev.shibasis.reaktor.blueprint.canvas.measurementKey
import dev.shibasis.reaktor.blueprint.editor.EditorInk
import dev.shibasis.reaktor.blueprint.editor.EditorTool
import dev.shibasis.reaktor.blueprint.editor.Fold
import dev.shibasis.reaktor.blueprint.editor.FoldSeparator
import dev.shibasis.reaktor.blueprint.editor.Gesture
import dev.shibasis.reaktor.blueprint.editor.GraphEditor
import dev.shibasis.reaktor.blueprint.editor.GraphEditorLayer
import dev.shibasis.reaktor.blueprint.editor.Request
import dev.shibasis.reaktor.blueprint.editor.Selection
import dev.shibasis.reaktor.blueprint.editor.Spot
import dev.shibasis.reaktor.blueprint.graph.LocalGraphLevel
import dev.shibasis.reaktor.blueprint.layout.slots
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.TooltipState
import dev.shibasis.reaktor.surface.compose.ComposeFeedback
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.Popover
import dev.shibasis.reaktor.surface.compose.TipContent
import dev.shibasis.reaktor.surface.compose.Tooltip
import dev.shibasis.reaktor.surface.compose.TooltipAppearance
import dev.shibasis.reaktor.surface.compose.TooltipSlots
import dev.shibasis.reaktor.surface.compose.observedCombinedClickable
import dev.shibasis.reaktor.surface.compose.rememberLease
import dev.shibasis.reaktor.ui.machinesignal.LocalMachineSignalFonts
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.colors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val LocalBlueprintMapLabels = staticCompositionLocalOf { false }

/** Zoom changes sizes only: the same cards, ports and wires at every zoom, drawn as sculpted cards. */
val LocalBlueprintSizeOnly = staticCompositionLocalOf { false }

object Blueprint {
    val Container: Color @Composable get() = MachineSignal.colors.source
    val Live = MachineSignal.Status.Ok
    val Hop: Color @Composable get() = MachineSignal.colors.source
    val Rule: Color @Composable get() = MachineSignal.colors.entities.auth
    val Faint: Color @Composable get() = MachineSignal.colors.textStrong.copy(alpha = .16f)
    val Pulse = lerp(Live, Color.White, .8f)
    val ProseZoom = 0.01..2.5
    val ProseTitles = listOf(16.0, 14.0, 12.0)
    const val ProseMeta = 12.0

    fun link(
        tone: Color,
        highlighting: Boolean,
        lit: Boolean,
        cross: Boolean = false,
        signal: Boolean = false,
        moving: Boolean = false,
        pulse: Boolean = false,
        width: Float? = null,
        dash: Pair<Float, Float>? = null,
        lifted: Boolean = false,
        encoding: BlueprintVisualEncoding? = null,
    ): LinkStyle = LinkStyle(
        color = tone,
        alpha = when {
            encoding != null && (!highlighting || lit) -> BlueprintVisualEncoding.MEANING_BEARING_MIN_ALPHA
            !highlighting && cross && !signal -> 0.22f
            !highlighting -> if (signal) 0.95f else 0.6f
            lit -> 1f
            else -> 0.05f
        },
        width = when {
            lit -> maxOf(2.6f, encoding?.screenWidthDp ?: 0f)
            else -> width ?: encoding?.screenWidthDp ?: 1.5f
        },
        glow = when {
            encoding != null -> null
            lit -> tone.copy(alpha = .35f)
            pulse -> tone.copy(alpha = .3f)
            else -> null
        },
        dash = if (moving) 7f to 5f else dash ?: encoding?.effectiveDash(),
        flowing = moving,
        lifted = lifted,
        encoding = encoding,
        preserveContrast = encoding != null,
    )
}

@Composable
fun <K> BlueprintCanvas(
    layout: BlueprintLayout<K>,
    canvas: GraphCanvasState,
    highlight: Set<String>,
    selected: String?,
    linkStyle: (Link) -> LinkStyle,
    frameFaceProvider: FrameFaceProvider,
    cardFaceProvider: CardFaceProvider,
    lookRev: Long,
    onCardClick: (String) -> Unit,
    onLinkClick: (Link) -> Unit,
    onPaneClick: () -> Unit,
    modifier: Modifier = Modifier,
    faceStore: FaceStore = remember { FaceStore() },
    labels: Map<String, String> = emptyMap(),
    fitKey: Int = layout.key.hashCode() * 31 + layout.cards.keys.hashCode(),
    fitScene: Any? = fitKey,
    startInset: Dp = 0.dp,
    pulses: List<CanvasPulse> = emptyList(),
    glow: (String) -> Color? = { null },
    pinTip: (Card, Pin) -> BlueprintTip? = { _, _ -> null },
    onPinClick: ((Card, Pin) -> Unit)? = null,
    onCardOpen: ((String) -> Unit)? = null,
    onPinOpen: ((Card, Pin) -> Boolean)? = null,
    focusable: Boolean = false,
    port: PinRef? = null,
    editor: GraphEditor? = null,
    cardContent: (@Composable (Card) -> Unit)? = null,
    interaction: dev.shibasis.reaktor.blueprint.canvas.CanvasEditing? = null,
    initialFit: (() -> Unit)? = null,
    foldFaceProvider: ((Card, Fold) -> BlueprintCardLook?)? = null,
    editable: Boolean = true,
    onAgentOpen: (BlueprintAgent) -> Unit = {},
    opening: BlueprintOpening<K>? = null,
    onFrameClick: ((Frame) -> Unit)? = null,
    onFrameOpen: ((Frame) -> Unit)? = null,
    onGeometry: ((BlueprintLayout<K>, Double) -> Unit)? = null,
    labelExclusions: List<Rect> = emptyList(),
    focusLabels: Boolean = false,
    denseOverview: Boolean = false,
    subject: String? = null,
    topInset: Dp = TopInset,
    mapLayers: Boolean = false,
    mapDetail: Boolean = false,
    epoch: Long = LocalIslandEpoch.current,
) {
    val cards = remember(layout.cards.values) { layout.cards.values.toList() }
    val folds = editor?.folds.orEmpty()
    val tints = editor?.placement?.notes?.associate { it.id to it.tint }
    val containerTone = Blueprint.Container
    val mutedColor = MachineSignal.colors.textMuted
    val resolvedFold: ((Card, Fold) -> BlueprintCardLook?)? = if (folds.isEmpty()) null else { card, fold ->
        foldFaceProvider?.invoke(card, fold)
            ?: foldedPure(editor!!, card, fold, frameFaceProvider, containerTone, mutedColor)
    }
    val snapshot = faceStore.resolve(
        lookRev = lookRev,
        layoutKey = layout.key,
        cards = cards,
        frames = layout.frames,
        cardProvider = cardFaceProvider,
        frameProvider = frameFaceProvider,
        folds = folds,
        port = port,
        frameTints = tints,
        foldCardLook = resolvedFold,
    )
    BlueprintCanvasContent(
        layout = layout,
        cards = cards,
        looks = snapshot.cardLooks,
        frameLooks = snapshot.frameLooks,
        canvas = canvas,
        highlight = highlight,
        selected = selected,
        linkStyle = linkStyle,
        onCardClick = onCardClick,
        onLinkClick = onLinkClick,
        onPaneClick = onPaneClick,
        modifier = modifier,
        labels = labels,
        fitKey = fitKey,
        fitScene = fitScene,
        startInset = startInset,
        pulses = pulses,
        glow = glow,
        pinTip = pinTip,
        onPinClick = onPinClick,
        onCardOpen = onCardOpen,
        onPinOpen = onPinOpen,
        focusable = focusable,
        port = port,
        editor = editor,
        cardContent = cardContent,
        interaction = interaction,
        initialFit = initialFit,
        editable = editable,
        onAgentOpen = onAgentOpen,
        opening = opening,
        onFrameClick = onFrameClick,
        onFrameOpen = onFrameOpen,
        onGeometry = onGeometry,
        labelExclusions = labelExclusions,
        focusLabels = focusLabels,
        denseOverview = denseOverview,
        subject = subject,
        topInset = topInset,
        mapLayers = mapLayers,
        mapDetail = mapDetail,
        epoch = epoch,
    )
}

@Composable
fun <K> BlueprintCanvas(
    layout: BlueprintLayout<K>,
    canvas: GraphCanvasState,
    highlight: Set<String>,
    selected: String?,
    linkStyle: (Link) -> LinkStyle,
    frameLook: @Composable (Frame) -> BlueprintFrameLook,
    cardLook: @Composable (Card) -> BlueprintCardLook?,
    onCardClick: (String) -> Unit,
    onLinkClick: (Link) -> Unit,
    onPaneClick: () -> Unit,
    modifier: Modifier = Modifier,
    labels: Map<String, String> = emptyMap(),
    fitKey: Int = layout.key.hashCode() * 31 + layout.cards.keys.hashCode(),
    fitScene: Any? = fitKey,
    startInset: Dp = 0.dp,
    pulses: List<CanvasPulse> = emptyList(),
    glow: (String) -> Color? = { null },
    pinTip: (Card, Pin) -> BlueprintTip? = { _, _ -> null },
    onPinClick: ((Card, Pin) -> Unit)? = null,
    onCardOpen: ((String) -> Unit)? = null,
    onPinOpen: ((Card, Pin) -> Boolean)? = null,
    focusable: Boolean = false,
    port: PinRef? = null,
    editor: GraphEditor? = null,
    cardContent: (@Composable (Card) -> Unit)? = null,
    interaction: dev.shibasis.reaktor.blueprint.canvas.CanvasEditing? = null,
    initialFit: (() -> Unit)? = null,
    foldLook: (@Composable (Card, Fold) -> BlueprintCardLook?)? = null,
    editable: Boolean = true,
    onAgentOpen: (BlueprintAgent) -> Unit = {},
    opening: BlueprintOpening<K>? = null,
    onFrameClick: ((Frame) -> Unit)? = null,
    onFrameOpen: ((Frame) -> Unit)? = null,
    onGeometry: ((BlueprintLayout<K>, Double) -> Unit)? = null,
    labelExclusions: List<Rect> = emptyList(),
    focusLabels: Boolean = false,
    denseOverview: Boolean = false,
    subject: String? = null,
    topInset: Dp = TopInset,
    mapLayers: Boolean = false,
    mapDetail: Boolean = false,
    epoch: Long = LocalIslandEpoch.current,
) {
    val cards = remember(layout.cards.values) { layout.cards.values.toList() }
    val folds = editor?.folds.orEmpty()
    val looks = cards.map { card ->
        (folds[card.id]?.let { fold -> foldLook?.invoke(card, fold) ?: folded(editor!!, card, fold, frameLook) } ?: cardLook(card))?.let { look ->
            port?.takeIf { it.card == card.id }?.let { at ->
                look.copy(pins = look.pins.mapIndexed { k, pin -> pin?.copy(selected = card.pins.getOrNull(k)?.let { at.matches(card.id, it) } == true) })
            } ?: look
        }
    }
    val tints = editor?.placement?.notes?.associate { it.id to it.tint }
    val frameLooks = layout.frames.map { frame -> frameLook(frame).let { look -> tints?.get(frame.key)?.takeIf { it != 0L }?.let { look.copy(lit = Color(it.toInt())) } ?: look } }
    BlueprintCanvasContent(
        layout = layout,
        cards = cards,
        // An equal list keeps the previous instance, so the marker content capturing it is not invoked again.
        looks = remember(looks) { looks },
        frameLooks = remember(frameLooks) { frameLooks },
        canvas = canvas,
        highlight = highlight,
        selected = selected,
        linkStyle = linkStyle,
        onCardClick = onCardClick,
        onLinkClick = onLinkClick,
        onPaneClick = onPaneClick,
        modifier = modifier,
        labels = labels,
        fitKey = fitKey,
        fitScene = fitScene,
        startInset = startInset,
        pulses = pulses,
        glow = glow,
        pinTip = pinTip,
        onPinClick = onPinClick,
        onCardOpen = onCardOpen,
        onPinOpen = onPinOpen,
        focusable = focusable,
        port = port,
        editor = editor,
        cardContent = cardContent,
        interaction = interaction,
        initialFit = initialFit,
        editable = editable,
        onAgentOpen = onAgentOpen,
        opening = opening,
        onFrameClick = onFrameClick,
        onFrameOpen = onFrameOpen,
        onGeometry = onGeometry,
        labelExclusions = labelExclusions,
        focusLabels = focusLabels,
        denseOverview = denseOverview,
        subject = subject,
        topInset = topInset,
        mapLayers = mapLayers,
        mapDetail = mapDetail,
        epoch = epoch,
    )
}

@Composable
private fun <K> BlueprintCanvasContent(
    layout: BlueprintLayout<K>,
    cards: List<Card>,
    looks: List<BlueprintCardLook?>,
    frameLooks: List<BlueprintFrameLook>,
    canvas: GraphCanvasState,
    highlight: Set<String>,
    selected: String?,
    linkStyle: (Link) -> LinkStyle,
    onCardClick: (String) -> Unit,
    onLinkClick: (Link) -> Unit,
    onPaneClick: () -> Unit,
    modifier: Modifier,
    labels: Map<String, String>,
    fitKey: Int,
    fitScene: Any?,
    startInset: Dp,
    pulses: List<CanvasPulse>,
    glow: (String) -> Color?,
    pinTip: (Card, Pin) -> BlueprintTip?,
    onPinClick: ((Card, Pin) -> Unit)?,
    onCardOpen: ((String) -> Unit)?,
    onPinOpen: ((Card, Pin) -> Boolean)?,
    focusable: Boolean,
    port: PinRef?,
    editor: GraphEditor?,
    cardContent: (@Composable (Card) -> Unit)?,
    interaction: dev.shibasis.reaktor.blueprint.canvas.CanvasEditing?,
    initialFit: (() -> Unit)?,
    editable: Boolean,
    onAgentOpen: (BlueprintAgent) -> Unit,
    opening: BlueprintOpening<K>?,
    onFrameClick: ((Frame) -> Unit)?,
    onFrameOpen: ((Frame) -> Unit)?,
    onGeometry: ((BlueprintLayout<K>, Double) -> Unit)?,
    labelExclusions: List<Rect>,
    focusLabels: Boolean,
    denseOverview: Boolean,
    subject: String?,
    topInset: Dp,
    mapLayers: Boolean,
    mapDetail: Boolean,
    epoch: Long,
) {
    val mapLabels = LocalBlueprintMapLabels.current
    val sizeOnly = LocalBlueprintSizeOnly.current
    val options = LocalBlueprintMapOptions.current
    val boxes = remember(layout.frames, cards) { layout.frames + cards }
    val detailLevel by remember(canvas, sizeOnly) {
        derivedStateOf { if (sizeOnly) GraphPresentation.Detail else canvas.level(canvas.zoom) }
    }
    val dense = denseOverview && cards.size > BlueprintOverviewCards
    val paintLevel by remember(canvas, mapDetail, dense) {
        val band = ZoomBand()
        derivedStateOf { if (sizeOnly) GraphPresentation.Detail else band.level(canvas.zoom, mapDetail, dense) }
    }
    val markerIndices = remember(boxes, opening, paintLevel, selected, looks) {
        boxes.indices.filter { index ->
            if (index < layout.frames.size) true else {
                val at = index - layout.frames.size
                val card = cards[at]
                looks[at] != null && card.id !in opening?.coveredCards.orEmpty() &&
                    (paintLevel >= 1 || cards.size <= 320 || card.id == selected || card.pins.any { it.id == selected || selected in it.aliases })
            }
        }
    }
    val wired = remember(layout, port) { port?.let { at -> layout.links.filter(at::carries).mapTo(hashSetOf()) { it.id } } }
    val shown = remember(layout, port, wired, highlight) { port?.let { at -> layout.links.filter { it.id in wired.orEmpty() }.flatMapTo(hashSetOf(at.card)) { listOf(it.from, it.to) } } ?: highlight }
    val glows by remember(cards, glow) { derivedStateOf { cards.map { glow(it.id) } } }
    val markerBoxes = remember(boxes, markerIndices) { markerIndices.map(boxes::get) }
    val liveMarkers = remember(markerIndices, detailLevel, frameLooks, looks, cardContent != null) {
        markerIndices.indices.filterTo(hashSetOf()) { pos ->
            val i = markerIndices[pos]
            if (i < layout.frames.size) detailLevel == 2 && frameLooks[i].hasHeaderContent
            else detailLevel > 0 && looks[i - layout.frames.size]?.let {
                it.drawsControls || it.agent != null || cardContent != null
            } == true
        }
    }
    val styles by remember(layout.links, linkStyle, wired) {
        derivedStateOf {
            layout.links.map { link ->
                linkStyle(link).let { style ->
                    wired?.let { ids ->
                        (link.id in ids).let { on ->
                            Blueprint.link(style.color, true, on, moving = on, width = style.width, dash = style.dash, lifted = on)
                                .copy(startLabel = style.startLabel, endLabel = style.endLabel)
                        }
                    } ?: style
                }
            }
        }
    }
    val density = LocalDensity.current.density
    val fonts = LocalMachineSignalFonts.current
    val base = LocalTextStyle.current
    val resolver = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    val graphics = LocalGraphicsContext.current
    val colors = MachineSignal.colors
    val painter = key(
        canvas, graphics, resolver, direction, fonts, base, colors, denseOverview, mapLayers, mapDetail, mapLabels, sizeOnly, options,
    ) {
        rememberLease(epoch) {
            BlueprintPainter(
                graphics,
                TextMeasurer(resolver, Density(1f), direction, cacheSize = MapTextCache),
                BlueprintType(fonts.ui, fonts.mono, base, fonts.graphLabel),
                colors,
                denseOverview,
                mapLayers,
                mapDetail,
                mapLabels,
                zoomChangesSizeOnly = sizeOnly,
                options = options,
            )
        }
    }
    val movingLayout = editor?.takeIf { it.settled.cards === layout.cards }?.layout ?: layout
    val grabbed = (editor?.gesture as? Gesture.Move)?.cards.orEmpty()
    val context = editor?.context.orEmpty()
    val themeInk = remember(colors) { EditorInk.from(colors) }
    SideEffect {
        canvas.insetTop = topInset.value.toDouble()
        canvas.insetStart = startInset.value.toDouble()
        canvas.extent = boxes
        painter.sync(
            movingLayout, looks, glows, frameLooks, styles, selected, shown, labels, grabbed, context, focusLabels,
        )
        canvas.reading = painter::reading
        canvas.readableZoom = painter::readableZoom
        canvas.presenting = painter::presentation
        canvas.painting = painter::painted
        canvas.pressing = painter::pressing
        painter.untouched = canvas::untouched
        editor?.let {
            it.font = fonts.ui
            if (it.themedInk != themeInk) it.themedInk = themeInk
        }
    }
    DisposableEffect(canvas, painter) {
        onDispose {
            if (canvas.reading == painter::reading) {
                canvas.reading = { null }
                canvas.readableZoom = { _, _, _, _ -> null }
                canvas.presenting = { null }
                canvas.painting = { null }
                canvas.pressing = {}
                canvas.extent = emptyList()
            }
        }
    }
    val requestedPin = canvas.pinRequest
    val size = canvas.flow.canvasSize
    val usable = size.width / density > startInset.value + canvas.insetEnd &&
        size.height / density > topInset.value + canvas.insetBottom
    if (requestedPin != null && usable) {
        LaunchedEffect(canvas, requestedPin, layout, painter, size) {
            if (canvas.pinRequest != requestedPin) return@LaunchedEffect
            canvas.revealPin()
            if (canvas.pinRequest == requestedPin) {
                // The first paint can supply the measured row. Never poll a missing row on idle frames.
                withFrameNanos { }
                if (canvas.pinRequest == requestedPin) canvas.finishPinReveal(requestedPin)
            }
        }
    }
    DisposableEffect(interaction, editor, painter, canvas, editable) {
        val editing = (interaction ?: editor).takeIf { editable }
        editing?.pins { painter.drawn(it) }
        onDispose { editing?.pins { true } }
    }
    // A layout value describes geometry, not a new camera owner on every remeasurement.
    val owner = if (fitScene is BlueprintLayout<*>) canvas else fitScene
    val framing = if (fitScene is BlueprintLayout<*>) fitScene else fitKey
    LaunchedEffect(canvas, owner, framing, usable, boxes.isEmpty()) {
        if (owner === ExternalBlueprintCamera || !usable || boxes.isEmpty()) return@LaunchedEffect
        canvas.fitOnce(framing, owner) {
            initialFit?.invoke() ?: cards.firstOrNull { it.id == subject }?.let { canvas.fitReadable(boxes, it) }
                ?: canvas.fit(boxes, minZoom = canvas.zoomRange.start)
        }
    }
    val motion = blueprintMotionEnabled()
    val flowing = remember(layout.links, styles) { layout.links.filterIndexed { i, _ -> styles[i].flowing } }
    val phase = remember { mutableFloatStateOf(0f) }
    val tick = remember { mutableIntStateOf(0) }
    if (motion && flowing.isNotEmpty()) {
        val inView by remember(canvas, flowing) { derivedStateOf {
            val area = canvas.seen() ?: return@derivedStateOf false
            flowing.any { it.intersects(area) }
        } }
        LaunchedEffect(flowing, inView) {
            phase.floatValue = 0f
            if (inView) blueprintMotionCycle(FlowCycleMillis) { phase.floatValue = it * FlowPeriod }
        }
    }
    val activePulses = if (motion) pulses else emptyList()
    if (activePulses.isNotEmpty()) LaunchedEffect(activePulses) {
        val start = withFrameNanos { it }
        val limit = activePulses.maxOf { it.travelMillis }.coerceIn(0L, 10_000L) * 1_000_000L
        var elapsed = 0L
        while (elapsed < limit && activePulses.any { it.born.elapsedNow().inWholeMilliseconds < it.travelMillis }) {
            elapsed = withFrameNanos { it } - start
            tick.intValue++
        }
    }
    val cardClick by rememberUpdatedState({ id: String ->
        if (editor == null) onCardClick(id) else editor.select(Selection(setOf(id)))
        Unit
    })
    val linkClick by rememberUpdatedState(onLinkClick)
    val pinClick by rememberUpdatedState(onPinClick)
    val paneClick by rememberUpdatedState(onPaneClick)
    val cardOpen by rememberUpdatedState(onCardOpen)
    val pinOpen by rememberUpdatedState(onPinOpen)
    val frameClick by rememberUpdatedState(onFrameClick)
    val frameOpen by rememberUpdatedState(onFrameOpen)
    val window = LocalWindowInfo.current
    val coveredCards = opening?.coveredCards.orEmpty().keys
    val coveredRoutes = opening?.coveredRoutes.orEmpty()
    SideEffect { editor?.cover(coveredCards, coveredRoutes) }
    DisposableEffect(editor) { onDispose { editor?.cover(emptySet(), emptySet()) } }
    fun cardAt(x: Float, y: Float) = painter.cardAt(x, y)?.takeIf { it !in coveredCards }
    fun endAt(x: Float, y: Float) = painter.endAt(x, y)?.takeIf { it !in coveredCards }
    fun linkAt(x: Float, y: Float, reach: Float) = painter.paintedLinkAt(x, y, reach)?.takeIf { it.id !in coveredRoutes }
    val level = LocalGraphLevel.current
    val cursor = remember(canvas) { HopCursor() }
    val hidden = cards.indices.filter { looks[it] == null || cards[it].id in coveredCards }
        .mapTo(HashSet()) { cards[it].id }
    val hops = remember(layout.cards, layout.links, hidden) {
        lazy { GraphHops.of(cards.filter { it.id !in hidden }, layout.links) }
    }
    val navigation = if (editable && (interaction ?: editor) != null) null else GraphNavigation(
        hops = hops,
        cards = cards.size - hidden.size,
        focus = { cursor.current(selected, hops) },
        rises = level?.rises == true,
        bounds = layout::targetBounds,
        hop = { id ->
            cursor.moved(id, selected)
            layout.cards[id]?.let { canvas.reveal(it.x, it.y, it.width, it.height) }
            cardClick(id)
        },
        inspect = { id ->
            layout.targetBounds(id)?.let { canvas.centre(it.x, it.y, it.width, it.height) }
            if (id != selected) cardClick(id)
        },
        rise = {
            if (level?.rise() != true) {
                cursor.clear(selected)
                paneClick()
            }
        },
    )
    val view: @Composable (Modifier) -> Unit = { shell ->
    GraphView(painter, canvas,
        hit = { x, y, reach -> cardAt(x, y) != null || linkAt(x, y, reach) != null || endAt(x, y) != null || frameClick != null && painter.frameAt(x, y) != null },
        tap = { x, y, reach ->
            cardAt(x, y)?.let { id -> pinClick?.let { click -> painter.pinAt(x, y)?.takeIf { it.first.id !in coveredCards }?.let { (card, pin) -> click(card, pin) } } ?: painter.rowAt(x, y)?.onClick?.invoke() ?: cardClick(id); true }
                ?: linkAt(x, y, reach)?.let { linkClick(it); true }
                ?: endAt(x, y)?.let { id -> cardClick(id); true }
                ?: (painter.frameAt(x, y)?.let { frameClick?.invoke(it); true } ?: false)
        },
        modifier = shell,
        onPane = paneClick,
        onSize = { canvas.resize(it, window.containerSize) },
        selection = { selected?.takeIf { it !in coveredCards }?.let(layout.cards::get) },
        step = { by ->
            val order = cards.indices.filter { looks[it] != null && cards[it].id !in coveredCards }.sortedWith(compareBy({ cards[it].y }, { cards[it].x }))
            if (order.isNotEmpty()) cards[order[(order.indexOfFirst { cards[it].id == selected } + if (selected == null && by < 0) 0 else by).mod(order.size)]].let { cardClick(it.id) }
        },
        open = { x, y ->
            pinOpen?.let { opener -> painter.rowPinAt(x, y)?.takeIf { it.first.id !in coveredCards }?.let { (card, pin) -> opener(card, pin) } } == true
                || painter.frameAt(x, y)?.let { frame -> frameOpen?.invoke(frame) ?: canvas.fit(frame.x, frame.y, frame.width, frame.height, maxZoom = 1.4); true }
                ?: cardAt(x, y)?.let { id -> cardOpen?.invoke(id) ?: layout.cards[id]?.let { canvas.centre(it.x, it.y, it.width, it.height) }; true } ?: false
        },
        doubleOpen = { x, y -> pinOpen?.let { opener -> painter.rowPinAt(x, y)?.takeIf { it.first.id !in coveredCards }?.let { (card, pin) -> opener(card, pin) } } == true },
        enterOpens = onCardOpen != null,
        focusable = focusable,
        editing = if (editable) interaction ?: editor else null,
        preempt = if (editable && interaction == null && editor != null && onFrameClick != null) { x, y, reach ->
            editor.tool == EditorTool.Select && cardAt(x, y) == null && linkAt(x, y, reach) == null && endAt(x, y) == null &&
                painter.frameAt(x, y)?.takeIf { frame -> editor.placement.notes.none { it.id == frame.key } }?.let { frameClick?.invoke(it); true } == true
        } else null,
        navigation = navigation,
        epoch = epoch,
        markers = { focus ->
            val markerId = { index: Int -> if (index < layout.frames.size) "frame:${layout.frames[index].key}" else "card:${cards[index - layout.frames.size].id}" }
            @Composable fun Marker(card: Card, look: BlueprintCardLook) {
                val slots = if (look.hasHeaderContent && detailLevel > 0) {
                    val dimmed = card.id in editor?.context.orEmpty() || shown.isNotEmpty() && card.id !in shown
                    painter.cardHeaderSlots(card, look, dimmed)
                } else null
                val markerLook = if (card.id == selected && !look.selected) look.copy(selected = true) else look
                CardMarker(card, markerLook, pinTip, { focus(); cardClick(it) },
                    pinClick?.let { click -> { card, pin -> focus(); click(card, pin) } }, slots, lean = mapLayers)
            }
            @Composable fun Region(frame: Frame, look: BlueprintFrameLook) {
                val slots = if (!mapLabels && look.hasHeaderContent && detailLevel == 2) painter.frameHeaderSlots(frame, look) else null
                FrameMarker(frame, Area(frame.x, frame.y, frame.width, BlueprintEngine.FrameTop), look,
                    frameClick?.let { click -> { focus(); click(frame) } }, slots)
            }
            val priority = remember(markerIndices, cards, selected) {
                markerIndices.indices.filterTo(hashSetOf()) { pos ->
                    val i = markerIndices[pos] - layout.frames.size
                    i >= 0 && (cards[i].id == selected || cards[i].pins.any { it.id == selected || selected in it.aliases })
                }
            }
            val pinned = remember(liveMarkers, markerIndices, frameLooks, looks) {
                liveMarkers.filterTo(hashSetOf()) { pos ->
                    val i = markerIndices[pos]
                    if (i < layout.frames.size) frameLooks[i].hasHeaderContent
                    else looks[i - layout.frames.size]?.let { it.actions.isNotEmpty() || it.hasHeaderContent } == true
                }
            }
            val admitted = GraphMarkers(
                canvas, markerBoxes, { markerId(markerIndices[it]) },
                follow = mapLayers,
                batch = if (mapLayers) MapMarkerBatch else Int.MAX_VALUE,
                immediate = true,
                priorityIndices = priority,
                pinnedIndices = pinned,
                liveIndices = liveMarkers,
                minCssPx = if (cards.size <= 320) 0.0 else dev.shibasis.reaktor.blueprint.canvas.MinMarkerCssPx,
            ) { marker, _ ->
                val i = markerIndices[marker]
                val moving = editor?.takeIf { it.settled.cards === layout.cards }?.layout
                if (i < layout.frames.size) {
                    val frame = layout.frames[i]
                    Region(moving?.frames?.getOrNull(i)?.takeIf { it.key == frame.key } ?: frame, frameLooks[i])
                } else looks[i - layout.frames.size]?.let { look ->
                    val card = cards[i - layout.frames.size]
                    Marker(if (look.hasHeaderContent) moving?.cards?.get(card.id) ?: card else card, look)
                    if (detailLevel >= 2) look.agent?.let { agent ->
                        val current = moving?.cards?.get(card.id) ?: card
                        val bounds = remember(painter, current, agent) { painter.agentBounds(current, agent) }
                        AgentMarker(current, agent, bounds, canvas, onAgentOpen, progress = look.progress, progressTone = look.tone)
                    }
                    if (detailLevel > 0) cardContent?.let { content ->
                        Box(Modifier.absoluteOffset(card.x.toFloat().dp, (card.y + BlueprintEngine.HeaderHeight).toFloat().dp)
                            .wrapContentSize(Alignment.TopStart, unbounded = true)
                            .requiredSize(card.width.toFloat().dp, (card.height - BlueprintEngine.HeaderHeight).coerceAtLeast(0.0).toFloat().dp).clipToBounds()) {
                            content(card)
                        }
                    }
                }
            }
            if (mapLabels && frameLooks.any { it.hasHeaderContent }) {
                // Read viewport strictly inside layout-phase placement so panning causes zero recompositions.
                painter.frameLabelRevision.intValue
                val admittedLabels = admitted.asSequence().map(markerIndices::get)
                    .filter { it < layout.frames.size && frameLooks.getOrNull(it)?.hasHeaderContent == true }
                    .sortedBy { layout.frames[it].key }
                    .toList()
                admittedLabels.forEach { i ->
                    frameLooks.getOrNull(i)?.takeIf { it.hasHeaderContent }?.let { look ->
                        val frame = layout.frames[i]
                        var windowAt by remember(frame.key) { mutableStateOf(Offset.Zero) }
                        val editing = editable && editor?.editOnDoubleClick(frame.key) == true
                        val slots = painter.frameLabelSlots(i, look) ?: painter.frameHeaderSlots(frame, look)
                        Box(
                            Modifier.atDynamic {
                                val camera = canvas.viewport()
                                val size = canvas.flow.canvasSize
                                val view = Size(size.width / density, size.height / density)
                                painter.inset(
                                    canvas.insetStart.toFloat(), canvas.insetTop.toFloat(),
                                    canvas.insetEnd.toFloat(), canvas.insetBottom.toFloat(),
                                )
                                painter.prepareFrameLabels(camera, view).getOrNull(i)
                            }.onGloballyPositioned { windowAt = it.positionInWindow() },
                        ) {
                            Box(Modifier.fillMaxSize().then(if (!editing) Modifier else Modifier.observedCombinedClickable(
                                onClick = { focus(); frameClick?.invoke(frame) },
                                onDoubleClick = {
                                    focus()
                                    frameClick?.invoke(frame)
                                    editor?.request = Request.Rename(Spot(frame.x, frame.y), windowAt, frame.key, true)
                                }))) {
                                HeaderContent(slots, look.titleContent, look.markContent)
                            }
                        }
                    }
                }
            }
        },
    ) { camera, viewport, scale ->
        tick.intValue
        val shift = if (motion && flowing.isNotEmpty()) phase.floatValue else 0f
        painter.draw(this, camera, viewport, scale, shift, activePulses, labelExclusions, paintLevel)
        onGeometry?.invoke(layout, camera.zoom)
    }
    }
    androidx.compose.runtime.key(canvas) {
        if (editor == null) view(modifier) else Box(modifier) {
            view(Modifier.fillMaxSize())
            GraphEditorLayer(editor, showEmbeddedControls = options.embeddedControls)
        }
    }
}

/** Pass as fitScene when a host owns both initial placement and camera restoration. */
object ExternalBlueprintCamera

internal fun GraphCanvasState.finishPinReveal(request: PinRef) {
    if (pinRequest != request) return
    revealPin()
    if (pinRequest == null) return
    val visible = seen() ?: return
    // Supersede the pin without redirecting a gesture or an in-flight camera animation.
    val target = aim ?: viewport()
    reveal(
        (insetStart - target.x) / target.zoom, (insetTop - target.y) / target.zoom,
        visible.width * zoom / target.zoom, visible.height * zoom / target.zoom,
    )
    // A valid row can lack a readable zoom (for example a card with a custom face).
    val card = extent.filterIsInstance<Card>().firstOrNull { it.id == request.card } ?: return
    val pin = card.pins.firstOrNull { request.matches(card.id, it) } ?: return
    centre(card.x, card.y + pin.y, card.width, 0.0)
}

private fun foldedPure(
    editor: GraphEditor,
    card: Card,
    fold: Fold,
    frameFaceProvider: FrameFaceProvider,
    containerTone: Color,
    muted: Color,
): BlueprintCardLook {
    val look = frameFaceProvider.frameLook(Frame(fold.id, fold.title, card.x, card.y, card.width, card.height, fold.members, emptyList(), false))
    val tone = look.lit ?: containerTone
    return BlueprintCardLook(tone, look.icon, fold.title, "${fold.members.size} node${if (fold.members.size == 1) "" else "s"} folded · double-click to expand",
        selected = fold.id in editor.selection.notes, folded = "${card.pins.size} pins", marks = look.marks,
        pins = card.pins.map { pin -> BlueprintPinLook(tone, pin.key.substringBefore(FoldSeparator).let { owner -> editor.node(owner)?.let { editor.terms.end(it, pin.key.substringAfter(FoldSeparator)) } } ?: pin.key, muted, true) },
        tag = "graph-fold-${fold.id}", action = "Select ${fold.title}")
}

@Composable
private fun folded(editor: GraphEditor, card: Card, fold: Fold, frameLook: @Composable (Frame) -> BlueprintFrameLook): BlueprintCardLook {
    val look = frameLook(Frame(fold.id, fold.title, card.x, card.y, card.width, card.height, fold.members, emptyList(), false))
    val tone = look.lit ?: Blueprint.Container
    val muted = MachineSignal.colors.textMuted
    return BlueprintCardLook(tone, look.icon, fold.title, "${fold.members.size} node${if (fold.members.size == 1) "" else "s"} folded · double-click to expand",
        selected = fold.id in editor.selection.notes, folded = "${card.pins.size} pins", marks = look.marks,
        pins = card.pins.map { pin -> BlueprintPinLook(tone, pin.key.substringBefore(FoldSeparator).let { owner -> editor.node(owner)?.let { editor.terms.end(it, pin.key.substringAfter(FoldSeparator)) } } ?: pin.key, muted, true) },
        tag = "graph-fold-${fold.id}", action = "Select ${fold.title}")
}

@Composable
private fun FrameMarker(frame: Frame, target: Bounds, look: BlueprintFrameLook, onFrameClick: (() -> Unit)?, slots: BlueprintHeaderSlots?) {
    Box(Modifier.at(target.x, target.y, target.width, target.height).semantics {
        selected = look.selected
        onFrameClick?.let { click -> onClick(label = "Select ${frame.label}") { click(); true } }
    }.tagged(look.tag)) {
        if (slots?.title == null) Said(frame.label)
        Said(look.count)
        Said(frame.detail.joinToString(" · "))
        look.marks.filterNot { it in look.markContent }.forEach { Said(it.said) }
        slots?.let { HeaderContent(it, look.titleContent, look.markContent) }
    }
}

@Composable
private fun HeaderContent(
    slots: BlueprintHeaderSlots,
    titleContent: (@Composable (TextStyle) -> Unit)?,
    markContent: Map<BlueprintMark, @Composable () -> Unit>,
) {
    fun Rect.slot() = Modifier.at(left.toDouble(), top.toDouble(), width.toDouble(), height.toDouble())
    slots.title?.takeUnless { it.bounds.isEmpty }?.let { title ->
        Box(title.bounds.slot().clipToBounds(), contentAlignment = if (title.centered) Alignment.CenterStart else Alignment.TopStart) {
            titleContent?.invoke(title.style)
        }
    }
    val inheritedStyle = LocalTextStyle.current
    slots.marks.forEach { (mark, bounds, style) ->
        Box(bounds.slot()) {
            CompositionLocalProvider(LocalTextStyle provides (style ?: inheritedStyle)) { markContent[mark]?.invoke() }
        }
    }
}

internal object BlueprintBadgeStyle {
    const val HorizontalPadding = 5f
    const val MinHeight = 16f
    const val Radius = 3f
    const val DotRadius = 2f
    const val DotRoom = 8f
    const val Tint = .18f
    val Shape = RoundedCornerShape(Radius.dp)
}

/** A badge for controls hosted in a Blueprint mark slot, using the slot's label style. */
@Composable
fun BlueprintBadge(mark: BlueprintMark, highlighted: Boolean = false) {
    val shape = BlueprintBadgeStyle.Shape
    Box(
        Modifier.heightIn(min = BlueprintBadgeStyle.MinHeight.dp)
            .background(mark.color.copy(alpha = BlueprintBadgeStyle.Tint), shape)
            .then(if (highlighted) Modifier.border(MachineSignal.Stroke.hairline, mark.color, shape) else Modifier)
            .padding(horizontal = BlueprintBadgeStyle.HorizontalPadding.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1)) {
            Box(Modifier.size(MachineSignal.Space.s1).background(mark.color, CircleShape))
            dev.shibasis.reaktor.surface.compose.Text(mark.text, ink = dev.shibasis.reaktor.surface.Ink.Strong)
        }
    }
}

@Composable
private fun AgentMarker(
    card: Card,
    agent: BlueprintAgent,
    bounds: BlueprintBadgeBounds,
    canvas: GraphCanvasState,
    onOpen: (BlueprintAgent) -> Unit,
    progress: Float? = null,
    progressTone: Color? = null,
) {
    val visible by remember(card, canvas) { derivedStateOf {
        val view = canvas.flow.viewport
        val size = canvas.flow.canvasSize
        card.x * view.zoom + view.x < size.width && (card.x + card.width) * view.zoom + view.x > 0 &&
            card.y * view.zoom + view.y < size.height && (card.y + card.height) * view.zoom + view.y > 0
    } }
    Box(Modifier.absoluteOffset(bounds.x.toFloat().dp, bounds.y.toFloat().dp)
        .wrapContentSize(Alignment.TopStart, unbounded = true)
        .requiredSize((bounds.width / bounds.scale).toFloat().dp, (bounds.height / bounds.scale).toFloat().dp)
        .graphicsLayer { scaleX = bounds.scale.toFloat(); scaleY = scaleX; transformOrigin = TransformOrigin(0f, 0f) }) {
        BlueprintAgentBadge(
            agent = agent,
            onOpen = { onOpen(agent) },
            modifier = Modifier.fillMaxSize(),
            compact = bounds.compact,
            visible = visible,
            tag = "blueprint-agent-${card.id}",
            fillHeight = true,
            onParticipantOpen = onOpen,
            progress = progress,
            progressTone = progressTone,
        )
    }
}

@Composable
internal fun CardMarker(card: Card, look: BlueprintCardLook, pinTip: (Card, Pin) -> BlueprintTip?, onCardClick: (String) -> Unit,
                        onPinClick: ((Card, Pin) -> Unit)?, slots: BlueprintHeaderSlots? = null, lean: Boolean = false) {
    val exact = !lean || slots != null || look.actions.isNotEmpty() || look.choice != null || look.rows.any { it.content.choice != null } || look.pins.any { it?.choice != null }
    Box(Modifier.at(card.x, card.y, card.width, card.height, exact).semantics {
        selected = look.selected
        look.action?.let { onClick(label = it) { onCardClick(card.id); true } }
    }.tagged(look.tag)) {
        look.choice?.let { choice ->
            Box(Modifier.at(0.0, 0.0, BlueprintEngine.RowHeight, BlueprintEngine.RowHeight), contentAlignment = Alignment.Center) {
                dev.shibasis.reaktor.surface.compose.Checkbox(if (choice.checked) dev.shibasis.reaktor.surface.compose.CheckState.Checked else dev.shibasis.reaktor.surface.compose.CheckState.Unchecked, choice.change, Modifier.testTag(choice.tag))
            }
        }
        Box(Modifier.at(0.0, 0.0, card.width, BlueprintEngine.HeaderHeight, exact)) {
            if (slots?.title == null) Said(look.title)
            look.imageDescription?.let { Said(it) }
            look.eyebrow?.let { Said(it) }
            Said(look.subtitle)
            look.ring?.let { Said(it.label) }
            look.alert?.let { Said(it.label) }
            if (look.actions.isNotEmpty()) {
                Row(Modifier.align(Alignment.TopEnd).padding(end = MachineSignal.Editor.controlGap),
                    verticalAlignment = Alignment.CenterVertically) {
                    look.actions.forEach { action ->
                        Tooltip(tip = { CanvasText(action.label, MachineSignal.colors.textStrong, MachineSignal.Editor.label) }) {
                            val glyph = remember(action.icon) { BlueprintIcon(action.icon) }
                            Canvas(Modifier.size(MachineSignal.Editor.controlHeight)
                                .testTag("blueprint-card-action:${card.id}:${action.id}")
                                .semantics { contentDescription = action.label }
                                .clickable(onClickLabel = action.label, role = Role.Button, onClick = action.onInvoke)) {
                                val side = MachineSignal.Editor.controlIconSize.toPx()
                                glyph.draw(this, (size.width - side) / 2, (size.height - side) / 2, side, look.tone)
                            }
                        }
                    }
                }
            }
        }
        look.marks.filterNot { it in look.markContent }.forEach { Said(it.said) }
        look.folded?.let { Said(it) }
        look.plate?.footnotes?.forEach { Said(it.text) }
        val headerRows = if (LocalBlueprintSizeOnly.current) SculptSpec.HeaderRows else 0
        val paged = LocalBlueprintMapOptions.current.tiers != null
        val rowHeight = if (paged) BlueprintPlate.RowPitch else BlueprintEngine.RowHeight
        look.rows.forEachIndexed { index, row ->
            val content = row.content
            val cells = listOf(content) + row.trailingCells
            val middle = if (paged) BlueprintPlate.rowMiddle(index) else BlueprintEngine.pinY(index + headerRows, card.pinHeader)
            Box(Modifier.at(0.0, middle - rowHeight / 2, card.width, rowHeight, exact).semantics {
                selected = content.selected
                row.onClick?.let { click -> onClick { click(); true } }
                if (lean) text = AnnotatedString(cells.flatMap { cell -> listOf(cell.text) + cell.marks.map { it.said } }.filter(String::isNotEmpty).joinToString(" · "))
            }.tagged(content.tag)) {
                if (!lean) cells.forEach { cell ->
                    Said(cell.text)
                    cell.marks.forEach { Said(it.said) }
                }
                content.choice?.let { choice ->
                    Box(Modifier.at(0.0, 0.0, BlueprintEngine.RowHeight, BlueprintEngine.RowHeight), contentAlignment = Alignment.Center) {
                        dev.shibasis.reaktor.surface.compose.Checkbox(if (choice.checked) dev.shibasis.reaktor.surface.compose.CheckState.Checked else dev.shibasis.reaktor.surface.compose.CheckState.Unchecked, choice.change, Modifier.testTag(choice.tag))
                    }
                }
            }
        }
        val oneSided = card.pins.all { it.provides } || card.pins.none { it.provides }
        card.pins.forEachIndexed { k, pin ->
            val pinLook = look.pins.getOrNull(k) ?: return@forEachIndexed
            val shared = look.rows.any { it.id == pin.key }
            if (lean && shared) return@forEachIndexed
            val text = if (shared) if (pin.provides) "Output anchor" else "Input anchor" else pinLook.text
            val width = if (shared) BlueprintEngine.RowHeight else if (oneSided) card.width else card.width / 2
            val left = if (shared && pin.provides) card.width - width else if (pin.provides && !oneSided) card.width / 2 else 0.0
            Box(Modifier.at(left, pin.y - BlueprintEngine.RowHeight / 2, width, BlueprintEngine.RowHeight, exact).then(if (onPinClick == null) Modifier else Modifier.semantics {
                selected = pinLook.selected
                onClick { onPinClick(card, pin); true }
            }.tagged(pinLook.tag ?: look.tag?.let { "$it-${if (pin.provides) "provides" else "needs"}-${pin.key}" }))) {
                val tip = pinTip(card, pin)
                if (tip == null) Said(text) else Tooltip(appearance = tip.appearance ?: UnframedBlueprintTip, tip = tip.content) { Said(text) }
                if (!shared) {
                    pinLook.marks.forEach { Said(it.said) }
                    pinLook.choice?.let { choice ->
                        Box(Modifier.at(if (pin.provides) width - BlueprintEngine.RowHeight else 0.0, 0.0, BlueprintEngine.RowHeight, BlueprintEngine.RowHeight), contentAlignment = Alignment.Center) {
                            dev.shibasis.reaktor.surface.compose.Checkbox(if (choice.checked) dev.shibasis.reaktor.surface.compose.CheckState.Checked else dev.shibasis.reaktor.surface.compose.CheckState.Unchecked, choice.change, Modifier.testTag(choice.tag))
                        }
                    }
                }
            }
        }
        slots?.let { HeaderContent(it, look.titleContent, look.markContent) }
    }
}

private val BlueprintMark.said get() = when (kind) {
    BlueprintMark.Kind.Tag -> text.uppercase()
    else -> text
}

private fun Modifier.tagged(tag: String?) = if (tag == null) this else testTag(tag)

private fun Modifier.atDynamic(bounds: () -> Rect?) = layout { measurable, _ ->
    val rect = bounds()
    if (rect == null || rect.width <= 0f || rect.height <= 0f) {
        layout(0, 0) {}
    } else {
        val physicalWidth = rect.width.toDouble() * density
        val physicalHeight = rect.height.toDouble() * density
        val placeable = measurable.measure(
            Constraints.fixed(
                kotlin.math.round(physicalWidth).toInt().coerceAtLeast(0),
                kotlin.math.round(physicalHeight).toInt().coerceAtLeast(0),
            ),
        )
        val physicalX = rect.left.toDouble() * density
        val physicalY = rect.top.toDouble() * density
        val left = kotlin.math.round(physicalX).toInt()
        val top = kotlin.math.round(physicalY).toInt()
        val widthScale = if (placeable.width == 0) 1f else (physicalWidth / placeable.width).toFloat()
        val heightScale = if (placeable.height == 0) 1f else (physicalHeight / placeable.height).toFloat()
        layout(0, 0) {
            if (physicalX == left.toDouble() && physicalY == top.toDouble() && widthScale == 1f && heightScale == 1f) {
                placeable.place(left, top)
            } else {
                placeable.placeWithLayer(left, top) {
                    translationX = (physicalX - left).toFloat()
                    translationY = (physicalY - top).toFloat()
                    scaleX = widthScale
                    scaleY = heightScale
                    transformOrigin = TransformOrigin(0f, 0f)
                }
            }
        }
    }
}

private val TopInset = 48.dp
private fun Link.intersects(area: Area): Boolean {
    if (points.isEmpty() || area.width <= 0 || area.height <= 0) return false
    return points.any { it.first >= area.x } && points.any { it.first <= area.x + area.width } &&
        points.any { it.second >= area.y } && points.any { it.second <= area.y + area.height }
}

private const val FlowPeriod = 22f
private const val FlowCycleMillis = 700L

sealed interface LegendEntry {
    data class Dot(val color: Color, val label: String) : LegendEntry
    data class Line(val color: Color, val label: String) : LegendEntry
    data class Note(val label: String) : LegendEntry
}

@Composable
private fun rememberBodyPainter(): BlueprintPainter {
    val fonts = LocalMachineSignalFonts.current
    val base = LocalTextStyle.current
    val resolver = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    val graphics = LocalGraphicsContext.current
    val colors = MachineSignal.colors
    return remember(graphics, resolver, direction, fonts, base, colors) {
        val key = listOf(graphics, resolver, direction, fonts, base, colors)
        BlueprintTextMeasurer.acquire(key) {
            BlueprintPainter(
                graphics, TextMeasurer(resolver, Density(1f), direction, cacheSize = 2048),
                BlueprintType(fonts.ui, fonts.mono, base, fonts.graphLabel), colors,
            )
        }
    }.painter
}

@Composable
fun measureBlueprintBody(node: BlueprintNode, look: BlueprintCardLook): BlueprintBody {
    val painter = rememberBodyPainter()
    return remember(painter, node, look.measurementKey()) { painter.body(node, look) }
}

private data class BodyMeasurementKey(val node: BlueprintNode, val lookKey: Any)

private const val BodyMeasurementCacheLimit = 4096

@Composable
fun measureBlueprintBodies(entries: Map<String, Pair<BlueprintNode, BlueprintCardLook>>, background: Boolean = false,
    onMeasure: (() -> Unit)? = null, onFontResolver: ((FontFamily.Resolver) -> Unit)? = null): Map<String, BlueprintBody> {
    val fonts = LocalMachineSignalFonts.current
    val base = LocalTextStyle.current
    val resolver = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    val graphics = LocalGraphicsContext.current
    val colors = MachineSignal.colors
    val inputs = remember(entries) {
        entries.mapValues { (_, pair) -> BodyMeasurementKey(pair.first, pair.second.measurementKey()) }
    }
    if (background) {
        val createResolver = blueprintBodyFontResolverFactory()
        val cache = remember(graphics, createResolver, direction, fonts, base, colors) {
            LinkedHashMap<BodyMeasurementKey, BlueprintBody>()
        }
        val initial = remember(cache, inputs) {
            LinkedHashMap<String, BlueprintBody>(inputs.size * 2).also { ready ->
                for ((id, key) in inputs) cache[key]?.let { ready[id] = it }
            }
        }
        val missing = remember(cache, inputs) {
            inputs.entries.filter { it.value !in cache }
        }
        val measurement = remember(inputs, cache, missing.isEmpty()) { Any() }
        val measured by produceState<Pair<Any, Map<String, BlueprintBody>>?>(
            initialValue = if (missing.isEmpty()) measurement to initial else null,
            measurement,
        ) {
            if (missing.isEmpty()) {
                value = measurement to initial
                return@produceState
            }
            val computed = withContext(Dispatchers.Default) {
                onMeasure?.invoke()
                val bodyResolver = createResolver()
                onFontResolver?.invoke(bodyResolver)
                val painter = BlueprintPainter(
                    graphics,
                    TextMeasurer(bodyResolver, Density(1f), direction, cacheSize = 2048),
                    BlueprintType(fonts.ui, fonts.mono, base, fonts.graphLabel),
                    colors,
                )
                LinkedHashMap<BodyMeasurementKey, BlueprintBody>(missing.size * 2).also { out ->
                    for ((id, key) in missing) {
                        val pair = entries.getValue(id)
                        out[key] = painter.body(pair.first, pair.second)
                    }
                }
            }
            for ((key, body) in computed) cache[key] = body
            while (cache.size > BodyMeasurementCacheLimit) cache.remove(cache.keys.first())
            val full = LinkedHashMap<String, BlueprintBody>(inputs.size * 2).also { out ->
                for ((id, key) in inputs) cache[key]?.let { out[id] = it }
            }
            value = measurement to full
        }
        return measured?.takeIf { it.first === measurement }?.second ?: initial
    }
    val painter = rememberBodyPainter()
    val cache = remember(painter) { LinkedHashMap<BodyMeasurementKey, BlueprintBody>() }
    return remember(painter, cache, inputs) {
        var invoked = false
        val full = LinkedHashMap<String, BlueprintBody>(inputs.size * 2)
        for ((id, key) in inputs) {
            val body = cache[key] ?: run {
                if (!invoked) {
                    onMeasure?.invoke()
                    onFontResolver?.invoke(resolver)
                    invoked = true
                }
                val pair = entries.getValue(id)
                painter.body(pair.first, pair.second).also { cache[key] = it }
            }
            full[id] = body
        }
        while (cache.size > BodyMeasurementCacheLimit) cache.remove(cache.keys.first())
        full
    }
}

@Composable
internal expect fun blueprintBodyFontResolverFactory(): () -> FontFamily.Resolver

@Composable
fun BlueprintLegend(entries: List<LegendEntry>, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Popover(expanded, { expanded = it }, modifier) {
        Trigger(Modifier.testTag("blueprint-legend")) {
            CanvasText("Legend", color = MachineSignal.colors.textMuted, size = MachineSignal.Type.label)
        }
        Content {
            Column(Modifier.width(MachineSignal.GraphResults.width).padding(MachineSignal.Space.s3),
                verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                entries.forEach { entry ->
                    when (entry) {
                        is LegendEntry.Dot -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                            Box(Modifier.size(MachineSignal.Space.s2).clip(CircleShape).background(entry.color))
                            CanvasText(entry.label, color = MachineSignal.colors.textMuted, size = MachineSignal.Type.label)
                        }
                        is LegendEntry.Line -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                            Box(Modifier.width(MachineSignal.Space.s4).height(MachineSignal.Space.s0_5).background(entry.color))
                            CanvasText(entry.label, color = MachineSignal.colors.textMuted, size = MachineSignal.Type.label)
                        }
                        is LegendEntry.Note -> CanvasText(entry.label, color = MachineSignal.colors.textMuted, size = MachineSignal.Type.label)
                    }
                }
            }
        }
    }
}

@Composable
fun BlueprintWatermark(title: String, line: String, lineColor: Color, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.End) {
        CanvasText(title.uppercase(), color = MachineSignal.colors.textStrong.copy(alpha = .07f), size = 38.sp, weight = FontWeight.Bold)
        CanvasText(line, color = lineColor, size = 12.sp, weight = FontWeight.SemiBold)
    }
}

private val UnframedBlueprintTip: TooltipAppearance = object : TooltipAppearance {
    @Composable
    override fun Content(properties: TipContent, state: TooltipState, theme: ThemeSnapshot, feedback: ComposeFeedback, slots: TooltipSlots) = slots.tip()
}

@Composable
private fun CanvasText(text: String, color: Color, size: TextUnit, weight: FontWeight = FontWeight.Normal) {
    Text(text, color = color, fontFamily = LocalMachineSignalFonts.current.ui, fontSize = size, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
