package dev.shibasis.reaktor.io.network.websocket

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapability
import dev.shibasis.reaktor.core.capabilities.ConcurrencyCapabilityImpl
import dev.shibasis.reaktor.core.framework.Async
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.io.network.SocketEventKind
import dev.shibasis.reaktor.io.network.SocketObservation
import dev.shibasis.reaktor.io.network.http
import dev.shibasis.reaktor.state.StateMachine
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext as switchContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

enum class ConnectionPhase {
    Idle,
    Connecting,
    Open,
    Closing,
    Closed,
    Failed,
}

object WebSocketMachine : StateMachine<ConnectionPhase>(
    states = ConnectionPhase.entries,
    entry = setOf(ConnectionPhase.Idle),
    inFlight = setOf(ConnectionPhase.Connecting, ConnectionPhase.Closing),
) {
    val startConnect by move(
        setOf(ConnectionPhase.Idle, ConnectionPhase.Failed, ConnectionPhase.Closed),
        into = ConnectionPhase.Connecting,
    )
    val opened by move(ConnectionPhase.Connecting, into = ConnectionPhase.Open)
    val cancelled by move(ConnectionPhase.Connecting, into = ConnectionPhase.Idle)
    val connectFailed by move(ConnectionPhase.Connecting, into = ConnectionPhase.Failed, after = 12.seconds)
    val dropped by move(ConnectionPhase.Open, into = ConnectionPhase.Failed)
    val beginClose by move(
        setOf(ConnectionPhase.Idle, ConnectionPhase.Connecting, ConnectionPhase.Open, ConnectionPhase.Failed),
        into = ConnectionPhase.Closing,
    )
    val closed by move(ConnectionPhase.Closing, into = ConnectionPhase.Closed, after = 5.seconds)
    val retriesExhausted by move(
        setOf(ConnectionPhase.Idle, ConnectionPhase.Failed),
        into = ConnectionPhase.Closed,
    )
}

sealed class ConnectionState {
    data object Idle : ConnectionState()
    data class Connecting(val url: String) : ConnectionState()
    data class Open(val session: DefaultClientWebSocketSession) : ConnectionState()
    data class Closing(val reason: CloseReason) : ConnectionState()
    data class Closed(val reason: CloseReason) : ConnectionState()
    data class Failed(val exception: Exception) : ConnectionState()

    val phase: ConnectionPhase
        get() = when (this) {
            Idle -> ConnectionPhase.Idle
            is Connecting -> ConnectionPhase.Connecting
            is Open -> ConnectionPhase.Open
            is Closing -> ConnectionPhase.Closing
            is Closed -> ConnectionPhase.Closed
            is Failed -> ConnectionPhase.Failed
        }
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
    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var openedAt: TimeSource.Monotonic.ValueTimeMark? = null
    internal var observedConnection: String? = null
        private set
    internal var observedUrl: String? = null
        private set

    init {
        if (options.eager) {
            connectJob = launch { connect() }
        }
    }

    val sender = Sender(this)
    val receiver = Receiver(this)

    private fun transitionTo(next: ConnectionState) {
        val current = connection.value
        check(current.phase == next.phase || WebSocketMachine.allows(current.phase, next.phase)) {
            "WebSocketMachine forbids ${current.phase} -> ${next.phase}"
        }
        connection.value = next
    }

    suspend fun connect() = withContext {
        if (connection.value is ConnectionState.Open ||
            connection.value is ConnectionState.Connecting ||
            connection.value.stopped
        ) {
            if (!connection.value.stopped) Logger.e("Invalid Connection State: ${connection.value.phase}")
            return@withContext
        }

        val currentJob = currentCoroutineContext()[Job]
        connectJob = currentJob
        var url = ""
        try {
            observedConnection = SocketObservation.nextConnection()
            observedUrl = ""
            transitionTo(ConnectionState.Connecting(""))
            url = urlProvider()
            if (connection.value.stopped) return@withContext
            observedUrl = url
            transitionTo(ConnectionState.Connecting(url))
            val extra = headerProvider()
            if (connection.value.stopped) return@withContext
            val session = httpClient.webSocketSession(url) {
                timeout {
                    requestTimeoutMillis = options.connectionTimeout.inWholeMilliseconds
                }
                extra.forEach { (name, value) -> headers.append(name, value) }
            }
            if (connection.value.stopped) {
                switchContext(NonCancellable) {
                    runCatchingCancellable { session.close(CloseReason(CloseReason.Codes.NORMAL, "")) }
                }
                return@withContext
            }
            SocketObservation.publish(observedConnection, url, SocketEventKind.Opened)
            transitionTo(ConnectionState.Open(session))
            openedAt = TimeSource.Monotonic.markNow()
        } catch (cancelled: CancellationException) {
            if (connection.value is ConnectionState.Connecting) transitionTo(ConnectionState.Idle)
            throw cancelled
        } catch (e: Exception) {
            if (connection.value.stopped) return@withContext
            SocketObservation.publish(
                observedConnection,
                url,
                SocketEventKind.Failed,
                text = e.message ?: e::class.simpleName,
            )
            val failure = SocketRefused.of(e)
            transitionTo(ConnectionState.Failed(failure))
            scheduleReconnect(failure, null)
        } finally {
            if (connectJob === currentJob) connectJob = null
        }
    }

    private fun scheduleReconnect(throwable: Throwable?, reason: CloseReason?) {
        if (connection.value.stopped || reconnectJob?.isActive == true) return
        reconnectJob = launch { reconnect(throwable, reason) }
    }

    suspend fun disconnect(
        reason: CloseReason = CloseReason(CloseReason.Codes.NORMAL, "")
    ) = withContext {
        if (connection.value is ConnectionState.Closed) {
            closeOwnedScopes()
            return@withContext
        }

        reconnectJob?.cancel()
        reconnectJob = null
        connectJob?.cancel()
        connectJob = null

        val previousState = connection.value
        transitionTo(ConnectionState.Closing(reason))
        if (previousState is ConnectionState.Open) {
            SocketObservation.publish(
                observedConnection,
                observedUrl,
                SocketEventKind.Closed,
                text = reason.message,
                code = reason.code.toInt(),
            )
            try {
                previousState.session.close(reason)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Logger.w("Error during close", e)
            }
        }

        transitionTo(ConnectionState.Closed(reason))
        closeOwnedScopes()
    }

    private fun closeOwnedScopes() {
        sender.close()
        receiver.close()
        close()
    }

    suspend fun reconnect(throwable: Throwable?, closeReason: CloseReason? = null) = withContext {
        if (connection.value.stopped) return@withContext

        var failure = throwable
        var reason = closeReason
        while (reconnectionStrategy.shouldReconnect(failure, reason)) {
            reconnectionStrategy.wait()
            if (connection.value.stopped) return@withContext

            connect()
            val attempt = connection.value
            if (attempt is ConnectionState.Open) return@withContext
            if (attempt is ConnectionState.Failed) {
                failure = attempt.exception
                reason = null
            }
        }

        if (!connection.value.stopped) {
            transitionTo(
                ConnectionState.Closed(
                    reason ?: CloseReason(CloseReason.Codes.INTERNAL_ERROR, failure?.message ?: "Reconnection Failure")
                ),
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
                    transitionTo(ConnectionState.Failed(DroppedConnection(reason, cause)))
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
