package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalWindowInfo
import dev.shibasis.reaktor.surface.compose.LocalReducedMotion
import kotlinx.coroutines.currentCoroutineContext

/** Hosts retaining an obscured tab can suspend decorative motion without disposing the scene. */
val LocalBlueprintVisible = compositionLocalOf { true }

@Composable
internal fun blueprintMotionEnabled(): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    return LocalBlueprintVisible.current && LocalWindowInfo.current.isWindowFocused &&
        !LocalReducedMotion.current && scale?.scaleFactor != 0f
}

/** An activity transition runs once. A persistent status or focus ring then stays at rest. */
internal suspend fun blueprintMotionCycle(periodMillis: Long, paint: (Float) -> Unit) {
    if (periodMillis <= 0 || currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f) return
    val start = withFrameNanos { it }
    val period = periodMillis * 1_000_000L
    var elapsed = 0L
    while (elapsed < period) {
        elapsed = withFrameNanos { it } - start
        if (elapsed < period) paint(elapsed.toFloat() / period)
    }
    paint(0f)
}
