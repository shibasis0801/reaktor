package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.blueprint.canvas.CanvasEditing
import dev.shibasis.reaktor.blueprint.canvas.CanvasPulse
import dev.shibasis.reaktor.blueprint.canvas.GraphCanvasState
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.editor.Fold
import dev.shibasis.reaktor.blueprint.editor.GraphEditor
import dev.shibasis.reaktor.blueprint.graph.AppGraph
import dev.shibasis.reaktor.blueprint.graph.AppGraphLayout
import dev.shibasis.reaktor.blueprint.graph.Detail
import dev.shibasis.reaktor.blueprint.graph.LayoutRequest
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch

fun AppGraph.blueprintMap(request: LayoutRequest = LayoutRequest(Detail.Ports)): BlueprintLayout<LayoutRequest> =
    AppGraphLayout.layout(this, request.copy(detail = Detail.Ports, nested = true, bundles = true, expandedFlows = containers.keys))

@Composable
fun <K> BlueprintGraph(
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
    interaction: CanvasEditing? = null,
    initialFit: (() -> Unit)? = null,
    foldFaceProvider: ((Card, Fold) -> BlueprintCardLook?)? = null,
    editable: Boolean = true,
    onAgentOpen: (BlueprintAgent) -> Unit = {},
    onFrameClick: ((Frame) -> Unit)? = null,
    onFrameOpen: ((Frame) -> Unit)? = null,
    onGeometry: ((BlueprintLayout<K>, Double) -> Unit)? = null,
    labelExclusions: List<Rect> = emptyList(),
    focusLabels: Boolean = false,
    denseOverview: Boolean = false,
    subject: String? = null,
    topInset: Dp = 48.dp,
    mapLayers: Boolean = false,
    mapDetail: Boolean = false,
    overlays: BlueprintOverlays = LocalBlueprintOverlays.current,
    epoch: Long = LocalIslandEpoch.current,
) {
    val paint = remember(layout, overlays) { overlays.prepare(layout) }
    val effectiveLookRev = lookRev * 31L + overlays.hashCode().toLong()
    BlueprintCanvas(
        layout = paint.layout(layout),
        canvas = canvas,
        highlight = highlight,
        selected = selected,
        linkStyle = { paint.style(it.id) ?: linkStyle(it) },
        frameFaceProvider = frameFaceProvider,
        cardFaceProvider = if (overlays.layers.isEmpty()) cardFaceProvider else CardFaceProvider { card ->
            cardFaceProvider.cardLook(card)?.let { paint.decorate(card, it) }
        },
        lookRev = effectiveLookRev,
        onCardClick = onCardClick,
        onLinkClick = onLinkClick,
        onPaneClick = onPaneClick,
        modifier = modifier,
        faceStore = faceStore,
        labels = labels + paint.labels,
        fitKey = fitKey,
        fitScene = fitScene,
        startInset = startInset,
        pulses = pulses,
        glow = { paint.glow(it) ?: glow(it) },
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
        foldFaceProvider = foldFaceProvider,
        editable = editable,
        onAgentOpen = onAgentOpen,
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
fun <K> BlueprintGraph(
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
    interaction: CanvasEditing? = null,
    initialFit: (() -> Unit)? = null,
    foldLook: (@Composable (Card, Fold) -> BlueprintCardLook?)? = null,
    editable: Boolean = true,
    onAgentOpen: (BlueprintAgent) -> Unit = {},
    onFrameClick: ((Frame) -> Unit)? = null,
    onFrameOpen: ((Frame) -> Unit)? = null,
    onGeometry: ((BlueprintLayout<K>, Double) -> Unit)? = null,
    labelExclusions: List<Rect> = emptyList(),
    focusLabels: Boolean = false,
    denseOverview: Boolean = false,
    subject: String? = null,
    topInset: Dp = 48.dp,
    mapLayers: Boolean = false,
    mapDetail: Boolean = false,
    overlays: BlueprintOverlays = LocalBlueprintOverlays.current,
    epoch: Long = LocalIslandEpoch.current,
) {
    val paint = remember(layout, overlays) { overlays.prepare(layout) }
    BlueprintCanvas(paint.layout(layout), canvas, highlight, selected, { paint.style(it.id) ?: linkStyle(it) }, frameLook, { card -> cardLook(card)?.let { paint.decorate(card, it) } }, onCardClick, onLinkClick, onPaneClick,
        modifier = modifier, labels = labels + paint.labels, fitKey = fitKey, fitScene = fitScene, startInset = startInset, pulses = pulses,
        glow = { paint.glow(it) ?: glow(it) }, pinTip = pinTip, onPinClick = onPinClick, onCardOpen = onCardOpen, onPinOpen = onPinOpen, focusable = focusable, port = port,
        editor = editor, cardContent = cardContent, interaction = interaction,
        initialFit = initialFit, foldLook = foldLook,
        editable = editable, onAgentOpen = onAgentOpen, onFrameClick = onFrameClick, onFrameOpen = onFrameOpen, onGeometry = onGeometry, labelExclusions = labelExclusions, focusLabels = focusLabels, denseOverview = denseOverview, subject = subject, topInset = topInset, mapLayers = mapLayers, mapDetail = mapDetail, epoch = epoch)
}
