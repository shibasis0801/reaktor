package dev.shibasis.reaktor.devtools

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

private object AndroidPlatformInfo : DevToolsPlatformInfo {
    override val name: String = "Android"
    override val osVersion: String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    override val deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}"
    override val frameVitalsFidelity: Fidelity = Fidelity.Stream
    override val memoryVitalsFidelity: Fidelity = Fidelity.Stream

    override fun epochMillis(): Long = System.currentTimeMillis()

    override fun mirrorLog(level: LogLevel, subsystem: String, message: String) {
        val priority = when (level) {
            LogLevel.Verbose -> Log.VERBOSE
            LogLevel.Debug -> Log.DEBUG
            LogLevel.Info -> Log.INFO
            LogLevel.Warn -> Log.WARN
            LogLevel.Error -> Log.ERROR
            LogLevel.Assert -> Log.ASSERT
        }
        Log.println(priority, subsystem, message)
    }
}

actual fun devToolsPlatformInfo(): DevToolsPlatformInfo = AndroidPlatformInfo

/**
 * Android binds an abstract socket rather than a TCP port.
 *
 * `adb forward tcp:<port> localabstract:reaktor-devtools` reaches it, which means the app needs no
 * network permission, cannot collide with a port another app claimed, and is unreachable from the
 * network entirely. It is also the same mechanism the platform's own tooling uses, so it survives
 * doze, background limits and the app being moved between users.
 */
actual fun devToolsTransport(port: Int): AgentTransport =
    LocalSocketTransport(DevToolsProtocol.AndroidSocketName)

actual fun devToolsTransport(applicationId: String): AgentTransport =
    LocalSocketTransport(DevToolsProtocol.androidSocketName(applicationId))

/**
 * Creates an Android abstract-socket transport configured for [mode].
 * In [DevToolsMode.ReleaseSafe], enforces `SO_PEERCRED` so only `adb shell` (UID 2000) or `root`
 * (UID 0) can connect — blocking every third-party app installed on the device.
 */
actual fun devToolsTransport(applicationId: String, mode: DevToolsMode): AgentTransport =
    LocalSocketTransport(
        socketName = DevToolsProtocol.androidSocketName(applicationId),
        requireShellPeer = mode == DevToolsMode.ReleaseSafe,
    )

class LocalSocketTransport(
    private val socketName: String,
    private val requireShellPeer: Boolean = false,
    private val allowedUids: Set<Int> = DefaultAllowedPeerUids,
) : AgentTransport {
    private var server: LocalServerSocket? = null

    override val description: String
        get() = "localabstract:$socketName"

    override suspend fun accept(): PeerChannel = withContext(Dispatchers.IO) {
        val listener = server ?: LocalServerSocket(socketName).also { server = it }
        while (true) {
            val client = listener.accept()
            if (requireShellPeer) {
                val uid = runCatching { client.peerCredentials.uid }.getOrDefault(-1)
                if (uid !in allowedUids) {
                    runCatching { client.close() }
                    continue
                }
            }
            return@withContext LocalSocketPeerChannel(client)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
    }

    companion object {
        /** UID 0 (root) and UID 2000 (adb shell / AID_SHELL). */
        val DefaultAllowedPeerUids: Set<Int> = setOf(0, 2000)
    }
}

private class LocalSocketPeerChannel(private val socket: LocalSocket) : BinaryPeerChannel {
    private val input = BufferedInputStream(socket.inputStream, 65_536)
    private val output = BufferedOutputStream(socket.outputStream, 65_536)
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
                    val line = String(lineBuf.toByteArray(), StandardCharsets.UTF_8)
                    if (line.isNotBlank()) emit(WireMessage.Text(line))
                } else if (b0 == '\n'.code || b0 == '\r'.code) {
                    continue
                } else {
                    lineBuf.reset()
                    lineBuf.write(b0)
                    if (!readRestOfLine(input, lineBuf) && lineBuf.size() == 0) break
                    val line = String(lineBuf.toByteArray(), StandardCharsets.UTF_8)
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
            output.write(message.toByteArray(StandardCharsets.UTF_8))
            output.write('\n'.code)
            output.flush()
        }
    }

    override suspend fun sendBinary(frame: DevToolsRffiFrame) = writeLock.withLock {
        withContext(Dispatchers.IO) {
            output.write(frame.encode())
            output.flush()
        }
    }

    override suspend fun close() {
        runCatching { socket.close() }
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

private val androidDevToolsSha256Local = ThreadLocal.withInitial { java.security.MessageDigest.getInstance("SHA-256") }
private val androidDevToolsZero16 = ByteArray(16)

internal actual fun devToolsBlockDigest128(image: ByteArray): ByteArray {
    val md = androidDevToolsSha256Local.get() ?: java.security.MessageDigest.getInstance("SHA-256")
    md.reset()
    if (image.size >= DevToolsStructBlock.HDR_SIZE) {
        md.update(image, 0, DevToolsStructBlock.HDR_OFF_DIGEST)
        md.update(androidDevToolsZero16, 0, 16)
        if (image.size > DevToolsStructBlock.HDR_SIZE) {
            md.update(image, DevToolsStructBlock.HDR_SIZE, image.size - DevToolsStructBlock.HDR_SIZE)
        }
    } else {
        md.update(image, 0, image.size)
    }
    return md.digest().copyOf(16)
}
