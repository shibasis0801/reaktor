package dev.shibasis.reaktor.devtools

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeStringUtf8
import dev.shibasis.reaktor.core.framework.Async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * A loopback TCP listener.
 *
 * Bound to 127.0.0.1 without exception. A developer tool that accepts connections from the network
 * is a remote-control surface on a device someone carries around; reaching it from a desktop is
 * the forwarding tool's job — `idb forward`, usbmux, or nothing at all on a simulator, which
 * shares the host's loopback already.
 */
class TcpAgentTransport(private val port: Int) : AgentTransport {
    @Volatile
    private var selector: SelectorManager? = null

    @Volatile
    private var socket: ServerSocket? = null

    override val description: String
        get() = "tcp 127.0.0.1:$port"

    override suspend fun accept(): PeerChannel {
        val currentSelector = selector ?: SelectorManager(Dispatchers.Async).also { selector = it }
        val server = socket ?: aSocket(currentSelector).tcp().bind("127.0.0.1", port) { reuseAddress = true }.also { socket = it }
        return try {
            SocketPeerChannel(server.accept())
        } catch (failure: Throwable) {
            if (socket === server) socket = null
            runCatching { server.close() }
            throw failure
        }
    }

    fun relisten() {
        runCatching { socket?.close() }
        socket = null
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
        runCatching { selector?.close() }
        selector = null
    }
}

/**
 * Dual-mode `RFFI/1` binary + backward-compatible NDJSON framing over a socket.
 *
 * Leading `'R','F'` bytes dispatch into zero-copy 16-byte `RFFI/1` frame decoding; any other
 * leading byte falls through to newline-delimited JSON so legacy peers continue working unchanged.
 */
class SocketPeerChannel(private val socket: Socket, private val selector: SelectorManager? = null) : BinaryPeerChannel {
    private val read: ByteReadChannel = socket.openReadChannel()
    private val write: ByteWriteChannel = socket.openWriteChannel(autoFlush = true)
    private val writeLock = Mutex()

    override val incomingWire: Flow<WireMessage> = flow {
        val header = ByteArray(DevToolsRffi.HEADER_BYTES)
        while (true) {
            val b0 = try {
                read.readByte()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                break
            }
            val u0 = b0.toInt() and 0xFF
            if (u0 == DevToolsRffi.MAGIC_LO) {
                val b1 = try {
                    read.readByte()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    break
                }
                val u1 = b1.toInt() and 0xFF
                if (u1 == DevToolsRffi.MAGIC_HI) {
                    val restHdr = try {
                        read.readByteArray(DevToolsRffi.HEADER_BYTES - 2)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        break
                    }
                    header[0] = b0
                    header[1] = b1
                    restHdr.copyInto(header, 2)
                    val w0 = DevToolsWireLE.getI32(header, 0)
                    if (!DevToolsRffi.isValidWord0(w0)) break
                    val callId = DevToolsWireLE.getI32(header, 4)
                    val opOrStatus = DevToolsWireLE.getI32(header, 8)
                    val len = DevToolsWireLE.getI32(header, 12)
                    if (len < 0 || len > DevToolsRffi.MAX_PAYLOAD_BYTES) break
                    val payload = if (len == 0) {
                        ByteArray(0)
                    } else {
                        try {
                            read.readByteArray(len)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            break
                        }
                    }
                    emit(
                        WireMessage.Binary(
                            DevToolsRffiFrame(
                                kind = DevToolsRffi.kindOf(w0),
                                flags = DevToolsRffi.flagsOf(w0),
                                callId = callId,
                                opIdOrStatus = opOrStatus,
                                payload = payload,
                            ),
                        ),
                    )
                } else if (u1 == '\n'.code) {
                    emit(WireMessage.Text(u0.toChar().toString()))
                } else {
                    val tail = runCatching { read.readUTF8Line() }.getOrNull().orEmpty()
                    val line = "${u0.toChar()}${u1.toChar()}$tail".trimEnd('\r')
                    if (line.isNotBlank()) emit(WireMessage.Text(line))
                }
            } else if (u0 == '\n'.code || u0 == '\r'.code) {
                continue
            } else {
                val tail = runCatching { read.readUTF8Line() }.getOrNull().orEmpty()
                val line = "${u0.toChar()}$tail".trimEnd('\r')
                if (line.isNotBlank()) emit(WireMessage.Text(line))
            }
        }
    }

    override val incoming: Flow<String> = incomingWire.mapNotNull { (it as? WireMessage.Text)?.text }

    override val incomingBinary: Flow<DevToolsRffiFrame> = incomingWire.mapNotNull { (it as? WireMessage.Binary)?.frame }

    override suspend fun send(message: String) = writeLock.withLock {
        write.writeStringUtf8(message)
        write.writeStringUtf8("\n")
    }

    override suspend fun sendBinary(frame: DevToolsRffiFrame) = writeLock.withLock {
        write.writeByteArray(frame.encode())
    }

    override suspend fun close() {
        runCatching { socket.close() }
        selector?.close()
    }
}
