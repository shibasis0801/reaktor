package dev.shibasis.reaktor.io.network.websocket

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.readText
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class WebSocketReconnectTest {
    private val server = MockWebServer()
    private val client = HttpClient(OkHttp) { install(WebSockets) }

    @AfterTest
    fun stop() {
        client.close()
        server.shutdown()
    }

    private fun answer(greeting: String, close: CloseReason? = null) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: Response) {
                webSocket.send(greeting)
                close?.let { webSocket.close(it.code.toInt(), it.message) }
            }

            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }))
    }

    private fun socket(retries: Int = 10) = WebSocket(
        options = WebSocketOptions(eager = false),
        urlProvider = { server.url("/room").toString().replaceFirst("http", "ws") },
        reconnectionStrategy = ExponentialBackoffStrategy(minDelay = 50.milliseconds, maxDelay = 100.milliseconds, maxRetries = retries),
        httpClient = client,
    )

    @Test
    fun aServerCloseReconnectsAndTheSameReceiverKeepsDelivering() = runBlocking {
        answer("first", CloseReason(CloseReason.Codes.GOING_AWAY, "Restarting"))
        answer("second")
        val socket = socket()
        val states = mutableListOf<ConnectionState>()
        val watching = launch { socket.state.collect { states += it } }
        val frames = withTimeout(10.seconds) {
            socket.receiver.textFrames.onSubscription { socket.connect() }.map { it.readText() }.take(2).toList()
        }
        assertEquals(listOf("first", "second"), frames)
        assertEquals(2, server.requestCount)
        val dropped = states.filterIsInstance<ConnectionState.Failed>().map { it.exception }.filterIsInstance<DroppedConnection>().single()
        assertEquals(CloseReason.Codes.GOING_AWAY.code, dropped.reason?.code)
        assertIs<ConnectionState.Open>(socket.state.value)
        watching.cancel()
        socket.disconnect()
    }

    @Test
    fun whenRetriesRunOutTheSocketEndsClosedWithTheServersReason() = runBlocking {
        repeat(3) { answer("going away", CloseReason(CloseReason.Codes.GOING_AWAY, "Restarting")) }
        val socket = socket(retries = 2)
        socket.connect()
        val closed = withTimeout(10.seconds) { socket.state.filterIsInstance<ConnectionState.Closed>().first() }
        assertEquals(CloseReason.Codes.GOING_AWAY.code, closed.reason.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aPolicyCloseIsFinal() = runBlocking {
        answer("only", CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
        answer("unexpected")
        val socket = socket()
        socket.connect()
        val closed = withTimeout(10.seconds) { socket.state.filterIsInstance<ConnectionState.Closed>().first() }
        assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, closed.reason.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aRefusedHandshakeIsTypedAndTheSocketRecoversWhenTheServerAccepts() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(401)) }
        answer("welcome")
        val socket = WebSocket(
            options = WebSocketOptions(eager = false),
            urlProvider = { server.url("/room").toString().replaceFirst("http", "ws") },
            reconnectionStrategy = ExponentialBackoffStrategy(minDelay = 50.milliseconds, maxDelay = 100.milliseconds, jitter = 0.milliseconds, refusalCap = 200.milliseconds),
            httpClient = client,
        )
        val states = mutableListOf<ConnectionState>()
        val watching = launch { socket.state.collect { states += it } }
        val frame = withTimeout(10.seconds) { socket.receiver.textFrames.onSubscription { socket.connect() }.map { it.readText() }.first() }
        assertEquals("welcome", frame)
        assertEquals(3, server.requestCount)
        assertEquals(listOf(401, 401), states.filterIsInstance<ConnectionState.Failed>().map { assertIs<SocketRefused>(it.exception).status })
        watching.cancel()
        socket.disconnect()
    }

    @Test
    fun repeatedRefusalsBackOffToTheCapAndOtherFailuresReturnToTheUsualCeiling() = runBlocking {
        assertIs<SocketRefused>(SocketRefused.of(IllegalStateException("Handshake exception, expected status code 101 but was 403")))
        assertIs<IllegalStateException>(SocketRefused.of(IllegalStateException("Handshake exception, expected status code 101 but was 502")))
        val strategy = ExponentialBackoffStrategy(minDelay = 1.seconds, maxDelay = 10.seconds, refusalCap = 5.minutes)
        val refused = SocketRefused(401, IllegalStateException("Handshake exception, expected status code 101 but was 401"))
        val waits = List(8) { strategy.shouldReconnect(refused, null); strategy.currentDelay }
        assertEquals(listOf(1.3.seconds, 10.seconds, 20.seconds, 40.seconds, 80.seconds, 160.seconds, 5.minutes, 5.minutes), waits)
        strategy.shouldReconnect(IllegalStateException("connection reset"), null)
        assertEquals(10.seconds, strategy.currentDelay)
    }

    @Test
    fun disconnectingNeverReconnects() = runBlocking {
        answer("hello")
        answer("unexpected")
        val socket = socket()
        withTimeout(10.seconds) { socket.receiver.textFrames.onSubscription { socket.connect() }.first() }
        socket.disconnect()
        delay(500.milliseconds)
        assertEquals(1, server.requestCount)
        assertTrue(socket.state.value is ConnectionState.Closed)
    }
}
