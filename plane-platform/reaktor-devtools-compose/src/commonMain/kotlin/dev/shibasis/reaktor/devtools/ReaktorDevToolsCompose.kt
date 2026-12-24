package dev.shibasis.reaktor.devtools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import dev.shibasis.reaktor.surface.compose.LocalSurfaceStudio
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey as CanonicalReaktorElementIdKey
import dev.shibasis.reaktor.surface.compose.SurfaceCall
import dev.shibasis.reaktor.surface.compose.SurfaceEdits
import dev.shibasis.reaktor.surface.compose.SurfaceStudio
import dev.shibasis.reaktor.surface.compose.target.StudioTarget
import dev.shibasis.reaktor.surface.prototype.PrototypeSession

/**
 * Custom Compose semantics property carrying a stable Reaktor element identifier without colliding
 * with `Modifier.testTag`. Platform inspectors merge registered metadata using this key first.
 */
val ReaktorElementIdKey: SemanticsPropertyKey<String> = CanonicalReaktorElementIdKey
var SemanticsPropertyReceiver.reaktorElementId by ReaktorElementIdKey

val LocalElementRegistry = staticCompositionLocalOf { ElementRegistry() }

/** The element currently being composed into, so nesting needs no explicit parent argument. */
val LocalElementParent = compositionLocalOf<String?> { null }

/** The route being composed, inherited by every element under it. */
val LocalElementRoute = compositionLocalOf { "" }

private val order = atomic(0)

/**
 * Registers this element and keeps its bounds current.
 *
 * Bounds come from `onGloballyPositioned` rather than from a measured pass of our own, so an
 * element that never lays out never reports a rectangle — which is the truth about it.
 */
@Composable
fun Modifier.reaktorElement(
    id: String,
    role: String = "",
    text: String = "",
    contentDescription: String = "",
    testTag: String = "",
    graphNodeId: String = "",
    enabled: Boolean = true,
    clickable: Boolean = false,
    scrollable: Boolean = false,
    onActivate: (() -> Unit)? = null,
): Modifier {
    val registry = LocalElementRegistry.current
    val parent = LocalElementParent.current
    val route = LocalElementRoute.current
    DisposableEffect(registry, id, parent, route) {
        registry.register(
            RegisteredElement(
                id = id,
                parentId = parent,
                order = order.incrementAndGet(),
                role = role,
                text = text,
                contentDescription = contentDescription,
                testTag = testTag,
                graphNodeId = graphNodeId,
                route = route,
                enabled = enabled,
                clickable = clickable || onActivate != null,
                scrollable = scrollable,
                onActivate = onActivate,
            )
        )
        onDispose { registry.unregister(id) }
    }
    return semantics { reaktorElementId = id }.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInRoot()
        registry.updateBounds(id, bounds.left, bounds.top, bounds.right, bounds.bottom)
    }
}

/**
 * Opt-in recomposition counter for a single Composable.
 *
 * Records how many times the surrounding Composable scope recomposes under [elementId] so the
 * workbench Elements/Screen inspector can surface recomposition hotspots without global overhead.
 */
@Composable
fun Modifier.reaktorTrackRecomposition(elementId: String): Modifier {
    val registry = LocalElementRegistry.current
    SideEffect {
        registry.recordRecomposition(elementId)
    }
    return semantics { reaktorElementId = elementId }
}

/** Wraps content so everything inside registers as a child of [id]. */
@Composable
fun ReaktorElementScope(id: String, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalElementParent provides id, content = content)
}

/** Marks the route everything inside belongs to; the join from an element back to navigation. */
@Composable
fun ReaktorRouteScope(route: String, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalElementRoute provides route, content = content)
}

