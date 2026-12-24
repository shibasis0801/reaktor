package dev.shibasis.reaktor.ui.machinesignal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb

fun MachineSignalSnapshot.webChrome(prefix: String = "--surface"): Map<String, String> {
    fun Color.css() = "#" + (compositeOver(colors.canvas).toArgb() and 0xFFFFFF).toString(16).padStart(6, '0')
    return mapOf(
        "$prefix-scheme" to if (mode == MachineSignalMode.Light) "light" else "dark",
        "$prefix-background" to colors.canvas.css(),
        "$prefix-surface" to colors.surface.css(),
        "$prefix-text" to colors.text.css(),
        "$prefix-muted" to colors.textMuted.css(),
        "$prefix-line" to colors.line.css(),
        "$prefix-focus" to colors.controlAccent.css(),
        "$prefix-font" to "system-ui,-apple-system,'Segoe UI',sans-serif",
        "$prefix-font-size" to "${type.label.value}px",
        "$prefix-caption-size" to "${type.caption.value}px",
        "$prefix-space" to "${metrics.controlPadding.value}px",
        "$prefix-gap" to "${metrics.controlGap.value}px",
        "$prefix-focus-width" to "${metrics.focusRing.value}px",
        "$prefix-control-height" to "${metrics.controlHeight.value}px",
    )
}
