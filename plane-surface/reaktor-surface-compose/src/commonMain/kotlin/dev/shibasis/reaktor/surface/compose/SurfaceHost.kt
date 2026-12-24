package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.ThemeSnapshot

@Composable
fun SurfaceHost(
    snapshot: ThemeSnapshot,
    appearances: Appearances = StandardAppearances(),
    environment: SurfaceEnvironment = SurfaceEnvironment(),
    reducedMotion: Boolean = environment.reducedMotion,
    catalog: AppearanceCatalog? = LocalAppearanceCatalog.current,
    onCue: ((FeedbackCue) -> Unit)? = null,
    fillCanvas: Boolean = false,
    content: @Composable () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val cuePlayer = remember(onCue, haptics) {
        onCue ?: { cue: FeedbackCue ->
            when (cue) {
                FeedbackCue.Selection, FeedbackCue.Impact -> haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                FeedbackCue.Threshold, FeedbackCue.Success, FeedbackCue.Warning -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
    }
    SurfaceEnvironmentProvider(environment) {
        CompositionLocalProvider(LocalCuePlayer provides cuePlayer) {
            SurfaceTheme(
                snapshot = snapshot,
                appearances = appearances,
                reducedMotion = reducedMotion,
                catalog = catalog,
            ) {
                if (fillCanvas) {
                    Box(Modifier.fillMaxSize().background(LocalThemeSnapshot.current.schema.fill(Fill.Canvas).color)) {
                        content()
                    }
                } else {
                    content()
                }
            }
        }
    }
}