@Composable
fun ReaktorDevTools(
    agent: DevToolsAgent,
    registry: ElementRegistry = LocalElementRegistry.current,
    content: @Composable () -> Unit,
) {
    val layer = rememberCaptureLayer()
    val inspector = rememberPlatformInspector()
    val density = LocalDensity.current.density
    val screenSubscribers by agent.screen.subscribers.collectAsState()
    val screenshotDemands = remember { mutableIntStateOf(0) }
    val pendingDrawSignal = remember { atomic<CompletableDeferred<Unit>?>(null) }
    val allowScreenCapture = agent.policy.mode == DevToolsMode.DebugFull || agent.policy.captureScreenInRelease
    val allowInput = agent.policy.writable
    val allowPrototype = agent.policy.effectiveWritable
    val existingStudio = LocalSurfaceStudio.current
    val studioTarget = remember(agent) {
        StudioTarget(agent.agentId, agent.displayName)
    }
    val surfaceInspector = remember(inspector, studioTarget, density) {
        SurfaceMergedInspector(inspector, studioTarget, density)
    }
    val feed = remember(agent, layer, surfaceInspector, registry, density) {
        ScreenFeed(agent, layer, density, { mergedTree(surfaceInspector, registry) })
    }
    val prototypeSession = remember(agent, allowPrototype) {
        if (allowPrototype) PrototypeSession() else null
    }
    DisposableEffect(agent, registry, layer, feed, allowScreenCapture, allowInput, allowPrototype, studioTarget, prototypeSession, surfaceInspector) {
        val input = if (allowInput) inputHandler(surfaceInspector, registry) else null
        val overrideHandler = if (allowPrototype) LivePrototypeBridge.overrideHandler(studioTarget) else null
        val literalsHandler = if (allowPrototype) LivePrototypeBridge.literalsHandler() else null
        val blueprintHandler = prototypeSession?.let(LivePrototypeBridge::blueprintHandler)
        val tokensHandler = if (allowPrototype) LivePrototypeBridge.tokensHandler() else null
        val dexHandler = if (allowPrototype) LivePrototypeBridge.dexHandler() else null
        agent.semanticsProvider = ComposeSemanticsProvider(surfaceInspector, registry)
        if (allowScreenCapture) {
            agent.screenshotProvider = ComposeScreenshotProvider(
                layer = layer,
                prepareFrame = {
                    val alreadyActive = agent.screen.subscribers.value > 0
                    screenshotDemands.intValue += 1
                    if (!alreadyActive) {
                        val signal = CompletableDeferred<Unit>()
                        pendingDrawSignal.value = signal
                        withTimeoutOrNull(250L) { signal.await() }
                    }
                },
                releaseFrame = {
                    screenshotDemands.intValue = (screenshotDemands.intValue - 1).coerceAtLeast(0)
                },
            )
            agent.screenFeed = feed
        }
        if (input != null) agent.register(input)
        if (overrideHandler != null) agent.register(overrideHandler)
        if (literalsHandler != null) agent.register(literalsHandler)
        if (blueprintHandler != null) agent.register(blueprintHandler)
        if (tokensHandler != null) agent.register(tokensHandler)
        if (dexHandler != null) agent.register(dexHandler)
        val streaming = if (allowScreenCapture) feed.start(agent.scope()) else null
        onDispose {
            streaming?.cancel()
            if (input != null) agent.unregister(input)
            if (overrideHandler != null) agent.unregister(overrideHandler)
            if (literalsHandler != null) agent.unregister(literalsHandler)
            if (blueprintHandler != null) agent.unregister(blueprintHandler)
            if (tokensHandler != null) agent.unregister(tokensHandler)
            if (dexHandler != null) agent.unregister(dexHandler)
            prototypeSession?.dispose()
            agent.semanticsProvider = null
            agent.screenshotProvider = null
            agent.screenFeed = null
        }
    }
    val captureActive = { allowScreenCapture && (screenSubscribers > 0 || screenshotDemands.intValue > 0) }
    val activeStudio = remember(existingStudio, studioTarget) {
        if (existingStudio == null) studioTarget else ChainedSurfaceStudio(existingStudio, studioTarget)
    }
    CompositionLocalProvider(
        LocalElementRegistry provides registry,
        LocalSurfaceStudio provides activeStudio,
        LocalPrototypeSession provides prototypeSession,
    ) {
        CaptureRoot(
            layer = layer,
            active = captureActive,
            onDraw = {
                LaunchTiming.firstFrame(agent)
                pendingDrawSignal.getAndSet(null)?.complete(Unit)
                feed.onDraw()
            },
            content = content,
        )
    }
}

@Composable
private fun CaptureRoot(
    layer: GraphicsLayer,
    active: () -> Boolean,
    onDraw: () -> Unit,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = Modifier.captureInto(layer, active, onDraw)) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints) }
        val width = placeables.maxOfOrNull { it.width } ?: constraints.minWidth
        val height = placeables.maxOfOrNull { it.height } ?: constraints.minHeight
        layout(width, height) { placeables.forEach { it.place(0, 0) } }
    }
}

