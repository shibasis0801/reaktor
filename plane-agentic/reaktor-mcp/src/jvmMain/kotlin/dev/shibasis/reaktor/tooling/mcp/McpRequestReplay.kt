package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.service.contract.Unavailable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class McpReplayRecord(
    val fingerprint: String,
    val complete: Boolean = false,
    val answer: JsonElement? = null,
    val answerOmitted: Boolean = false,
)

internal class McpReplayFiles(private val directory: Path, private val maxRecords: Int = 2_048) {
    private class FolderLock(val lock: ReentrantLock = ReentrantLock(), var refs: Int = 0)

    private val stateLock = Any()
    private val knownKeys = HashMap<Path, MutableSet<String>>()
    private val folderLocks = HashMap<Path, FolderLock>()

    private inline fun <T> withFolderLock(folder: Path, block: () -> T): T {
        val entry = synchronized(stateLock) {
            folderLocks.getOrPut(folder) { FolderLock() }.also { it.refs++ }
        }
        return try {
            entry.lock.withLock(block)
        } finally {
            synchronized(stateLock) {
                if (--entry.refs == 0 && folderLocks[folder] === entry) {
                    folderLocks.remove(folder)
                }
            }
        }
    }

    private fun scanKeys(folder: Path): MutableSet<String> {
        val found = HashSet<String>()
        if (!Files.isDirectory(folder)) return found
        try {
            Files.newDirectoryStream(folder) { RecordName.matches(it.fileName.toString()) }.use { stream ->
                for (entry in stream) {
                    found.add(entry.fileName.toString())
                }
            }
        } catch (_: NoSuchFileException) {
            // Folder removed concurrently.
        }
        return found
    }

    private fun keySetFor(folder: Path, forceRescan: Boolean = false): MutableSet<String> {
        if (!forceRescan) {
            synchronized(stateLock) {
                knownKeys[folder]?.let { return it }
            }
        }
        val scanned = scanKeys(folder)
        return synchronized(stateLock) {
            if (forceRescan) {
                knownKeys[folder] = scanned
                scanned
            } else {
                knownKeys.getOrPut(folder) { scanned }
            }
        }
    }

    private fun recordKey(folder: Path, key: String) {
        if (!RecordName.matches(key)) return
        synchronized(stateLock) {
            knownKeys[folder]?.add(key)
        }
    }

    private fun removeKey(folder: Path, key: String) {
        synchronized(stateLock) {
            knownKeys[folder]?.remove(key)
        }
    }

    private fun forgetKeys(folder: Path) {
        synchronized(stateLock) {
            knownKeys.remove(folder)
        }
    }

    fun reserve(session: String, key: String, record: McpReplayRecord): McpReplayRecord? {
        val target = path(session, key)
        val folder = target.parent
        return withFolderLock(folder) {
            read(target)?.let {
                recordKey(folder, key)
                return@withFolderLock it
            }
            val keys = keySetFor(folder)
            val atCapacity = synchronized(stateLock) { key !in keys && keys.size >= maxRecords }
            if (atCapacity) {
                val rescanned = keySetFor(folder, forceRescan = true)
                val stillFull = synchronized(stateLock) { key !in rescanned && rescanned.size >= maxRecords }
                if (stillFull) {
                    throw Unavailable("This MCP session's request replay store is full.", retryAfter = 1.seconds)
                }
            }
            staged(target, record, syncParentDir = true) { input ->
                var original: McpReplayRecord?
                do {
                    try {
                        Files.createLink(target, input)
                        recordKey(folder, key)
                        return@staged null
                    } catch (_: FileAlreadyExistsException) {
                        original = read(target)
                    }
                } while (original == null)
                recordKey(folder, key)
                original
            }
        }
    }

    fun read(session: String, key: String): McpReplayRecord? {
        val sessionFolder = folder(session)
        if (!Files.isDirectory(sessionFolder)) return null
        return read(sessionFolder.resolve(key))
    }

    private fun read(path: Path): McpReplayRecord? = try {
        Json.decodeFromString<McpReplayRecord>(Files.readString(path))
    } catch (_: NoSuchFileException) {
        null
    }

