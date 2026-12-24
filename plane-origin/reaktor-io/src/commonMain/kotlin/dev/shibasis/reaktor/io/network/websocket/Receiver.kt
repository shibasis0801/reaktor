package dev.shibasis.reaktor.io.network.websocket

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.io.network.SocketEventKind
import dev.shibasis.reaktor.io.network.SocketObservation

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class Receiver(
    webSocket: WebSocket
): Listener(webSocket) {
    private val _textFrames = MutableSharedFlow<Frame.Text>(
        replay = webSocket.options.receiverReplay,
        extraBufferCapacity = FrameBufferCapacity,
    )
    val textFrames: SharedFlow<Frame.Text> = _textFrames.asSharedFlow()

    private val _binaryFrames = MutableSharedFlow<Frame.Binary>(
        replay = webSocket.options.receiverReplay,
        extraBufferCapacity = FrameBufferCapacity,
    )
    val binaryFrames: SharedFlow<Frame.Binary> = _binaryFrames.asSharedFlow()

    override suspend fun onConnect(state: ConnectionState.Open) {
        super.onConnect(state)
        val session = state.session
        val beat = webSocket.options.heartbeat
        var heard = TimeSource.Monotonic.markNow()
        val pulse = beat?.let { launch { pulse(session, it) { heard } } }
        launch {
            val cause = try {
                for (frame in session.incoming) {
                    heard = TimeSource.Monotonic.markNow()
                    when (frame) {
                        is Frame.Text -> {
                            val text = frame.readText()
                            val heartbeat = beat != null && text == beat.pong
                            SocketObservation.publish(webSocket.observedConnection, webSocket.observedUrl, SocketEventKind.Received,
                                text = text, bytes = frame.data.size.toLong(), heartbeat = heartbeat)
                            if (!heartbeat) _textFrames.emit(frame)
                        }
                        is Frame.Binary -> {
                            SocketObservation.publish(webSocket.observedConnection, webSocket.observedUrl, SocketEventKind.Received,
                                bytes = frame.data.size.toLong(), binary = true)
                            _binaryFrames.emit(frame)
                        }
                        else -> Unit
                    }
                }
                null
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                e
            }
            pulse?.cancel()
            val reason = withTimeoutOrNull(1.seconds) {
                runCatchingCancellable { session.closeReason.await() }.getOrNull()
            }
            webSocket.dropped(session, cause, reason)
        }
    }

    private suspend fun pulse(session: DefaultClientWebSocketSession, beat: Heartbeat, heard: () -> TimeSource.Monotonic.ValueTimeMark) {
        while (session.isActive) {
            delay(beat.every)
            val asked = TimeSource.Monotonic.markNow()
            val sent = runCatchingCancellable { session.send(Frame.Text(beat.ping)) }
            if (sent.isFailure) {
                session.cancel(CancellationException("Heartbeat ping failed", sent.exceptionOrNull()))
                return
            }
            SocketObservation.publish(webSocket.observedConnection, webSocket.observedUrl, SocketEventKind.Sent, text = beat.ping, heartbeat = true)
            delay(beat.wait)
            if (heard() < asked) {
                session.cancel(CancellationException("No ${beat.pong} within ${beat.wait}"))
                return
            }
        }
    }

    private companion object {
        const val FrameBufferCapacity = 64
    }
}
