package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.TaskAccess
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.execution.SystemContext
import dev.shibasis.reaktor.conductor.workspace.execution.SystemContexts
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.review.ModelCatalog
import dev.shibasis.reaktor.conductor.workspace.session
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardText
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

class AgentContextStore(
    private val directory: Path,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class FileStamp(val size: Long, val modified: FileTime, val key: Any?)
    private data class CachedContext(val stamp: FileStamp, val value: SystemContext)

    private val builtIns: Map<String, SystemContext> = SystemContexts.builtIns.associateBy { it.id }
    private val cache = LinkedHashMap<Path, CachedContext>(32, 0.75f, true)

    init {
        privateDirectory(directory)
    }

    private fun stamp(file: Path): FileStamp? = try {
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) null else FileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
    } catch (_: NoSuchFileException) {
        null
    }

    @Synchronized
    fun list(): List<SystemContext> {
        val saved = Files.list(directory).use { files ->
            files.filter { FilePattern.matches(it.fileName.toString()) }
                .map { read(it.fileName.toString().removeSuffix(".json")) }
                .toList()
        }.associateBy { it.id }
        return (builtIns.values.filter { it.id !in saved } + saved.values).sortedWith(compareBy({ it.builtIn }, { it.name.lowercase() }, { it.id }))
    }

    @Synchronized
    fun read(id: String): SystemContext {
        require(Id.matches(id)) { "A context id is 1 to 64 lowercase letters, digits or dashes, starting with a letter" }
        val file = directory.resolve("$id.json")
        val current = stamp(file)
        if (current == null) {
            cache.remove(file)
            return requireNotNull(builtIns[id]) { "No system context named $id" }
        }
        require(current.size <= MaxBytes) { "System context $id exceeds 64 KB" }
        cache[file]?.takeIf { it.stamp == current }?.let { return it.value }
        val decoded = normalizeLegacyVariant(
            ConductorJson.decodeFromString(SystemContext.serializer(), Files.readString(file)).also {
                require(it.id == id) { "Context file does not match $id" }
            },
        )
        cache[file] = CachedContext(current, decoded)
        while (cache.size > MaxCachedContexts) {
            val eldest = cache.entries.iterator()
            eldest.next()
            eldest.remove()
        }
        return decoded
    }

    @Synchronized
    fun save(context: SystemContext, by: BoardActor, expectedRevision: Long? = null): SystemContext {
        require(Id.matches(context.id)) { "A context id is 1 to 64 lowercase letters, digits or dashes, starting with a letter" }
        require(by.name.isNotBlank() && by.name.length <= 100) { "Name who saves the system context" }
        by.session?.let { require(BoardRefs.pattern.matches(it)) { "$it is not a session ref" } }
        val current = if (Files.exists(directory.resolve("${context.id}.json"))) read(context.id) else null
        require(current == null || expectedRevision != null) { "Name the context revision you read before saving ${context.id}" }
        require(expectedRevision == null || expectedRevision == (current?.revision ?: 0)) {
            "System context ${context.id} changed; read its current revision before saving"
        }
        val next = normalizeLegacyVariant(
            context.copy(
                name = BoardText.title(context.name),
                summary = BoardText.bounded(context.summary, "context summary", 500),
                instructions = BoardText.bounded(context.instructions, "system context instructions", 20_000),
                tools = context.tools.copy(
                    allowWrites = context.access == TaskAccess.Write,
                    allow = BoardText.lines(context.tools.allow, "allowed tools", 100, 1_000),
                    deny = BoardText.lines(context.tools.deny, "denied tools", 100, 1_000),
                    additionalDirectories = BoardText.lines(context.tools.additionalDirectories, "additional directories", 100, 1_000),
                    mcpConfig = context.tools.mcpConfig?.let { BoardText.bounded(it, "MCP config", 1_000) },
                ),
                planRefs = BoardText.lines(context.planRefs, "plan refs", 64, 240),
                group = context.group?.let { BoardText.bounded(it, "role group", 60) }?.takeIf(String::isNotEmpty),
                revision = (current?.revision ?: 0) + 1,
                by = by,
                updatedAt = clock(),
                builtIn = false,
            ),
        )
        val encoded = ConductorJson.encodeToString(SystemContext.serializer(), next)
        require(encoded.toByteArray().size <= MaxBytes) { "A system context is at most 64 KB" }
        val target = directory.resolve("${next.id}.json")
        atomicWrite(target, encoded)
        cache.remove(target)
        return next
    }

    @Synchronized
    fun delete(id: String, by: BoardActor, expectedRevision: Long): SystemContext? {
        val current = read(id)
        val file = directory.resolve("$id.json")
        require(Files.isRegularFile(file)) { "$id is a built-in role with no saved changes; there is nothing to delete" }
        require(by.name.isNotBlank() && by.name.length <= 100) { "Name who deletes the system context" }
        require(expectedRevision == current.revision) { "System context $id changed; read its current revision before deleting" }
        val retired = directory.resolve("retired")
        privateDirectory(retired)
        Files.move(file, retired.resolve("$id-${clock()}.json"))
        cache.remove(file)
        return builtIns[id]
    }

    companion object {
        private const val MaxBytes = 65_536L
        private const val MaxCachedContexts = 128
        private val Id = Regex("[a-z][a-z0-9-]{0,63}")
        private val FilePattern = Regex("[a-z][a-z0-9-]{0,63}\\.json")

        internal fun normalizeLegacyVariant(context: SystemContext): SystemContext {
            val current = context.variant ?: return context
            val next = ModelCatalog.canonicalPickKey(current)
            return if (next == current) context else context.copy(variant = next)
        }
    }
}
