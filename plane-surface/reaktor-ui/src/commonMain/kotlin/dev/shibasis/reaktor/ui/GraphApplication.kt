package dev.shibasis.reaktor.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.ui.GraphContent
import dev.shibasis.reaktor.graph.ui.LocalGraphReducedMotion
import dev.shibasis.reaktor.surface.compose.LocalReducedMotion

@Composable
fun GraphApplication(
    graph: Graph,
    modifier: Modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
    containerColor: Color = Color.Unspecified,
) = themed {
    MaterialTheme(
        colorScheme = colors,
        typography = text,
        shapes = shapes,
    ) {
        Wrap {
            Scaffold(
                modifier = modifier,
                containerColor = if (containerColor == Color.Unspecified) {
                    MaterialTheme.colorScheme.background
                } else {
                    containerColor
                },
            ) {
                CompositionLocalProvider(LocalGraphReducedMotion provides LocalReducedMotion.current) {
                    GraphContent(graph)
                }
            }
        }
    }
}
