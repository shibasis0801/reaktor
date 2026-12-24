package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Tier-2 same-machine `AF_UNIX` transport for Desktop and Simulator agents (JDK 16+/25).
 *
 * Enforces owner-only `0700` directory and `0600` socket file permissions so other local accounts
 * on a shared workstation cannot attach, and supports concurrent multi-app / multi-simulator
 * discovery without TCP loopback port collisions.
 */
class UnixDomainAgentTransport(
    val socketPath: Path,
) : AgentTransport {
    @Volatile
    private var server: ServerSocketChannel? = null

    override val description: String
        get() = "unix://${socketPath.toAbsolutePath()}"

    override suspend fun accept(): PeerChannel = withContext(Dispatchers.IO) {
        val listener = server ?: bind().also { server = it }
        UnixDomainPeerChannel(listener.accept())
    }

    private fun bind(): ServerSocketChannel {
        val parent = socketPath.parent
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent)
            runCatching { Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------")) }
        }
        Files.deleteIfExists(socketPath)
        val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        channel.bind(UnixDomainSocketAddress.of(socketPath))
        runCatching { Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------")) }
        return channel
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
        runCatching { Files.deleteIfExists(socketPath) }
    }
}

/** Dials an [UnixDomainAgentTransport] over `AF_UNIX`. */
suspend fun dialUnixDomain(socketPath: Path): PeerChannel = withContext(Dispatchers.IO) {
    val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
    try {
        ch.connect(UnixDomainSocketAddress.of(socketPath))
        UnixDomainPeerChannel(ch)
    } catch (failure: Throwable) {
        runCatching { ch.close() }
        throw failure
    }
}

private class UnixDomainPeerChannel(private val channel: SocketChannel) : BinaryPeerChannel {
    private val input = BufferedInputStream(Channels.newInputStream(channel), 65_536)
    private val writeLock = Mutex()

    override val incomingWire: Flow<WireMessage> = flow {
        val header = ByteArray(DevToolsRffi.HEADER_BYTES)
        val lineBuf = ByteArrayOutputStream(4_096)
        try {
            while (true) {
                val b0 = input.read()
                if (b0 < 0) break
                if (b0 == DevToolsRffi.MAGIC_LO) {
                    val b1 = input.read()
                    if (b1 < 0) break
                    if (b1 == DevToolsRffi.MAGIC_HI) {
                        header[0] = b0.toByte()
                        header[1] = b1.toByte()
                        if (!readExact(input, header, 2, DevToolsRffi.HEADER_BYTES - 2)) break
                        val w0 = DevToolsWireLE.getI32(header, 0)
                        if (!DevToolsRffi.isValidWord0(w0)) break
                        val callId = DevToolsWireLE.getI32(header, 4)
                        val opOrStatus = DevToolsWireLE.getI32(header, 8)
                        val len = DevToolsWireLE.getI32(header, 12)
                        if (len < 0 || len > DevToolsRffi.MAX_PAYLOAD_BYTES) break
                        val payload = if (len == 0) {
                            ByteArray(0)
                        } else {
                            ByteArray(len).also { buf -> if (!readExact(input, buf, 0, len)) return@flow }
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
                        continue
                    }
                    lineBuf.reset()
                    lineBuf.write(b0)
                    if (b1 != '\n'.code) {
                        if (b1 != '\r'.code) lineBuf.write(b1)
                        if (!readRestOfLine(input, lineBuf)) break
                    }
                    val line = lineBuf.toString(StandardCharsets.UTF_8)
                    if (line.isNotBlank()) emit(WireMessage.Text(line))
                } else if (b0 == '\n'.code || b0 == '\r'.code) {
                    continue
                } else {
                    lineBuf.reset()
                    lineBuf.write(b0)
                    if (!readRestOfLine(input, lineBuf) && lineBuf.size() == 0) break
                    val line = lineBuf.toString(StandardCharsets.UTF_8)
                    if (line.isNotBlank()) emit(WireMessage.Text(line))
                }
            }
        } catch (_: java.io.IOException) {
            // Normal socket close / peer disconnect
        }
    }.flowOn(Dispatchers.IO)

    override val incoming: Flow<String> = incomingWire.mapNotNull { (it as? WireMessage.Text)?.text }

    override val incomingBinary: Flow<DevToolsRffiFrame> = incomingWire.mapNotNull { (it as? WireMessage.Binary)?.frame }

    override suspend fun send(message: String) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writeFully((message + "\n").toByteArray(StandardCharsets.UTF_8))
        }
    }

    override suspend fun sendBinary(frame: DevToolsRffiFrame) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            writeFully(frame.encode())
        }
    }

    private fun writeFully(bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    override suspend fun close() {
        runCatching { channel.close() }
    }

    private companion object {
        fun readExact(stream: BufferedInputStream, dst: ByteArray, offset: Int, length: Int): Boolean {
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val n = stream.read(dst, pos, end - pos)
                if (n < 0) return false
                pos += n
            }
            return true
        }

        fun readRestOfLine(stream: BufferedInputStream, out: ByteArrayOutputStream): Boolean {
            while (true) {
                val b = stream.read()
                if (b < 0) return false
                if (b == '\n'.code) return true
                if (b != '\r'.code) out.write(b)
            }
        }
    }
}

/**
 * Multi-app and multi-simulator `AF_UNIX` endpoint registry under `~/.reaktor/devtools/`.
 */
object DevToolsUnixDiscovery {
    data class DiscoveredEndpoint(
        val qualifier: String,
        val applicationId: String,
        val socketPath: Path,
    )

    fun defaultDirectory(): Path =
        Path.of(System.getProperty("user.home") ?: ".", ".reaktor", "devtools")

    fun socketPath(
        applicationId: String,
        qualifier: String = "desktop",
        directory: Path = defaultDirectory(),
    ): Path {
        val safeQual = qualifier.replace(Regex("[^A-Za-z0-9_-]"), "_").replace("--", "_")
        val safeApp = applicationId.replace(Regex("[^A-Za-z0-9._-]"), "_").replace("--", "_")
        return directory.resolve("$safeQual--$safeApp.sock")
    }

    fun simulatorSocketPath(
        udid: String,
        applicationId: String,
        directory: Path = defaultDirectory(),
    ): Path = socketPath(applicationId, qualifier = "sim-$udid", directory = directory)

    fun discoverEndpoints(directory: Path = defaultDirectory()): List<DiscoveredEndpoint> {
        if (!Files.isDirectory(directory)) return emptyList()
        return runCatching {
            Files.list(directory).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".sock") }
                    .map { path ->
                        val stem = path.fileName.toString().removeSuffix(".sock")
                        val sep = stem.indexOf("--")
                        val (qual, app) = if (sep > 0) {
                            stem.substring(0, sep) to stem.substring(sep + 2)
                        } else {
                            val dash = stem.indexOf('-')
                            if (dash > 0) stem.substring(0, dash) to stem.substring(dash + 1)
                            else "local" to stem
                        }
                        DiscoveredEndpoint(qual, app, path)
                    }
                    .toList()
                    .sortedBy { it.socketPath.fileName.toString() }
            }
        }.getOrDefault(emptyList())
    }
}
