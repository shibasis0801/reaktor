package dev.shibasis.reaktor.io.network

import dev.shibasis.reaktor.io.network.websocket.ConnectionState
import dev.shibasis.reaktor.io.network.websocket.ExponentialBackoffStrategy
import dev.shibasis.reaktor.io.network.websocket.Heartbeat
import dev.shibasis.reaktor.io.network.websocket.WebSocket
import dev.shibasis.reaktor.io.network.websocket.WebSocketOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class DeadConnectionTest {
    private fun server(port: Int = 0): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/answers" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                            if (text == "ping") webSocket.send("pong")
                        }

                        override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
        }
        start(port)
    }

    private fun socket(url: String, client: HttpClient) = WebSocket(
        options = WebSocketOptions(
            heartbeat = Heartbeat(
                every = 100.milliseconds,
                wait = 400.milliseconds,
                ping = "ping",
                pong = "pong",
            ),
        ),
        urlProvider = { url },
        reconnectionStrategy = ExponentialBackoffStrategy(
            minDelay = 50.milliseconds,
            maxDelay = 200.milliseconds,
            maxRetries = Int.MAX_VALUE,
            jitter = Duration.ZERO,
        ),
        dispatcher = Dispatchers.Default,
        httpClient = client,
    )

    @Test
    fun aServerThatVanishesDoesNotThrowOutOfTheSocket() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val client = HttpClient(OkHttp) { install(WebSockets) }
        val initialServer = server()
        val port = initialServer.port
        val url = initialServer.url("/answers").toString().replaceFirst("http", "ws")
        var first: MockWebServer? = initialServer
        var second: MockWebServer? = null
        val socket = socket(url, client)
        try {
            val initial = withTimeout(5_000) { socket.state.filterIsInstance<ConnectionState.Open>().first() }

            first?.shutdown()
            first = null
            withTimeout(5_000) { socket.state.first { it !is ConnectionState.Open } }
            delay(1_000.milliseconds)
            assertTrue(uncaught.isEmpty(), "escaped the socket: ${uncaught.map { it::class.simpleName + ": " + it.message }}")

            second = server(port)
            withTimeout(10_000) {
                socket.state.filterIsInstance<ConnectionState.Open>().first { it.session !== initial.session }
            }
            assertTrue(uncaught.isEmpty(), "escaped the socket: ${uncaught.map { it::class.simpleName + ": " + it.message }}")
        } finally {
            socket.disconnect()
            client.close()
            first?.shutdown()
            second?.shutdown()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test
    fun sendingIntoADeadConnectionIsAFailureNotAThrow() = runBlocking {
        val client = HttpClient(OkHttp) { install(WebSockets) }
        val initialServer = server()
        val url = initialServer.url("/answers").toString().replaceFirst("http", "ws")
        var activeServer: MockWebServer? = initialServer
        val socket = WebSocket(urlProvider = { url }, dispatcher = Dispatchers.Default, httpClient = client)
        try {
            withTimeout(5_000) { socket.state.filterIsInstance<ConnectionState.Open>().first() }
            activeServer?.shutdown()
            activeServer = null
            val immediate = (1..20).map { runCatching { socket.sender.send("after the server went") } }
            withTimeout(5_000) { socket.state.first { it !is ConnectionState.Open } }
            val after = (1..20).map { runCatching { socket.sender.send("after the server went") } }
            val results = immediate + after
            assertTrue(results.all { it.isSuccess }, "send threw: ${results.firstOrNull { it.isFailure }?.exceptionOrNull()}")
            assertTrue(after.all { it.getOrThrow().isFailure }, "expected send to fail after the server stopped")
        } finally {
            socket.disconnect()
            client.close()
            activeServer?.shutdown()
        }
    }
}
