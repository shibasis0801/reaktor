package dev.shibasis.reaktor.web.desktop

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.shibasis.reaktor.web.WebViewportConfig

/** Compose measures in window pixels. AppKit and AWT use points relative to the window content. */
internal data class DesktopBounds(
    val page: Rect,
    val clip: Rect,
    val density: Float,
    val zoom: Double,
) {
    val localClip: Rect get() = clip.translate(-page.topLeft)

    /** Compose density includes UI zoom. The native window measures points at the display's own scale. */
    fun onDisplay(displayDensity: Float): DesktopBounds {
        if (displayDensity == density) return this
        val pageZoom = if (zoom == 0.0) 0.0 else (zoom * density / displayDensity).coerceIn(0.1, 5.0)
        return copy(density = displayDensity, zoom = pageZoom)
    }

    fun nativeCoordinates(): DoubleArray {
        val unit = density.toDouble()
        return doubleArrayOf(
            page.left / unit, page.top / unit, page.width / unit, page.height / unit,
            clip.left / unit, clip.top / unit, clip.width / unit, clip.height / unit,
        )
    }
}

internal fun WebViewportConfig.boundsIn(
    host: Rect,
    visible: Rect,
    density: Float,
): DesktopBounds {
    val size = logicalSize?.let {
        Size(it.width.value * scale * density, it.height.value * scale * density)
    } ?: host.size
    val page = Rect(host.topLeft, size)
    val stage = clipBoundsInWindow?.intersect(visible) ?: visible
    val clip = page.intersect(stage).takeUnless { it.isEmpty } ?: Rect.Zero
    val zoom = if (logicalSize != null || scale != 1f) scale.toDouble() else 0.0
    return DesktopBounds(page, clip, density, zoom)
}
