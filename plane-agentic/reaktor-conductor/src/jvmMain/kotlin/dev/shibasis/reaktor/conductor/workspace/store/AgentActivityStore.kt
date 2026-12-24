package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.execution.TaskSummaries
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/** Immutable, individually atomic records make cursors survive a torn write or owner restart. */
class AgentActivityStore(private val directory: Path) {
    private val runLocks = Array(RunLockStripes) { Any() }
    private val mapLock = Any()
    private val cursors = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MaxCachedRuns
    }
    private data class PlanCursor(var sequence: Long = 0, var attempt: Int = 0, var record: AgentActivityRecord? = null)
    private val plans = object : LinkedHashMap<String, PlanCursor>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlanCursor>?): Boolean =
            size > MaxCachedRuns
    }
    init { privateDirectory(directory) }

    private fun runLock(runId: String): Any = runLocks[(runId.hashCode() and Int.MAX_VALUE) % RunLockStripes]

    fun append(runId: String, agent: String, attempt: Int, item: AgentActivityItem): AgentActivityRecord {
        val folder = folder(runId)
        return synchronized(runLock(runId)) {
            val cached = synchronized(mapLock) { cursors[runId] }
            if (cached == null) privateDirectory(folder)
            val sequence = (cached ?: lastSequence(folder)) + 1
            val bounded = item.copy(input = item.input?.take(6000), output = item.output?.take(16000),
                title = item.title.take(300), subjectRefs = item.subjectRefs.take(100),
                nativeAgents = item.nativeAgents.take(50).map { it.copy(id = it.id.take(200), parentId = it.parentId?.take(200), name = it.name?.take(200), output = it.output?.take(6000)) },
                detailTruncated = item.detailTruncated || (item.input?.length ?: 0) > 6000 || (item.output?.length ?: 0) > 16000)
            val record = AgentActivityRecord(sequence, runId, agent, attempt, System.currentTimeMillis(), bounded)
            val payload = ConductorJson.encodeToString(AgentActivityRecord.serializer(), record)
            val target = folder.resolve("%012d.json".format(sequence))
            try {
                atomicWriteFast(folder, target, payload)
            } catch (_: NoSuchFileException) {
                privateDirectory(folder)
                atomicWriteFast(folder, target, payload)
            }
            synchronized(mapLock) { cursors[runId] = sequence }
            record
        }
    }

    fun page(runId: String, after: Long = 0, limit: Int = 50, tail: Boolean = false): AgentActivityPage {
        require(after >= 0 && limit in 1..100)
        val folder = folder(runId)
        return synchronized(runLock(runId)) {
            val last = synchronized(mapLock) { cursors[runId] } ?: lastSequence(folder).also { seq ->
                if (seq > 0) synchronized(mapLock) { cursors[runId] = seq }
            }
            val records = mutableListOf<AgentActivityRecord>()
            var bytes = 0L
            val start = if (tail) maxOf(after, last - limit) else after
            val endSequence = minOf(last, start + limit)
            var archiveZip: java.util.zip.ZipFile? = null
            try {
                for (sequence in (start + 1)..endSequence) {
                    val fileName = "%012d.json".format(sequence)
                    val path = folder.resolve(fileName)
                    val rawBytes = if (Files.exists(path)) {
                        Files.readAllBytes(path)
                    } else {
                        val zip = archiveZip ?: java.util.zip.ZipFile(folder.resolve("archive.zip").toFile()).also { archiveZip = it }
                        zip.getInputStream(requireNotNull(zip.getEntry(fileName))).use { it.readAllBytes() }
                    }
                    bytes += rawBytes.size
                    if (bytes > 500000 && records.isNotEmpty()) break
                    records += ConductorJson.decodeFromString(AgentActivityRecord.serializer(), rawBytes.toString(Charsets.UTF_8))
                }
            } finally {
                archiveZip?.close()
            }
            val next = records.lastOrNull()?.sequence ?: start
            AgentActivityPage(records, next, next < last)
        }
    }

    fun plan(runId: String): AgentActivityRecord? {
        folder(runId)
        return synchronized(runLock(runId)) {
            val cursor = synchronized(mapLock) { plans.getOrPut(runId) { PlanCursor() } }
            do {
                val page = page(runId, cursor.sequence, 100)
                page.records.forEach { record ->
                    if (record.attempt > cursor.attempt) {
                        cursor.attempt = record.attempt
                        cursor.record = null
                    }
                    if (record.attempt == cursor.attempt) {
                        val previous = cursor.record?.takeIf { it.item.id == record.item.id && it.agent == record.agent }
                        val merged = record.copy(item = record.item.copy(input = record.item.input ?: previous?.item?.input))
                        if (TaskSummaries.plan(merged.item).isNotEmpty()) cursor.record = merged
                        else if (previous != null && (merged.item.status == ActivityStatus.Failed || merged.item.status == ActivityStatus.Interrupted)) cursor.record = null
                    }
                }
                cursor.sequence = page.nextCursor
            } while (page.hasMore)
            cursor.record
        }
    }

    /** Terminal runs only, enforced by the owner. Detail remains readable through the same cursors. */
    fun archive(runId: String): Long {
        val folder = folder(runId)
        return synchronized(runLock(runId)) {
            if (!Files.exists(folder)) return@synchronized 0L
            val files = Files.list(folder).use { paths -> paths.filter { SequenceFilePattern.matches(it.fileName.toString()) }.sorted().toList() }
            if (files.isEmpty()) return@synchronized 0L
            val archive = folder.resolve("archive.zip")
            val temporary = Files.createTempFile(folder, ".archive-", ".zip")
            try {
                val last = lastSequence(folder)
                java.util.zip.ZipOutputStream(Files.newOutputStream(temporary)).use { zip ->
                    val replacements = files.map { it.fileName.toString() }.toSet()
                    if (Files.exists(archive)) java.util.zip.ZipFile(archive.toFile()).use { old -> old.entries().asSequence().filter { it.name !in replacements }.forEach { entry ->
                        zip.putNextEntry(java.util.zip.ZipEntry(entry.name)); old.getInputStream(entry).use { it.copyTo(zip) }; zip.closeEntry()
                    } }
                    files.forEach { file -> zip.putNextEntry(java.util.zip.ZipEntry(file.fileName.toString())); Files.copy(file, zip); zip.closeEntry() }
                }
                java.nio.channels.FileChannel.open(temporary, java.nio.file.StandardOpenOption.WRITE).use { it.force(true) }
                java.util.zip.ZipFile(temporary.toFile()).use { verified -> files.forEach { file ->
                    val saved = verified.getInputStream(verified.getEntry(file.fileName.toString())).use { it.readBytes() }
                    check(saved.contentEquals(Files.readAllBytes(file)))
                } }
                val before = files.sumOf { Files.size(it) } + if (Files.exists(archive)) Files.size(archive) else 0
                Files.move(temporary, archive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                atomicWrite(folder.resolve("last-sequence"), last.toString())
                files.forEach(Files::delete)
                before - Files.size(archive)
            } finally { Files.deleteIfExists(temporary) }
        }
    }

    private fun atomicWriteFast(folder: Path, target: Path, content: String) {
        val temporary = Files.createTempFile(folder, ".activity-", ".tmp", PrivateFile)
        try {
            Files.writeString(temporary, content)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun unresolved(runId: String, attempt: Int): List<AgentActivityRecord> {
        val active = mutableMapOf<String, AgentActivityRecord>()
        var cursor = 0L
        do {
            val page = page(runId, cursor, 100)
            page.records.forEach {
                if (it.attempt == attempt && it.item.kind == ActivityKind.Tool) {
                    val key = "${it.agent}:${it.item.id}"
                    when (it.item.status) {
                        ActivityStatus.Started -> active[key] = it
                        ActivityStatus.Completed, ActivityStatus.Failed, ActivityStatus.Interrupted -> active.remove(key)
                        else -> Unit
                    }
                }
            }
            cursor = page.nextCursor
        } while (page.hasMore)
        return active.values.toList()
    }

    private fun folder(runId: String): Path {
        require(RunIdPattern.matches(runId))
        return directory.resolve(runId)
    }
    private fun lastSequence(folder: Path): Long = if (!Files.exists(folder)) 0 else Files.list(folder).use { files ->
        maxOf(files.map { it.fileName.toString().removeSuffix(".json").toLongOrNull() ?: 0L }.max(Long::compareTo).orElse(0L),
            folder.resolve("last-sequence").takeIf(Files::exists)?.let { Files.readString(it).toLong() } ?: 0L)
    }

    private companion object {
        const val RunLockStripes = 64
        const val MaxCachedRuns = 512
        val RunIdPattern = Regex("[a-f0-9]{64}")
        val SequenceFilePattern = Regex("[0-9]{12}\\.json")
        val PrivateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    }
}
