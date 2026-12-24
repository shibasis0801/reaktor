package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.Rosters
import dev.shibasis.reaktor.conductor.workspace.AgentProfile
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.TaskAccess
import dev.shibasis.reaktor.conductor.workspace.TaskSeat
import dev.shibasis.reaktor.conductor.workspace.TaskSeatResolver
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.plan.PlanIdentity
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.review.ReviewLenses
import dev.shibasis.reaktor.conductor.workspace.runtime
import dev.shibasis.reaktor.conductor.workspace.session
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardText
import dev.shibasis.reaktor.conductor.workspace.team.AgentIdentity
import dev.shibasis.reaktor.conductor.workspace.team.AgentProfileBinding
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class AgentProfileStore(private val directory: Path, private val clock: () -> Long = System::currentTimeMillis) {
    private val builtIns = ReviewLenses.profiles.associateBy { it.id } + Rosters.default.associate { spec -> spec.id.value to AgentProfile(
        spec.id.value, spec.name, spec.runtime, spec.model, spec.effort?.value, spec.instructions,
        if (spec.tools.allowWrites) TaskAccess.Write else TaskAccess.Read, spec.tools, revision = 1, builtIn = true,
    ) }

    private data class Stamp(val key: Any?, val size: Long, val modified: FileTime, val changed: FileTime)
    private data class Cached<T>(val stamp: Stamp, val value: T)
    private class FastEntry<T>(val value: T, val generation: Long, val expiresAtNanos: Long)
    private val bindings = directory.resolve("bindings")
    private val bindingCache = HashMap<Path, Cached<AgentProfileBinding>>()
    private val profileCache = HashMap<Path, Cached<AgentProfile>>()
    private val fastBindings = ConcurrentHashMap<String, FastEntry<AgentProfileBinding>>()
    private val fastProfiles = ConcurrentHashMap<String, FastEntry<AgentProfile>>()

    init {
        privateDirectory(directory)
        if (Files.exists(bindings)) privateDirectory(bindings)
    }

    private fun stamp(file: Path, regular: Boolean): Stamp? = try {
        val attrs = Files.readAttributes(file, "unix:fileKey,size,lastModifiedTime,ctime,isRegularFile")
        if (regular && attrs["isRegularFile"] != true) null else Stamp(
            attrs["fileKey"], attrs["size"] as Long, attrs["lastModifiedTime"] as FileTime, attrs["ctime"] as FileTime,
        )
    } catch (_: NoSuchFileException) {
        null
    }

    private fun <T> readCached(file: Path, before: Stamp, cache: MutableMap<Path, Cached<T>>, read: () -> T): T {
        cache[file]?.takeIf { it.stamp == before }?.let { return it.value }
        cache.remove(file)
        return read().also { if (stamp(file, regular = false) == before) cache[file] = Cached(before, it) }
    }

    @Synchronized fun list(): List<AgentProfile> = Files.list(directory).use { files ->
        files.filter { it.fileName.toString().matches(Regex("[a-z][a-z0-9-]{0,63}\\.json")) }
            .map { read(it.fileName.toString().removeSuffix(".json")) }.toList()
    }.sortedBy { it.id }

    fun read(id: String): AgentProfile {
        require(Id.matches(id)) { "A profile id is 1 to 64 lowercase letters, digits or dashes, starting with a letter" }
        builtIns[id]?.let { return it }
        val gen = globalWriteGeneration.get()
        val nowNanos = System.nanoTime()
        fastProfiles[id]?.takeIf { it.generation == gen && nowNanos < it.expiresAtNanos }?.let { return it.value }
        return synchronized(this) { readFreshLocked(id) }
    }

    private fun readFreshLocked(id: String): AgentProfile {
        require(Id.matches(id)) { "A profile id is 1 to 64 lowercase letters, digits or dashes, starting with a letter" }
        builtIns[id]?.let { return it }
        val genBefore = globalWriteGeneration.get()
        val file = directory.resolve("$id.json")
        val current = stamp(file, regular = true)
        if (current == null) {
            profileCache.remove(file)
            fastProfiles.remove(id)
        }
        requireNotNull(current) { "No agent profile named $id" }
        require(current.size <= 65_536) { "Profile $id exceeds 64 KB" }
        val value = readCached(file, current, profileCache) {
            ConductorJson.decodeFromString(AgentProfile.serializer(), Files.readString(file)).also {
                require(it.id == id) { "Profile file does not match $id" }
            }.let(::normalizeLegacyModel)
        }
        if (globalWriteGeneration.get() == genBefore) {
            if (fastProfiles.size >= MaxFastCacheEntries) fastProfiles.clear()
            fastProfiles[id] = FastEntry(value, genBefore, System.nanoTime() + CacheTtlNanos)
        }
        return value
    }

    @Synchronized fun save(profile: AgentProfile, by: BoardActor, expectedRevision: Long? = null): AgentProfile {
        require(Id.matches(profile.id)) { "A profile id is 1 to 64 lowercase letters, digits or dashes, starting with a letter" }
        require(profile.id !in builtIns) { "Built-in profile ${profile.id} cannot be edited; copy it with a new id" }
        require(by.name.isNotBlank() && by.name.length <= 100) { "Name who saves the profile" }
        by.session?.let { require(BoardRefs.pattern.matches(it)) { "$it is not a session ref" } }
        val current = if (Files.exists(directory.resolve("${profile.id}.json"))) readFreshLocked(profile.id) else null
        require(current == null || expectedRevision != null) { "Name the profile revision you read before saving ${profile.id}" }
        require(expectedRevision == null || expectedRevision == (current?.revision ?: 0)) { "Profile ${profile.id} changed; read its current revision before saving" }
        val normalized = normalizeLegacyModel(profile)
        TaskSeatResolver().resolve(TaskSeat(normalized.runtime, normalized.model, normalized.effort, budget = normalized.budget))
        val next = normalized.copy(
            name = BoardText.title(normalized.name),
            instructions = BoardText.bounded(normalized.instructions, "perspective instructions", 20_000),
            tools = normalized.tools.copy(
                allowWrites = normalized.access == TaskAccess.Write,
                allow = BoardText.lines(normalized.tools.allow, "allowed tools", 100, 1_000),
                deny = BoardText.lines(normalized.tools.deny, "denied tools", 100, 1_000),
                additionalDirectories = BoardText.lines(normalized.tools.additionalDirectories, "additional directories", 100, 1_000),
                mcpConfig = normalized.tools.mcpConfig?.let { BoardText.bounded(it, "MCP config", 1_000) },
            ),
            revision = (current?.revision ?: 0) + 1, by = by, updatedAt = clock(), builtIn = false,
        )
        val text = ConductorJson.encodeToString(AgentProfile.serializer(), next)
        require(text.toByteArray().size <= 65_536) { "A profile is at most 64 KB" }
        val file = directory.resolve("${next.id}.json")
        atomicWrite(file, text)
        profileCache.remove(file)
        fastProfiles.remove(next.id)
        globalWriteGeneration.incrementAndGet()
        return next
    }

    fun identity(actor: BoardActor): AgentIdentity {
        val canonical = PlanIdentity.actor(actor)
        val agent = requireNotNull(canonical.agent) { "A named native agent session is required" }
        bindingFile(agent)
        val gen = globalWriteGeneration.get()
        val nowNanos = System.nanoTime()
        fastBindings[agent]?.takeIf { it.generation == gen && nowNanos < it.expiresAtNanos }?.let { cached ->
            val profile = cached.value.profile?.let(::read) ?: native(canonical)
            return AgentIdentity(PlanIdentity.actor(canonical, profile = profile), profile, cached.value.revision)
        }
        return synchronized(this) { identityFreshLocked(canonical, agent) }
    }

    private fun identityFreshLocked(canonical: BoardActor, agent: String): AgentIdentity {
        val genBefore = globalWriteGeneration.get()
        val file = bindingFile(agent)
        val current = stamp(file, regular = false)
        val binding = if (current != null) {
            require(current.size <= 16_384) { "Agent binding exceeds 16 KB" }
            readCached(file, current, bindingCache) {
                ConductorJson.decodeFromString(AgentProfileBinding.serializer(), Files.readString(file))
            }.also { require(it.agent == agent) { "Agent binding does not match its key" } }
        } else AgentProfileBinding(agent, by = canonical, updatedAt = clock()).also { saveBinding(it) }
        val genAfter = globalWriteGeneration.get()
        if (current == null || genAfter == genBefore) {
            if (fastBindings.size >= MaxFastCacheEntries) fastBindings.clear()
            fastBindings[agent] = FastEntry(binding, genAfter, System.nanoTime() + CacheTtlNanos)
        }
        val profile = binding.profile?.let(::readFreshLocked) ?: native(canonical)
        return AgentIdentity(PlanIdentity.actor(canonical, profile = profile), profile, binding.revision)
    }

    @Synchronized fun bind(actor: BoardActor, profile: String, by: BoardActor, expectedRevision: Long): AgentIdentity {
        val canonical = PlanIdentity.actor(actor)
        val agent = requireNotNull(canonical.agent) { "A named native agent session is required" }
        val current = identityFreshLocked(canonical, agent)
        val writer = PlanIdentity.actor(by)
        require(by.kind == BoardActorKind.Person || writer.agent == current.actor.agent) { "An agent may bind only its own identity" }
        require(expectedRevision == current.bindingRevision) { "Agent binding changed; read its current revision" }
        val chosen = readFreshLocked(profile)
        require(chosen.runtime == native(current.actor).runtime) { "The profile must use the native agent's runtime" }
        saveBinding(AgentProfileBinding(requireNotNull(current.actor.agent), chosen.id, current.bindingRevision + 1, writer, clock()))
        val refreshed = PlanIdentity.actor(actor.copy(profile = null, profileRevision = null))
        return identityFreshLocked(refreshed, requireNotNull(refreshed.agent))
    }

    private fun native(actor: BoardActor): AgentProfile = when (actor.session?.substringBefore(':')) {
        "codex" -> AgentProfile("native-codex", "Codex", dev.shibasis.reaktor.conductor.RuntimeKind.Codex, builtIn = true)
        "claude" -> AgentProfile("native-claude", "Claude", dev.shibasis.reaktor.conductor.RuntimeKind.ClaudeCode, builtIn = true)
        "agy" -> AgentProfile("native-agy", "Gemini", dev.shibasis.reaktor.conductor.RuntimeKind.Gemini, builtIn = true)
        else -> error("A native session is required; managed runs use their resolved profile")
    }

    private fun bindingFile(agent: String): Path {
        require(BoardRefs.pattern.matches(agent.removePrefix("agent:"))) { "Invalid native agent key" }
        return bindings.resolve("${agent.removePrefix("agent:").replace(':', '-')}.json")
    }

    private fun saveBinding(binding: AgentProfileBinding) {
        if (!Files.isDirectory(bindings)) privateDirectory(bindings)
        val file = bindingFile(binding.agent)
        atomicWrite(file, ConductorJson.encodeToString(AgentProfileBinding.serializer(), binding))
        bindingCache.remove(file)
        fastBindings.remove(binding.agent)
        globalWriteGeneration.incrementAndGet()
    }

    companion object {
        private val Id = Regex("[a-z][a-z0-9-]{0,63}")
        private val LegacyOpusName = Regex("(?i)\\bopus\\s+5\\.5\\b")
        private val globalWriteGeneration = AtomicLong(1L)
        private const val CacheTtlNanos = 5_000_000_000L
        private const val MaxFastCacheEntries = 512

        internal fun normalizeLegacyModel(profile: AgentProfile): AgentProfile {
            val nextModel = if (profile.model.equals("claude-opus-5-5", ignoreCase = true)) "claude-opus-5-6" else profile.model
            val nextName = LegacyOpusName.replace(profile.name, "Opus 5.6")
            return if (nextModel == profile.model && nextName == profile.name) profile else profile.copy(model = nextModel, name = nextName)
        }
    }
}
