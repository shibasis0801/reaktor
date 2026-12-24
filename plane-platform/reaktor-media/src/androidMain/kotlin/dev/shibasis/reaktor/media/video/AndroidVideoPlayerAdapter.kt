package dev.shibasis.reaktor.media.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.MediaController
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.media.temporaryVideoExtension
import dev.shibasis.reaktor.media.withTemporaryMediaFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

class AndroidVideoPlayerAdapter(context: Context) : VideoPlayerAdapter<Context>(context) {
    @Composable
    override fun Render(source: VideoSource, modifier: Modifier) {
        val context = LocalContext.current
        Box(modifier.background(Color.Black)) {
            key(source) {
                val uri by produceState<Uri?>(null) {
                    when (source) {
                        is VideoSource.Remote -> value = Uri.parse(source.url)
                        is VideoSource.Local -> {
                            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(source.mimeType)
                                .temporaryVideoExtension()
                            try {
                                withTemporaryMediaFile((controller ?: context).cacheDir.absolutePath, extension) { path ->
                                    val file = File(path)
                                    withContext(Dispatchers.IO) { file.writeBytes(source.bytes) }
                                    value = Uri.fromFile(file)
                                    awaitCancellation()
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Logger.e(failure) { "Video could not be staged for playback" }
                            }
                        }
                    }
                }
                uri?.let { target ->
                    AndroidView(
                        factory = ::VideoFrame,
                        modifier = Modifier.fillMaxSize(),
                        update = { it.show(target) },
                        onRelease = { it.release() },
                    )
                }
            }
        }
    }
}

private class VideoFrame(context: Context) : FrameLayout(context), TextureView.SurfaceTextureListener {
    private val texture = TextureView(context)
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var uri: Uri? = null
    private var prepared = false
    private var buffering = 0
    private var sourceWidth = 0
    private var sourceHeight = 0
    private val controls = MediaController(context, false)

    init {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        texture.surfaceTextureListener = this
        controls.setAnchorView(this)
        controls.setMediaPlayer(object : MediaController.MediaPlayerControl {
            override fun start() { readyPlayer()?.start() }
            override fun pause() { readyPlayer()?.pause() }
            override fun getDuration(): Int = readyPlayer()?.duration ?: 0
            override fun getCurrentPosition(): Int = readyPlayer()?.currentPosition ?: 0
            override fun seekTo(position: Int) { readyPlayer()?.seekTo(position) }
            override fun isPlaying(): Boolean = readyPlayer()?.isPlaying == true
            override fun getBufferPercentage(): Int = buffering
            override fun canPause(): Boolean = prepared
            override fun canSeekBackward(): Boolean = prepared
            override fun canSeekForward(): Boolean = prepared
            override fun getAudioSessionId(): Int = readyPlayer()?.audioSessionId ?: 0
        })
        setOnClickListener {
            if (prepared && isAttachedToWindow) {
                if (controls.isShowing) controls.hide() else controls.show()
            }
        }
    }

    fun show(target: Uri) {
        if (uri == target) return
        uri = target
        open()
    }

    fun release() {
        uri = null
        releasePlayer()
        surface?.release()
        surface = null
    }

    private fun readyPlayer(): MediaPlayer? = player.takeIf { prepared }

    private fun releasePlayer() {
        controls.hide()
        prepared = false
        buffering = 0
        player?.release()
        player = null
    }

    private fun open() {
        val target = uri ?: return
        val output = surface ?: return
        releasePlayer()
        val candidate = MediaPlayer()
        player = candidate
        try {
            candidate.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            candidate.setSurface(output)
            candidate.setDataSource(context, target)
            candidate.setOnVideoSizeChangedListener { _, width, height ->
                sourceWidth = width
                sourceHeight = height
                fit()
            }
            candidate.setOnBufferingUpdateListener { _, percent -> buffering = percent }
            candidate.setOnPreparedListener {
                prepared = true
                if (windowVisibility == VISIBLE) it.start()
            }
            candidate.setOnCompletionListener { if (isAttachedToWindow) controls.show(0) }
            candidate.setOnErrorListener { _, _, _ ->
                releasePlayer()
                true
            }
            candidate.prepareAsync()
        } catch (failure: Exception) {
            releasePlayer()
            Logger.e(failure) { "Video playback could not start" }
        }
    }

    private fun fit() {
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0) return
        val scale = min(width / sourceWidth.toFloat(), height / sourceHeight.toFloat())
        texture.layoutParams = LayoutParams((sourceWidth * scale).toInt(), (sourceHeight * scale).toInt(), Gravity.CENTER)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { fit() }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) {
            readyPlayer()?.pause()
            controls.hide()
        }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture)
        open()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releasePlayer()
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}
