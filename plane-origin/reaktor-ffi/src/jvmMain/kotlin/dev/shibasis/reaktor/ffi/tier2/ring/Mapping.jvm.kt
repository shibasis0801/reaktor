package dev.shibasis.reaktor.ffi.tier2.ring

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.UUID

internal val word = ValueLayout.JAVA_INT.withOrder(ByteOrder.LITTLE_ENDIAN)
internal val wide = ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN)
internal val atomicInt = word.varHandle()
internal val atomicLong = wide.varHandle()
internal const val REQUEST_CONTROL = 256L
internal const val RESPONSE_CONTROL = 512L
internal const val CLIENT_OWNER = 64L
internal const val SERVER_OWNER = 128L

/** Frozen v2 geometry. All address calculations use this snapshot, never offsets reloaded from the peer. */
internal class Geometry(val entries: Int, val half: Int) {
    val mask = entries - 1
    val requests = 768L
    val answers = requests + entries * 32L
    val input = answers + entries * 32L
    val output = input + half
    val size = output + half

    init {
        require(entries in 16..65536 && entries.countOneBits() == 1)
        require(half in 32768..33554432 && half and 127 == 0)
    }

    fun words() = intArrayOf(
        0x32485352, 2, entries, mask, requests.toInt(), answers.toInt(),
        input.toInt(), output.toInt(), half, size.toInt(),
    )
}

/** A private named file is supported for existing peers. Anonymous channels never expose an attachable path. */
internal class Mapping private constructor(
    val path: Path,
    private val channel: FileChannel?,
    private val arena: Arena,
    val segment: MemorySegment,
    val creator: Boolean,
    private val fileKey: Any?,
) {
    val geometry = Geometry(segment.get(word, 8L), segment.get(word, 32L))
    private val nonce = segment.asSlice(48L, 16L).toArray(ValueLayout.JAVA_BYTE)
    val identity: ByteArray get() = nonce.copyOf()
    private val owner = (ProcessHandle.current().pid() shl 32) or random.nextInt().toUInt().toLong()

    init {
        require(geometry.size == segment.byteSize() && nonce.any { it != 0.toByte() })
        require(geometry.words().withIndex().all { (index, value) -> segment.get(word, index * 4L) == value })
    }

    fun claim(role: Long): Boolean {
        if (atomicInt.getAcquire(segment, 40L) as Int != 1 || segment.get(word, 4L) != 2) return false
        if (segment.get(word, 0L) != 0x32485352) return false
        if (segment.asSlice(48L, 16L).mismatch(MemorySegment.ofArray(nonce)) != -1L) return false
        val holder = atomicLong.getAcquire(segment, role) as Long
        if (holder == owner) return true
        val pid = holder ushr 32
        if (holder != 0L && (pid == 0L || ProcessHandle.of(pid).map { it.isAlive }.orElse(false))) return false
        return atomicLong.compareAndSet(segment, role, holder, owner)
    }

    fun duplicate(expected: ByteArray): Mapping {
        check(creator && fileKey == null && channel != null)
        return open(path, channel, null, null, expected, ownChannel = false)
    }

    fun close(unlink: Boolean) {
        if (!arena.scope().isAlive) return
        atomicLong.compareAndSet(segment, CLIENT_OWNER, owner, 0L)
        atomicLong.compareAndSet(segment, SERVER_OWNER, owner, 0L)
        arena.close()
        channel?.close()
        if (creator && unlink && fileKey != null && runCatching { privateFile(path) }.getOrNull() == fileKey) {
            Files.deleteIfExists(path)
        }
    }

    companion object {
        private val random = SecureRandom()
        private val permissions = PosixFilePermissions.fromString("rw-------")

        fun borrowed(address: MemorySegment, size: Long): Mapping {
            require(size in 768L..71303936L && address != MemorySegment.NULL)
            val arena = Arena.ofShared()
            try {
                val memory = address.reinterpret(size, arena, null)
                require(atomicInt.getAcquire(memory, 40L) as Int == 1)
                return Mapping(Path.of(""), null, arena, memory, false, null)
            } catch (failure: Throwable) {
                arena.close()
                throw failure
            }
        }

        fun resolve(name: String): Path {
            require(name.isNotBlank() && '\u0000' !in name)
            if (name.indexOf('/', 1) != -1) return Path.of(name)
            return Path.of("/tmp/rffi_shm_${name.removePrefix("/")}.bin")
        }

        private fun privateFile(path: Path): Any {
            val attrs = Files.readAttributes(path, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            require(attrs.isRegularFile && attrs.owner().name == System.getProperty("user.name"))
            require(attrs.permissions() == permissions)
            val links = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number
            require(links.toLong() == 1L)
            return checkNotNull(attrs.fileKey())
        }

        fun create(name: String?, entries: Int, bytes: Int): Mapping {
            require(bytes in 65536..67108864)
            val layout = Geometry(entries, (bytes / 2 + 127) and 127.inv())
            val path = resolve(name ?: UUID.randomUUID().toString())
            val options = mutableSetOf(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE,
            )
            if (name == null) options.add(StandardOpenOption.DELETE_ON_CLOSE)
            val fc = FileChannel.open(path, options, PosixFilePermissions.asFileAttribute(permissions))
            val key = if (name == null) null else try {
                privateFile(path)
            } catch (failure: Throwable) {
                fc.close()
                throw failure
            }
            return open(path, fc, key, layout, null)
        }

        fun attach(name: String, expected: ByteArray?): Mapping {
            val path = resolve(name)
            val key = privateFile(path)
            val fc = FileChannel.open(
                path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
            )
            return open(path, fc, key, null, expected)
        }

        private fun open(
            path: Path,
            fc: FileChannel,
            key: Any?,
            layout: Geometry?,
            expected: ByteArray?,
            ownChannel: Boolean = true,
        ): Mapping {
            val arena = Arena.ofShared()
            try {
                if (key != null) require(privateFile(path) == key)
                val size = layout?.size ?: fc.size()
                require(size in 768L..71303936L)
                val memory = fc.map(FileChannel.MapMode.READ_WRITE, 0L, size, arena)
                if (layout != null) initialize(memory, layout)
                require(atomicInt.getAcquire(memory, 40L) as Int == 1)
                val mapped = Mapping(path, fc.takeIf { ownChannel }, arena, memory, layout != null, key)
                require(expected == null || expected.contentEquals(mapped.nonce)) { "SHM mapping identity mismatch" }
                return mapped
            } catch (failure: Throwable) {
                arena.close()
                if (ownChannel) fc.close()
                if (layout != null && key != null && runCatching { privateFile(path) }.getOrNull() == key) {
                    Files.deleteIfExists(path)
                }
                throw failure
            }
        }

        private fun initialize(memory: MemorySegment, layout: Geometry) {
            memory.asSlice(0L, layout.input).fill(0)
            layout.words().forEachIndexed { index, value -> memory.set(word, index * 4L, value) }
            memory.asSlice(48L, 16L).copyFrom(MemorySegment.ofArray(ByteArray(16).also(random::nextBytes)))
            atomicInt.setRelease(memory, 44L, 1)
            atomicInt.setRelease(memory, 40L, 1)
        }
    }
}
