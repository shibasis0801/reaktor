package dev.shibasis.reaktor.blueprint.product

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.skiaShader
import androidx.compose.ui.platform.LocalPlatformPrefetchScheduler
import androidx.compose.ui.platform.PlatformPrefetchRequest
import androidx.compose.ui.platform.PlatformPrefetchRequestScope
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.VertexMode

private val plain by lazy { Paint() }
private val textured by lazy { Paint() }

internal actual fun DrawScope.drawSurfaceGraphMesh(mesh: SurfaceGraphMesh, shader: Shader?, from: Int, to: Int) {
    val canvas = drawContext.canvas.skiaCanvas
    val withTexture = shader != null
    val paint = if (!withTexture) plain else textured.apply { this.shader = shader.skiaShader }
    val blendMode = if (!withTexture) BlendMode.DST else BlendMode.MODULATE
    for (b in from until to) {
        val slice = mesh.slice(b, withTexture)
        canvas.drawVertices(
            VertexMode.TRIANGLES,
            slice.positions,
            slice.colors,
            slice.texture,
            slice.indices,
            blendMode,
            paint,
        )
    }
}

internal actual fun surfaceGraphFrameElapsed(): Double = Double.NaN
internal actual val surfaceGraphViewportBridge: dev.shibasis.composeflow.compose.interaction.FlowViewportPlatformBridge? = null
internal actual val surfaceGraphMeshGrid = false

@OptIn(InternalComposeUiApi::class)
@Composable
internal actual fun surfaceGraphIdle(): (((Long) -> Boolean) -> Unit)? {
    val scheduler = LocalPlatformPrefetchScheduler.current
    return remember(scheduler) { { work -> scheduler.scheduleHighPriorityPrefetch(object : PlatformPrefetchRequest { override fun PlatformPrefetchRequestScope.execute() = work(availableTimeNanos()) }) } }
}
