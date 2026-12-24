package dev.shibasis.reaktor.web.desktop

import androidx.compose.ui.geometry.Rect
import dev.shibasis.reaktor.web.WebViewportConfig
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Point
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyBoundsAdapter
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.lang.reflect.InvocationTargetException
import javax.swing.SwingUtilities

internal fun Canvas.observeInput(onFocus: () -> Unit, onExit: () -> Unit) {
    addFocusListener(object : FocusAdapter() {
        override fun focusGained(event: FocusEvent) = onFocus()
    })
    addMouseListener(object : MouseAdapter() {
        override fun mouseExited(event: MouseEvent) = onExit()
    })
}

internal fun Canvas.observeBounds(update: () -> Unit) {
    addComponentListener(object : ComponentAdapter() {
        override fun componentResized(event: ComponentEvent) = update()
        override fun componentMoved(event: ComponentEvent) = update()
    })
    addHierarchyBoundsListener(object : HierarchyBoundsAdapter() {
        override fun ancestorMoved(event: HierarchyEvent) = update()
        override fun ancestorResized(event: HierarchyEvent) = update()
    })
    addHierarchyListener { event ->
        if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) update()
    }
}

internal fun Canvas.boundsIn(window: Window, viewport: WebViewportConfig, density: Float): DesktopBounds {
    val origin = SwingUtilities.convertPoint(this, Point(), window)
    val left = (origin.x - window.insets.left) * density
    val top = (origin.y - window.insets.top) * density
    val host = Rect(left, top, left + width * density, top + height * density)
    return viewport.boundsIn(host, host, density)
}

internal fun onEdt(action: () -> Unit) {
    if (EventQueue.isDispatchThread()) return action()
    try {
        EventQueue.invokeAndWait(action)
    } catch (error: InvocationTargetException) {
        throw error.cause ?: error
    }
}
