package dev.shibasis.reaktor.tooling.idb

import com.sun.security.auth.module.UnixSystem
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

sealed interface CompanionEndpoint

data class TcpEndpoint(val port: Int, val host: String = "127.0.0.1") : CompanionEndpoint

/** A local companion socket inside a directory accessible only to its owner. */
data class UdsEndpoint(val path: Path) : CompanionEndpoint {
    init {
        require(path.isAbsolute && path.parent != null && path == path.normalize()) {
            "Companion socket needs an absolute, normalized file path: $path"
        }
        require(path.toString().encodeToByteArray().size <= MAX_PATH_BYTES) {
            "Companion socket path exceeds $MAX_PATH_BYTES bytes: $path"
        }
    }

    companion object {
        private const val MAX_PATH_BYTES = 103

        /** Accepts an absolute path or a local `unix:` URI. */
        fun parse(value: String): UdsEndpoint {
            if (value.startsWith('/')) return UdsEndpoint(Path.of(value))
            val uri = URI.create(value)
            val socketPath = uri.path
            require(
                uri.scheme == "unix" && uri.rawAuthority == null && uri.rawQuery == null &&
                    uri.rawFragment == null && socketPath != null && !socketPath.startsWith("//"),
            ) {
                "Companion socket URI needs a local absolute path: $value"
            }
            return UdsEndpoint(Path.of(socketPath))
        }
    }
}

internal val OwnerDirectoryMode = PosixFilePermissions.fromString("rwx------")
internal val OwnerSocketMode = PosixFilePermissions.fromString("rw-------")

internal fun UdsEndpoint.requireSocketDirectory() {
    val directory = path.parent
    directory.requireTrustedDirectories()
    val node = directory.unixNode()
    require(node.privateDirectory) {
        "Companion socket directory must be owned by the current user with mode 0700: $directory"
    }
}

internal fun Path.requireTrustedDirectories() {
    val ancestors = generateSequence(this, Path::getParent).toList().asReversed()
    for (directory in ancestors) {
        val node = directory.unixNode()
        require(node.trustedDirectory) { "Unsafe companion socket directory: $directory" }
    }
}

internal fun UdsEndpoint.requirePrivateSocket() {
    requireSocketDirectory()
    val node = path.unixNode()
    require(node.privateSocket) {
        "Companion endpoint must be a Unix socket owned by the current user with mode 0600: $path"
    }
}

internal fun Path.unixNode(): UnixNode {
    val attributes = Files.readAttributes(this, "unix:mode,uid,fileKey", NOFOLLOW_LINKS)
    return UnixNode(
        (attributes.getValue("uid") as Number).toLong(),
        attributes.getValue("mode") as Int,
        checkNotNull(attributes["fileKey"]),
    )
}

private val CallerUid by lazy { UnixSystem().uid }

internal class UnixNode(private val uid: Long, private val mode: Int, val key: Any) {
    private val ownedByCaller: Boolean get() = uid == CallerUid
    private val isDirectory: Boolean get() = mode and TYPE_MASK == DIRECTORY_TYPE
    val ownedSocket: Boolean get() = ownedByCaller && mode and TYPE_MASK == SOCKET_TYPE
    val privateSocket: Boolean get() = ownedSocket && mode and PERMISSION_MASK == OWNER_READ_WRITE
    val privateDirectory: Boolean get() = ownedByCaller && isDirectory && mode and PERMISSION_MASK == OWNER_ALL
    val trustedDirectory: Boolean get() = isDirectory && (ownedByCaller || uid == 0L) &&
        (mode and SHARED_WRITE == 0 || mode and STICKY != 0)

    private companion object {
        const val TYPE_MASK = 0xf000
        const val DIRECTORY_TYPE = 0x4000
        const val SOCKET_TYPE = 0xc000
        const val PERMISSION_MASK = 0x1ff
        const val OWNER_READ_WRITE = 0x180
        const val OWNER_ALL = 0x1c0
        const val SHARED_WRITE = 0x12
        const val STICKY = 0x200
    }
}
