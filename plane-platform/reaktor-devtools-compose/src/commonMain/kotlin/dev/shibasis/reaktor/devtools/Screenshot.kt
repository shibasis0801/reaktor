package dev.shibasis.reaktor.devtools

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import kotlin.io.encoding.Base64

/** Encodes a captured frame. PNG rather than JPEG because a UI capture is flat colour and text. */
expect fun ImageBitmap.encodeToPngBytes(): ByteArray?

internal expect suspend fun GraphicsLayer.readPixels(): ImageBitmap?

/**
 * Captures the app's own surface.
 *
 * The host can already screenshot a device — `adb exec-out screencap`, `simctl io screenshot` —
 * so this exists for the thing those cannot do: the capture comes from the same composition that
 * produced the element tree, so a frame and its bounds describe the same instant. A host capture
 * taken a moment later does not.
 *
 * When live screen mirroring is idle, [prepareFrame] temporarily enables layer recording for one
 * draw pass so idle apps pay zero offscreen GPU recording cost.
 */
class ComposeScreenshotProvider(
    private val layer: GraphicsLayer,
    private val prepareFrame: (suspend () -> Unit)? = null,
    private val releaseFrame: (() -> Unit)? = null,
) : ScreenshotProvider {
    override suspend fun capture(): ScreenshotResponse {
        prepareFrame?.invoke()
        return try {
            val bitmap = layer.readPixels()
                ?: return ScreenshotResponse("", 0, 0, "The surface has not drawn yet")
            val png = bitmap.encodeToPngBytes()
                ?: return ScreenshotResponse("", bitmap.width, bitmap.height, "This platform cannot encode a PNG")
            ScreenshotResponse(
                pngBase64 = Base64.encode(png),
                widthPixels = bitmap.width,
                heightPixels = bitmap.height,
            )
        } finally {
            releaseFrame?.invoke()
        }
    }
}

/**
 * Records the composition into a layer the agent can read back — ONLY when [active] returns true.
 *
 * When no workbench is subscribed to the screen stream and no one-shot screenshot is pending,
 * this draws content directly without recording an offscreen GPU layer.
 */
@Composable
internal fun Modifier.captureInto(
    layer: GraphicsLayer,
    active: () -> Boolean = { true },
    onDraw: () -> Unit,
): Modifier = drawWithContent {
    if (active()) {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    } else {
        drawContent()
    }
    onDraw()
}

@Composable
internal fun rememberCaptureLayer(): GraphicsLayer = rememberGraphicsLayer()