    fun write(session: String, key: String, record: McpReplayRecord) {
        val target = path(session, key)
        staged(target, record, syncParentDir = false) { input ->
            Files.move(input, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        recordKey(target.parent, key)
    }

    private fun <T> staged(target: Path, record: McpReplayRecord, syncParentDir: Boolean, publish: (Path) -> T): T {
        Files.createDirectories(target.parent, PrivateDirectory)
        val staged = Files.createTempFile(target.parent, "reply-", ".tmp", PrivateFile)
        try {
            val encoded = Json.encodeToString(McpReplayRecord.serializer(), record).encodeToByteArray()
            val payload = if (encoded.size <= MaxRecordBytes) {
                encoded
            } else {
                Json.encodeToString(McpReplayRecord.serializer(), record.copy(answer = null, answerOmitted = true)).encodeToByteArray()
            }
            FileChannel.open(staged, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(payload)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            val result = publish(staged)
            // Some filesystems cannot open a directory as a channel. The record itself is always forced.
            if (syncParentDir) {
                try {
                    FileChannel.open(target.parent).use { it.force(true) }
                } catch (_: java.io.IOException) {
                    // Directory flushes are best effort on providers that reject directory handles or fsync.
                } catch (_: UnsupportedOperationException) {
                    // The provider supports atomic publication without directory fsync.
                }
            }
            return result
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    fun expire(session: String, beforeMillis: Long) {
        expireAndCount(session, beforeMillis)
    }

    internal fun expireAndCount(session: String, beforeMillis: Long): Int {
        val folder = folder(session)
        if (!Files.isDirectory(folder)) {
            forgetKeys(folder)
            return 0
        }
        var deleted = 0
        try {
            Files.newDirectoryStream(folder) { RecordName.matches(it.fileName.toString()) }.use { records ->
                for (record in records) {
                    try {
                        if (Files.getLastModifiedTime(record).toMillis() < beforeMillis &&
                            runCatching { read(record) }.getOrNull()?.complete == true &&
                            Files.getLastModifiedTime(record).toMillis() < beforeMillis
                        ) {
                            if (Files.deleteIfExists(record)) {
                                removeKey(folder, record.fileName.toString())
                                deleted++
                            }
                        }
                    } catch (_: NoSuchFileException) {
                        removeKey(folder, record.fileName.toString())
                    }
                }
            }
        } catch (_: NoSuchFileException) {
            forgetKeys(folder)
            return deleted
        }
        if (deleteIfEmpty(folder)) forgetKeys(folder)
        return deleted
    }

    internal fun expireAll(beforeMillis: Long): Int {
        if (!Files.isDirectory(directory)) return 0
        var total = 0
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue
                val name = entry.fileName.toString()
                val validUuid = runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
                if (!validUuid) continue
                total += expireAndCount(name, beforeMillis)
            }
        }
        return total
    }

    fun sweepOrphans(retainedSessions: Set<String>) {
        if (!Files.isDirectory(directory)) return
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue
                val name = entry.fileName.toString()
                val validUuid = runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)
                if (!validUuid) continue
                if (name !in retainedSessions) {
                    forget(name)
                } else {
                    if (deleteIfEmpty(entry)) forgetKeys(entry)
                }
            }
        }
    }

    fun forget(session: String) {
        val folder = folder(session)
        forgetKeys(folder)
        if (!Files.isDirectory(folder)) return
        try {
            Files.newDirectoryStream(folder).use { records -> records.forEach { Files.deleteIfExists(it) } }
        } catch (_: NoSuchFileException) {
            return
        }
        Files.deleteIfExists(folder)
    }

    private fun deleteIfEmpty(folder: Path): Boolean {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return false
        val empty = try {
            Files.newDirectoryStream(folder).use { !it.iterator().hasNext() }
        } catch (_: NoSuchFileException) {
            return false
        }
        if (!empty) return false
        return try {
            Files.deleteIfExists(folder)
        } catch (_: DirectoryNotEmptyException) {
            false
        } catch (_: NoSuchFileException) {
            false
        }
    }

    private fun folder(session: String) = directory.resolve(UUID.fromString(session).toString())

    private fun path(session: String, key: String) = folder(session).resolve(key)

    private companion object {
        const val MaxRecordBytes = 2 * 1024 * 1024
        val RecordName = Regex("[0-9a-f]{64}")
        val PrivateDirectory = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val PrivateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    }
}

internal fun replayDigest(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))

internal fun replayFingerprint(message: JsonElement): String = replayDigest(canonical(message).toString())

private fun canonical(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { (_, child) -> canonical(child) })
    is JsonArray -> JsonArray(value.map(::canonical))
    else -> value
}
