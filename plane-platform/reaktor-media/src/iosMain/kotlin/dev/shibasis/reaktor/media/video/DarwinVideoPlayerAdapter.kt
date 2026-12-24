package dev.shibasis.reaktor.media.video

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitViewController
import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.media.audio.AudioRecorder
import dev.shibasis.reaktor.media.temporaryVideoExtension
import dev.shibasis.reaktor.media.withTemporaryMediaFile
import kotlinx.coroutines.CancellationException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVKit.AVPlayerViewController
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.UniformTypeIdentifiers.UTType

class DarwinVideoPlayerAdapter : VideoPlayerAdapter<Unit>(Unit) {
    @Composable
    override fun Render(source: VideoSource, modifier: Modifier) {
        Box(modifier.background(Color.Black)) {
            key(source) {
                val url by produceState<NSURL?>(null) {
                    when (source) {
                        is VideoSource.Remote -> value = NSURL.URLWithString(source.url)
                        is VideoSource.Local -> {
                            val extension = UTType.typeWithMIMEType(source.mimeType)?.preferredFilenameExtension
                                .temporaryVideoExtension()
                            try {
                                withTemporaryMediaFile(NSTemporaryDirectory(), extension) { path ->
                                    withContext(Dispatchers.IO) {
                                        SystemFileSystem.sink(Path(path)).buffered().use { it.write(source.bytes) }
                                    }
                                    value = NSURL.fileURLWithPath(path)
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
                url?.let { target ->
                    val player = remember(target) { AVPlayer(uRL = target) }
                    DisposableEffect(player) {
                        playbackSession()
                        player.play()
                        onDispose {
                            player.pause()
                            player.replaceCurrentItemWithPlayerItem(null)
                        }
                    }
                    UIKitViewController(
                        factory = { AVPlayerViewController().apply { allowsPictureInPicturePlayback = false } },
                        modifier = Modifier.fillMaxSize(),
                        update = { it.player = player },
                        onRelease = { it.player = null },
                        properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun playbackSession() {
    if (Feature.AudioRecorder?.recording?.value == true) return
    val session = AVAudioSession.sharedInstance()
    session.setCategory(AVAudioSessionCategoryPlayback, error = null)
    session.setActive(true, error = null)
}
