package dev.shibasis.reaktor.tooling.idb

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal class CompanionAddress private constructor(
    val endpoint: CompanionEndpoint,
    private val reservation: Path? = null,
) : AutoCloseable {
    private var socketKey: Any? = null

    val arguments: List<String> get() = when (val address = endpoint) {
        is TcpEndpoint -> listOf("--grpc-port", address.port.toString())
        is UdsEndpoint -> listOf("--grpc-domain-sock", address.path.toString())
    }

    fun accepts(): Boolean = when (val address = endpoint) {
        is TcpEndpoint -> probe {
            Socket().use { it.connect(InetSocketAddress(address.host, address.port), 200) }
            true
        }

        is UdsEndpoint -> accepts(address)
    }

    private fun accepts(address: UdsEndpoint): Boolean {
        val path = address.path
        if (Files.notExists(path, NOFOLLOW_LINKS)) return false
        address.requireSocketDirectory()
        val node = path.unixNode()
        require(node.ownedSocket && (socketKey == null || socketKey == node.key)) {
            "Unexpected companion socket: $path"
        }
        Files.setPosixFilePermissions(path, OwnerSocketMode)
        val secured = path.unixNode()
        require(secured.key == node.key && secured.privateSocket) { "Could not secure companion socket: $path" }
        socketKey = node.key
        return probe {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.configureBlocking(false)
                channel.connect(UnixDomainSocketAddress.of(path)) || channel.finishConnect()
            }
        }
    }

    override fun close() {
        val socket = endpoint as? UdsEndpoint ?: return
        socket.requireSocketDirectory()
        try {
            if (Files.exists(socket.path, NOFOLLOW_LINKS)) {
                val node = socket.path.unixNode()
                if (node.ownedSocket && (socketKey == null || socketKey == node.key)) Files.delete(socket.path)
            }
        } finally {
            reservation?.let(Files::deleteIfExists)
        }
    }

    companion object {
        fun tcp(port: Int): CompanionAddress =
            CompanionAddress(TcpEndpoint(if (port == 0) ServerSocket(0).use { it.localPort } else port))

        fun unix(endpoint: UdsEndpoint): CompanionAddress {
            endpoint.requireSocketDirectory()
            val path = endpoint.path
            val reservation = Files.createFile(
                path.resolveSibling(".${path.fileName}.idb-lock"),
                PosixFilePermissions.asFileAttribute(OwnerSocketMode),
            )
            if (!Files.notExists(path, NOFOLLOW_LINKS)) {
                Files.deleteIfExists(reservation)
                throw IllegalArgumentException("Companion socket path already exists: $path")
            }
            return CompanionAddress(endpoint, reservation)
        }

        fun local(directory: Path): CompanionAddress {
            val ownerOnly = PosixFilePermissions.asFileAttribute(OwnerDirectoryMode)
            val root = Files.createDirectories(directory, ownerOnly).toRealPath()
            root.requireTrustedDirectories()
            val privateDirectory = Files.createTempDirectory(root, "idb-", ownerOnly)
            try {
                return CompanionAddress(UdsEndpoint(privateDirectory.resolve("grpc.sock")), privateDirectory)
            } catch (invalid: IllegalArgumentException) {
                runCatching { Files.delete(privateDirectory) }.exceptionOrNull()?.let(invalid::addSuppressed)
                throw invalid
            }
        }
    }
}

internal fun configuredSocketDirectory(value: String?): Path? = value?.takeIf(String::isNotBlank)?.let(Path::of)

private inline fun probe(connect: () -> Boolean): Boolean = try {
    connect()
} catch (_: IOException) {
    false
}
