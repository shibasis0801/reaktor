package dev.shibasis.reaktor.tooling.device

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class IdbRelay(
    private val companion: String,
    private val udid: String,
    val remotePort: Int,
    requestedPort: Int,
) : AutoCloseable {
    private val server = ServerSocket(requestedPort, 8, InetAddress.getLoopbackAddress())
    private val links = ConcurrentHashMap.newKeySet<Pair<Socket, Process>>()
    val localPort: Int = server.localPort
    val open: Boolean get() = !server.isClosed

    init {
        thread(isDaemon = true, name = "idb-forward-$localPort") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                open(socket)
            }
        }
    }

    private fun open(socket: Socket) {
        val process = runCatching {
            ProcessBuilder(companion, "--forward", "$udid:$remotePort")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }.getOrElse {
            socket.close()
            return
        }
        val link = socket to process
        links += link
        val end = {
            if (links.remove(link)) {
                runCatching { socket.close() }
                process.destroy()
            }
        }
        val (incoming, outgoing) = runCatching { socket.getInputStream() to socket.getOutputStream() }.getOrElse {
            end()
            return
        }
        thread(isDaemon = true) { pump(incoming, process.outputStream); end() }
        thread(isDaemon = true) { pump(process.inputStream, outgoing); end() }
    }

    private fun pump(from: InputStream, to: OutputStream) = runCatching {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = from.read(buffer)
            if (read < 0) break
            to.write(buffer, 0, read)
            to.flush()
        }
    }

    override fun close() {
        runCatching { server.close() }
        links.toList().forEach { (socket, process) ->
            runCatching { socket.close() }
            process.destroy()
        }
        links.clear()
    }
}

internal class IdbRelays(private val relay: (remotePort: Int, localPort: Int) -> IdbRelay) : AutoCloseable {
    private val relays = mutableMapOf<Int, IdbRelay>()

    @Synchronized fun forward(remotePort: Int, localPort: Int): Int {
        relays.values.firstOrNull { localPort == 0 && it.remotePort == remotePort && it.open }?.let { return it.localPort }
        val created = relay(remotePort, localPort)
        relays.put(created.localPort, created)?.close()
        return created.localPort
    }

    @Synchronized fun remove(localPort: Int) { relays.remove(localPort)?.close() }

    @Synchronized override fun close() {
        relays.values.forEach(IdbRelay::close)
        relays.clear()
    }
}
