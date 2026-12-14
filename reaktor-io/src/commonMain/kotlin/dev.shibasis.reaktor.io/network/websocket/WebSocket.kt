package dev.shibasis.reaktor.io.network.websocket

import dev.shibasis.reaktor.io.network.SocketEventKind
import dev.shibasis.reaktor.io.network.SocketObservation

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapability
import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapabilityImpl
import dev.shibasis.reaktor.core.framework.Async
import dev.shibasis.reaktor.io.network.http
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

sealed class ConnectionState {
    data object Idle: ConnectionState()
    data class Connecting(val url: String): ConnectionState()
    data class Open(val session: DefaultClientWebSocketSession): ConnectionState()
    data class Closing(val reason: CloseReason): ConnectionState()
    data class Closed(val reason: CloseReason): ConnectionState()
    data class Failed(val exception: Exception): ConnectionState()
}

data class WebSocketOptions(
    val connectionTimeout: Duration = 12.seconds,
    val eager: Boolean = true,
    val receiverReplay: Int = 0,
    val heartbeat: Heartbeat? = null,
)

data class Heartbeat(
    val every: Duration = 25.seconds,
    val wait: Duration = 10.seconds,
    val ping: String = "ping",
    val pong: String = "pong",
)
/**
 * The last line under a socket's own coroutines. A transport failure that reached one of them was
 * an uncaught exception, and on Android that ends the app; a socket is there to survive the
 * network, so it is logged here and the socket goes on.
 */
internal val socketFailuresAreLogged = CoroutineExceptionHandler { _, error ->
    Logger.w(error) { "Reaktor:WebSocket — a failure reached the socket's scope: ${error::class.simpleName}" }
}

typealias UrlProvider = suspend () -> String

open class WebSocket(
    var options: WebSocketOptions = WebSocketOptions(),
    var urlProvider: UrlProvider, // round-robin if needed, or whatever logic you need.
    var headerProvider: suspend () -> Map<String, String> = { emptyMap() },
    var reconnectionStrategy: ReconnectionStrategy = ExponentialBackoffStrategy(),
    // A single-threaded dispatcher is created from this.
    dispatcher: CoroutineDispatcher = Dispatchers.Async,
    val httpClient: HttpClient = http
): ConcurrencyCapability by ConcurrencyCapabilityImpl(
    context = socketFailuresAreLogged,
    coroutineDispatcher = dispatcher.limitedParallelism(1),
) {
    private val connection = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = connection
    private var reconnectJob: Job? = null
    private var openedAt: TimeSource.Monotonic.ValueTimeMark? = null
    internal var observedConnection: String? = null
        private set
    internal var observedUrl: String? = null
        private set

    init {
        if (options.eager) launch { connect() }
    }

    val sender = Sender(this)
    val receiver = Receiver(this)

    suspend fun connect() = withContext {
        if (connection.value is ConnectionState.Open ||
            connection.value is ConnectionState.Connecting) {
            // The state by its name: a connecting one holds the address, and an address can carry a token.
            Logger.e("Invalid Connection State: ${connection.value::class.simpleName}")
            return@withContext
        }

        val url = urlProvider()
        observedConnection = SocketObservation.nextConnection()
        observedUrl = url
        connection.value = ConnectionState.Connecting(url)
        try {
            val extra = headerProvider()
            val session = httpClient.webSocketSession(url) {
                timeout {
                    requestTimeoutMillis = options.connectionTimeout.inWholeMilliseconds
                }
                extra.forEach { (name, value) -> headers.append(name, value) }
            }
            SocketObservation.publish(observedConnection, url, SocketEventKind.Opened)
            connection.value = ConnectionState.Open(session)
            openedAt = TimeSource.Monotonic.markNow()
        } catch (cancelled: CancellationException) {
            if (connection.value is ConnectionState.Connecting) connection.value = ConnectionState.Idle
            throw cancelled
        } catch (e: Exception) {
            SocketObservation.publish(observedConnection, url, SocketEventKind.Failed, text = e.message ?: e::class.simpleName)
            connection.value = ConnectionState.Failed(e)
            scheduleReconnect(e, null)
        }
    }

    private fun scheduleReconnect(throwable: Throwable?, reason: CloseReason?) {
        if (reconnectJob?.isActive == true) return
        reconnectJob = launch { reconnect(throwable, reason) }
    }

    suspend fun disconnect(
        reason: CloseReason = CloseReason(CloseReason.Codes.NORMAL, "")
    ) = withContext {
        if (connection.value is ConnectionState.Closed) return@withContext

        reconnectJob?.cancel()
        reconnectJob = null

        val previousState = connection.value
        connection.value = ConnectionState.Closing(reason)
        if (previousState is ConnectionState.Open) {
            SocketObservation.publish(observedConnection, observedUrl, SocketEventKind.Closed, text = reason.message, code = reason.code.toInt())
        }

        if (previousState is ConnectionState.Open) {
            try {
                previousState.session.close(reason)
            } catch (e: Exception) {
                Logger.w("Error during close", e)
            }
        }

        connection.value = ConnectionState.Closed(reason)
    }

    suspend fun reconnect(throwable: Throwable?, closeReason: CloseReason? = null) = withContext {
        if (connection.value.stopped) return@withContext

        while (reconnectionStrategy.shouldReconnect(throwable, closeReason)) {
            reconnectionStrategy.wait()
            if (connection.value.stopped) return@withContext

            connect()
            if (connection.value is ConnectionState.Open) return@withContext
        }

        if (!connection.value.stopped) {
            connection.value = ConnectionState.Closed(
                closeReason ?: CloseReason(CloseReason.Codes.INTERNAL_ERROR, throwable?.message ?: "Reconnection Failure")
            )
        }
    }

    internal suspend fun dropped(session: DefaultClientWebSocketSession, cause: Throwable?, reason: CloseReason?) {
        val lost = withContext {
            val current = connection.value
            (current is ConnectionState.Open && current.session === session).also {
                if (it) {
                    if ((openedAt?.elapsedNow() ?: Duration.ZERO) >= SteadyConnection) reconnectionStrategy.reset()
                    SocketObservation.publish(observedConnection, observedUrl, SocketEventKind.Closed,
                        text = reason?.message?.ifBlank { null } ?: cause?.message, code = reason?.code?.toInt())
                    connection.value = ConnectionState.Failed(DroppedConnection(reason, cause))
                }
            }
        }
        if (lost) scheduleReconnect(cause, reason)
    }

    private val ConnectionState.stopped: Boolean
        get() = this is ConnectionState.Closed || this is ConnectionState.Closing
}

class DroppedConnection(val reason: CloseReason?, cause: Throwable?) : Exception(
    reason?.let { "Closed by the server: ${it.knownReason ?: it.code} ${it.message}".trim() } ?: cause?.message ?: "Connection lost",
    cause,
)

private val SteadyConnection = 30.seconds
