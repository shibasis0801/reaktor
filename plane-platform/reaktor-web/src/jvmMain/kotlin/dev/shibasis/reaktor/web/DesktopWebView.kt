package dev.shibasis.reaktor.web

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.web.desktop.DesktopBounds
import dev.shibasis.reaktor.web.desktop.DesktopController
import dev.shibasis.reaktor.web.desktop.boundsIn
import dev.shibasis.reaktor.web.desktop.observeBounds
import dev.shibasis.reaktor.web.desktop.observeInput
import dev.shibasis.reaktor.web.desktop.onEdt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Color
import java.awt.EventQueue
import javax.swing.JPanel
import javax.swing.SwingUtilities

class DesktopWebView(
    private val runtime: WebRuntime,
    content: WebContent,
    private val options: WebViewOptions = WebViewOptions(),
    private val bridge: WebBridge? = null,
    viewport: WebViewportConfig = WebViewportConfig(),
) : JPanel(BorderLayout()), AutoCloseable {
    constructor(runtime: WebRuntime, content: WebContent, debug: Boolean) :
        this(runtime, content, WebViewOptions(debug = debug))

    private val mutableSession = MutableStateFlow<WebSession?>(null)
    private val mutableFailure = MutableStateFlow<Throwable?>(null)
    private val mutableAttached = MutableStateFlow(false)
    private val refresh = MutableStateFlow(0L)
    val sessionState: StateFlow<WebSession?> = mutableSession.asStateFlow()
    val failures: StateFlow<Throwable?> = mutableFailure.asStateFlow()
    val attached: StateFlow<Boolean> = mutableAttached.asStateFlow()
    internal val frameRequests = refresh.asStateFlow()
    val session: WebSession? get() = sessionState.value
    val failure: Throwable? get() = failures.value
    val nativeAttached: Boolean get() = attached.value

    private val canvas = Canvas()
    private var lastExit: Long? = null
    private var desiredContent = content
    private var controller: DesktopController? = null
    private var lastBounds: DesktopBounds? = null
    private var placement: DesktopBounds? = null
    private var disposed = false

    var viewport: WebViewportConfig = viewport
        set(value) = onEdt {
            if (field != value) {
                field = value
                updateBounds()
            }
        }

    var contentVisible: Boolean = true
        set(value) = onEdt {
            if (field != value) {
                field = value
                updateBounds()
            }
        }

    internal fun place(bounds: DesktopBounds?, visible: Boolean) = onEdt {
        val changed = placement != bounds
        placement = bounds
        if (contentVisible != visible) {
            contentVisible = visible
        } else if (changed) {
            updateBounds()
        }
    }

    override fun setBackground(color: Color?) {
        super.setBackground(color)
        components.forEach { it.background = color }
    }

    init {
        add(canvas, BorderLayout.CENTER)
        canvas.observeInput(::focusWebView, ::refreshOnExit)
        canvas.observeBounds(::updateBounds)
    }

    private fun refreshOnExit() {
        val now = System.nanoTime()
        if (!contentVisible || lastExit?.let { now - it < 500_000_000L } == true) return
        lastExit = now
        refresh.value++
    }

    override fun addNotify() {
        super.addNotify()
        EventQueue.invokeLater {
            if (!disposed && isDisplayable && session == null) openSession()
        }
    }

    private fun openSession() {
        val host = object : WebViewHost {
            override fun create(): WebViewController =
                DesktopController(canvas, options, ::onAttached, ::onFailure).also { controller = it }
        }
        runCatchingCancellable {
            val opened = runtime.open(host, options, bridge)
            mutableSession.value = opened
            opened.load(desiredContent)
            updateBounds()
        }.onFailure(::onFailure)
    }

    private fun onAttached() {
        if (disposed || session?.state?.value?.closed != false) return
        mutableAttached.value = true
        updateBounds()
    }

    private fun onFailure(error: Throwable) {
        mutableFailure.value = error
        closeSession()
    }

    fun load(content: WebContent) = onEdt {
        check(!disposed) { "Desktop WebView is closed" }
        desiredContent = content
        session?.load(content)
    }

    fun focusWebView() = onEdt { controller?.focus() }

    /** A collapsed peer stays at its last page size so hiding it never reflows the document. */
    private fun updateBounds() {
        val window = SwingUtilities.getWindowAncestor(canvas) ?: return
        val displayDensity = window.graphicsConfiguration.defaultTransform.scaleX.toFloat()
        val measured = canvas.width > 0 && canvas.height > 0
        val previous = lastBounds
        val layout = placement ?: if (measured) {
            canvas.boundsIn(window, viewport, displayDensity)
        } else {
            previous ?: return
        }
        val bounds = layout.onDisplay(displayDensity)
        lastBounds = bounds
        val visible = measured && canvas.isShowing && contentVisible && !bounds.clip.isEmpty
        controller?.bounds(bounds, visible)
        if (previous == null || bounds.page.size != previous.page.size || bounds.zoom != previous.zoom) refresh.value++
    }

    private fun closeSession() {
        session?.close()
        mutableSession.value = null
        controller = null
        mutableAttached.value = false
    }

    override fun removeNotify() {
        closeSession()
        super.removeNotify()
    }

    override fun close() = onEdt {
        if (!disposed) {
            disposed = true
            closeSession()
        }
    }
}
