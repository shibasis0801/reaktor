package dev.shibasis.reaktor.web

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpSize
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.surface.Availability
import dev.shibasis.reaktor.surface.Command
import dev.shibasis.reaktor.surface.CommandId
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.compose.Island
import dev.shibasis.reaktor.surface.compose.LocalIslandEpoch
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.findReaktorElementId
import dev.shibasis.reaktor.surface.compose.reaktorElement
import dev.shibasis.reaktor.web.surface.WebSurfacePhase
import dev.shibasis.reaktor.web.surface.webSurfacePhase
import dev.shibasis.reaktor.web.theme.DEFAULT_THEME_CSS_PREFIX
import dev.shibasis.reaktor.web.theme.WebSafeAreaInsets
import dev.shibasis.reaktor.web.theme.buildWebThemeInjectionScript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Identity, accessibility label, and CSS theme-injection settings for a [ReaktorWebView] [Island].
 */
data class WebViewIslandConfig(
    val id: String = "reaktor-webview",
    val label: String = "Web view",
    val themeCssPrefix: String = DEFAULT_THEME_CSS_PREFIX,
    val injectThemeCss: Boolean = true,
)

internal val LocalWebSafeAreaInsets = compositionLocalOf<WebSafeAreaInsets?> { null }

/**
 * Desktop page size before zoom. A null size follows the host. The clip is in Compose window pixels,
 * as returned by boundsInWindow(), and only limits the visible portion of the scaled page.
 */
data class WebViewportConfig(
    val logicalSize: DpSize? = null,
    val scale: Float = 1f,
    val clipBoundsInWindow: Rect? = null,
) {
    init {
        require(scale in 0.1f..5f)
        logicalSize?.let {
            require(it.width.value.isFinite() && it.width.value > 0f)
            require(it.height.value.isFinite() && it.height.value > 0f)
        }
        require(clipBoundsInWindow == null || clipBoundsInWindow.isFinite)
    }
}

@Stable
class WebViewState {
    private val mutableSession = MutableStateFlow<WebSession?>(null)
    val session: StateFlow<WebSession?> = mutableSession.asStateFlow()
    private val mutableFailure = MutableStateFlow<Throwable?>(null)
    val failure: StateFlow<Throwable?> = mutableFailure.asStateFlow()
    private val mutablePhase = MutableStateFlow<WebSurfacePhase>(WebSurfacePhase.Starting)

    /** Where the page stands, as the view reads it. Hosts draw loading, failure and retry from this. */
    val phase: StateFlow<WebSurfacePhase> = mutablePhase.asStateFlow()
    private val mutableHeld = MutableStateFlow(false)

    /** True while the host keeps the page off screen — signing in behind it, say — without closing it. */
    val held: StateFlow<Boolean> = mutableHeld.asStateFlow()

    internal fun attach(session: WebSession?) {
        mutableSession.value = session
        if (session != null) mutableFailure.value = null
    }

    internal fun detach(session: WebSession?) {
        if (session != null) mutableSession.compareAndSet(session, null)
    }

    internal fun fail(error: Throwable?) {
        reportFailure(error)
    }

    internal fun publish(phase: WebSurfacePhase) {
        mutablePhase.value = phase
    }

    fun hold(held: Boolean) {
        mutableHeld.value = held
    }

    fun reportFailure(error: Throwable?) {
        mutableFailure.value = error
    }

    fun reload() {
        session.value?.reload()
    }

    fun back() {
        session.value?.back()
    }

    fun forward() {
        session.value?.forward()
    }

    fun zoom(factor: Double) {
        session.value?.zoom(factor)
    }

    fun focus() {
        session.value?.focus()
    }
}

@Composable
fun rememberWebViewState(): WebViewState = remember { WebViewState() }

/**
 * Native surfaces are rectangular and paint above the composition. Where the window has an overlay
 * host, an overlay covering the view makes it step aside; otherwise remove or hide it while showing
 * an overlapping modal.
 *
 * Wraps the embedded platform surface in an [Island] boundary so Escape-then-Tab leaves the view,
 * host sessions release deterministically on [epoch] changes or disposal via `rememberLease`, and
 * the active [LocalThemeSnapshot] CSS custom properties stay synchronized with `:root`.
 */