/** Composes an outer [SurfaceStudio] (e.g. `BrowserPreview` or Studio canvas) with DevTools' [StudioTarget]. */
private class ChainedSurfaceStudio(
    private val outer: SurfaceStudio,
    private val inner: SurfaceStudio,
) : SurfaceStudio {
    @Composable
    override fun Element(call: SurfaceCall, render: @Composable (SurfaceEdits) -> Unit) {
        outer.Element(call) { outerEdits ->
            val chained = SurfaceCall(
                kind = call.kind,
                modifier = outerEdits.modifier,
                fields = call.fields,
                appearance = call.appearance,
                appearanceKey = call.appearanceKey,
                slots = call.slots,
                flow = call.flow,
                contract = call.contract,
                anchor = call.anchor,
                elementId = call.elementId,
            )
            inner.Element(chained) { innerEdits ->
                render(object : SurfaceEdits by innerEdits {
                    override fun value(field: String): String? = innerEdits.value(field) ?: outerEdits.value(field)
                })
            }
        }
    }
}

/**
 * Enriches [PlatformInspector] with live [StudioTarget] Surface nodes (source anchors, contract kinds,
 * bounds, and semantic actions) so DevTools & Studio receive complete Surface parity even on platforms
 * whose native accessibility bridge omits Compose canvas elements (JVM Desktop & Compose Web).
 */
private class SurfaceMergedInspector(
    private val delegate: PlatformInspector?,
    private val studioTarget: StudioTarget,
    private val density: Float,
) : PlatformInspector {
    override suspend fun tree(): List<SemanticsNodeFact> {
        val native = delegate?.tree().orEmpty()
        val snap = runCatching { studioTarget.snapshot() }.getOrNull() ?: return native
        if (snap.nodes.isEmpty()) return native
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val byKey = snap.nodes.associateBy { it.stableElementId }
        val enrichedNative = native.map { node ->
            val match = byKey[node.id] ?: byKey[node.testTag]
            if (match == null) node else node.copy(
                source = match.provenance.anchor?.canonicalId ?: node.source,
                route = match.provenance.route?.ifBlank { node.route } ?: node.route,
                graphNodeId = match.provenance.graphNodeId?.ifBlank { node.graphNodeId } ?: node.graphNodeId,
            )
        }
        val present = enrichedNative.flatMap { listOf(it.id, it.testTag) }.filter(String::isNotBlank).toSet()
        val missingSurface = snap.nodes.mapIndexedNotNull { idx, node ->
            if (node.stableElementId in present || node.id in present) return@mapIndexedNotNull null
            SemanticsNodeFact(
                id = node.stableElementId,
                parentId = node.parentId,
                depth = if (node.parentId == null) 0 else 1,
                role = node.semantics.role ?: node.kind,
                text = node.semantics.contentText.orEmpty(),
                contentDescription = node.semantics.label.orEmpty(),
                testTag = node.provenance.elementId ?: node.id,
                graphNodeId = node.provenance.graphNodeId.orEmpty(),
                route = node.provenance.route.orEmpty(),
                left = node.bounds.x * scale,
                top = node.bounds.y * scale,
                right = (node.bounds.x + node.bounds.width) * scale,
                bottom = (node.bounds.y + node.bounds.height) * scale,
                enabled = node.semantics.enabled,
                clickable = "click" in node.semantics.actions || "activate" in node.semantics.actions,
                actions = node.semantics.actions.toList(),
                source = node.provenance.anchor?.canonicalId ?: "surface:${node.kind}",
            )
        }
        return enrichedNative + missingSurface
    }

    override suspend fun perform(command: AgentCommand): AgentCommandResult? {
        if (command.action == "click" || command.action == "activate") {
            val id = command.arguments["id"].orEmpty()
            if (id.isNotBlank()) {
                val res = runCatching {
                    studioTarget.perform(dev.shibasis.reaktor.surface.target.TargetOperation.Activate(id))
                }.getOrNull()
                if (res is dev.shibasis.reaktor.surface.target.OperationOutcome.Applied) {
                    return AgentCommandResult(command.id, true, "Activated Surface element $id")
                }
            }
        }
        return delegate?.perform(command)
    }
}
