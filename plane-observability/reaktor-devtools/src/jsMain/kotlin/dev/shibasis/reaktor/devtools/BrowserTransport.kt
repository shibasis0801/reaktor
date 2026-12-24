package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal class BrowserDialTransport(private val port: Int) : AgentTransport {
    private var current: BrowserChannel? = null
    private var failures = 0

    override val description: String
        get() = "dials the workbench at ${address()}"

    override suspend fun accept(): PeerChannel {
        current?.closed?.await()
        current = null
        if (failures > 0) delay(RedialMillis * failures.coerceAtMost(MaxRedialSteps))
        val channel = BrowserChannel(BrowserSocket(address()))
        return try {
            channel.opened.await()
            failures = 0
            channel.also { current = it }
        } catch (failure: Throwable) {
            failures++
            channel.abandon()
            throw failure
        }
    }

    override fun close() {
        current?.abandon()
        current = null
    }

    private fun address(): String =
        "ws://127.0.0.1:$port${DevToolsProtocol.BrowserPath}?${DevToolsProtocol.BrowserTabParameter}=${BrowserTab.id}"
}

/**
 * Stays completely silent in production browser bundles (zero background loopback connections)
 * until explicitly woken via [wake] (e.g., signed Studio host handshake or signed URL wake).
 */
internal class DormantBrowserTransport : AgentTransport {
    private val wakeAddress = CompletableDeferred<String>()
    private var active: BrowserChannel? = null

    override val description: String = "dormant browser transport (wakes on signed Studio handshake)"

    fun wake(wsUrl: String) {
        if (!wakeAddress.isCompleted && wsUrl.startsWith("ws")) {
            wakeAddress.complete(wsUrl)
        }
    }

    override suspend fun accept(): PeerChannel {
        val url = wakeAddress.await()
        active?.closed?.await()
        active = null
        val channel = BrowserChannel(BrowserSocket(url))
        return try {
            channel.opened.await()
            channel.also { active = it }
        } catch (failure: Throwable) {
            channel.abandon()
            throw failure
        }
    }

    override fun close() {
        wakeAddress.cancel()
        active?.abandon()
        active = null
    }
}

private class BrowserChannel(private val socket: BrowserSocket) : BinaryPeerChannel {
    private val inbox = Channel<WireMessage>(Channel.UNLIMITED)
    val opened = CompletableDeferred<Unit>()
    val closed = CompletableDeferred<Unit>()

    override val incomingWire: Flow<WireMessage> = inbox.receiveAsFlow()
    override val incoming: Flow<String> = incomingWire.mapNotNull { (it as? WireMessage.Text)?.text }
    override val incomingBinary: Flow<DevToolsRffiFrame> = incomingWire.mapNotNull { (it as? WireMessage.Binary)?.frame }

    init {
        socket.binaryType = "arraybuffer"
        socket.onopen = { opened.complete(Unit) }
        socket.onmessage = { event ->
            val data = event.data
            when (data) {
                is String -> inbox.trySend(WireMessage.Text(data))
                is ArrayBuffer -> {
                    val view = Int8Array(data)
                    val bytes = ByteArray(view.length) { idx -> view[idx] }
                    DevToolsRffiFrame.decode(bytes)?.let { inbox.trySend(WireMessage.Binary(it)) }
                }
            }
        }
        socket.onclose = {
            opened.completeExceptionally(IllegalStateException("No workbench answered at ${socket.url}"))
            inbox.close()
            closed.complete(Unit)
        }
    }

    override suspend fun send(message: String) {
        check(socket.readyState == SocketOpen) { "The workbench connection is closed" }
        socket.send(message)
    }

    override suspend fun sendBinary(frame: DevToolsRffiFrame) {
        check(socket.readyState == SocketOpen) { "The workbench connection is closed" }
        val encoded = frame.encode()
        val u8 = Uint8Array(encoded.size)
        val dyn: dynamic = u8
        for (i in encoded.indices) dyn[i] = encoded[i].toInt() and 0xFF
        socket.send(u8)
    }

    override suspend fun close() = abandon()

    fun abandon() {
        if (socket.readyState < SocketClosing) socket.close()
    }
}

@OptIn(ExperimentalUuidApi::class)
private object BrowserTab {
    val id: String by lazy {
        runCatching {
            val storage = js("globalThis.sessionStorage")
            (storage.getItem(StorageKey) as String?) ?: Uuid.random().toString().also { storage.setItem(StorageKey, it) }
        }.getOrElse { Uuid.random().toString() }
    }
}

@JsName("WebSocket")
private external class BrowserSocket(url: String) {
    val url: String
    val readyState: Int
    var binaryType: String
    var onopen: ((dynamic) -> Unit)?
    var onmessage: ((BrowserMessage) -> Unit)?
    var onclose: ((dynamic) -> Unit)?
    fun send(data: String)
    fun send(data: Uint8Array)
    fun close()
}

private external interface BrowserMessage {
    val data: Any?
}

private const val SocketOpen = 1
private const val SocketClosing = 2
private const val RedialMillis = 2_000L
private const val MaxRedialSteps = 15
private const val StorageKey = "reaktor.devtools.tab"