@Composable
fun ReaktorWebView(
    runtime: WebRuntime,
    content: WebContent,
    modifier: Modifier = Modifier,
    state: WebViewState = rememberWebViewState(),
    options: WebViewOptions = WebViewOptions(),
    bridge: WebBridge? = null,
    visible: Boolean = true,
    epoch: Long = LocalIslandEpoch.current,
    island: WebViewIslandConfig = WebViewIslandConfig(),
    viewport: WebViewportConfig = WebViewportConfig(),
) {
    ReaktorWebViewIsland(
        modifier = modifier,
        state = state,
        visible = visible,
        epoch = epoch,
        island = island,
    ) {
        PlatformWebView(runtime, content, Modifier.fillMaxSize(), state, options, bridge, viewport)
    }
}

@Composable
internal fun ReaktorWebViewIsland(
    modifier: Modifier,
    state: WebViewState,
    visible: Boolean,
    epoch: Long,
    island: WebViewIslandConfig,
    surface: @Composable () -> Unit,
) {
    val session by state.session.collectAsState()
    val failure by state.failure.collectAsState()
    val page = session?.state?.collectAsState()?.value
    var presented by remember(state, epoch) { mutableStateOf(false) }
    val phase = webSurfacePhase(page, failure, presented)
    SideEffect {
        if (phase == WebSurfacePhase.Ready) presented = true
        state.publish(phase)
    }
    WebThemeCssEffect(session, page, LocalThemeSnapshot.current, rememberWebSafeAreaInsets(), island)
    if (!visible) return
    val identifiedModifier = if (modifier.findReaktorElementId() == null) {
        modifier.reaktorElement(island.id)
    } else {
        modifier
    }
    Island(
        commands = webViewCommands(page),
        onInvoke = { command -> dispatchWebViewCommand(command, state) },
        modifier = identifiedModifier.semantics { contentDescription = island.label },
        focusable = false,
        epoch = epoch,
        content = surface,
    )
}

@Composable
private fun WebThemeCssEffect(
    session: WebSession?,
    page: WebSessionState?,
    theme: ThemeSnapshot,
    safeArea: WebSafeAreaInsets,
    island: WebViewIslandConfig,
) {
    val script = remember(theme, safeArea, island.themeCssPrefix) {
        buildWebThemeInjectionScript(theme, safeArea, island.themeCssPrefix)
    }
    val ready = page != null && !page.closed && page.committedUrl != null
    LaunchedEffect(session, page?.epoch, page?.committedUrl, page?.loading, script, island.injectThemeCss) {
        val active = session ?: return@LaunchedEffect
        if (!island.injectThemeCss || !ready || WebFeature.Evaluation !in active.features) return@LaunchedEffect
        runCatchingCancellable { active.executeJavaScript(script) }
    }
}

@Composable
internal fun rememberWebSafeAreaInsets(): WebSafeAreaInsets {
    LocalWebSafeAreaInsets.current?.let { return it }
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    return WebSafeAreaInsets(
        top = with(density) { insets.getTop(density).toDp().value },
        bottom = with(density) { insets.getBottom(density).toDp().value },
        left = with(density) { insets.getLeft(density, layoutDirection).toDp().value },
        right = with(density) { insets.getRight(density, layoutDirection).toDp().value },
    )
}

private val WebViewReloadCommand = CommandId("webview-reload")
private val WebViewBackCommand = CommandId("webview-back")
private val WebViewForwardCommand = CommandId("webview-forward")

private fun webViewCommands(page: WebSessionState?): CommandSet = CommandSet(
    listOf(
        Command(WebViewReloadCommand, "Reload"),
        Command(
            WebViewBackCommand,
            "Back",
            availability = if (page?.canGoBack == true) {
                Availability.Available
            } else {
                Availability.Unavailable("No previous page")
            },
        ),
        Command(
            WebViewForwardCommand,
            "Forward",
            availability = if (page?.canGoForward == true) {
                Availability.Available
            } else {
                Availability.Unavailable("No next page")
            },
        ),
    ),
)

private fun dispatchWebViewCommand(command: CommandId, state: WebViewState) {
    when (command) {
        WebViewReloadCommand -> state.reload()
        WebViewBackCommand -> state.back()
        WebViewForwardCommand -> state.forward()
    }
}

@Composable
internal expect fun PlatformWebView(
    runtime: WebRuntime,
    content: WebContent,
    modifier: Modifier,
    state: WebViewState,
    options: WebViewOptions,
    bridge: WebBridge?,
    viewport: WebViewportConfig,
)
