package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.of
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

class AgentHostFront(
    val backends: Map<Int, Int>,
    val forward: (Map<Int, Int>) -> Unit,
    val drain: suspend (Long) -> Boolean,
    val resume: () -> Unit,
    val activate: () -> Unit,
    val stopAccepting: () -> Unit,
    val checkpoint: () -> Unit,
    val prepare: suspend (List<HostedWorkspace>) -> Unit = {},
    val drainForce: (suspend (Long) -> Boolean)? = null,
)

@Serializable
internal data class HostBackends(val process: Long, val ports: Map<Int, Int>)

internal class AgentHostReplacement private constructor(private val directory: Path, val token: String) {
    private val request = directory.resolve("replace-$token.json")
    private val ready = directory.resolve("replace-$token.ready")
    private val cutover = directory.resolve("replace-$token.go")
    private val routing = directory.resolve("replace-$token.routing")
    private val committed = directory.resolve("replace-$token.commit")

    val previous: HostBackends get() = read(request)
    val candidate: HostBackends? get() = ready.takeIf(Files::isRegularFile)?.let(::read)
    val switching: Boolean get() = Files.exists(cutover)
    val routed: Boolean get() = Files.exists(routing)
    val released: Boolean get() = Files.exists(committed)
    val abandoned: Boolean get() = !Files.exists(request)

    fun previousAlive(previous: HostBackends): Boolean {
        if (previous.process <= 0) return false
        val process = ProcessHandle.of(previous.process).orElse(null) ?: return false
        return process.isAlive && process.info().startInstant()
            .map { it <= Files.getLastModifiedTime(request).toInstant() }.orElse(true)
    }

    fun prepare(ports: Map<Int, Int>) {
        check(ports.keys == previous.ports.keys) { "The replacement kernel must cover both generations' loopback doors" }
        atomicWrite(ready, ConductorJson.encodeToString(HostBackends.serializer(), HostBackends(ProcessHandle.current().pid(), ports)))
    }

    fun switch() = atomicWrite(cutover, "switch")

    fun markRouted() = atomicWrite(routing, "routed")

    fun release() = atomicWrite(committed, "released")

    suspend fun <T> decide(action: suspend () -> T): T =
        FileChannel.open(directory.resolve("handoff.lock"), CREATE, WRITE).use { channel ->
            val lock = withTimeout(150_000) {
                var attempt = tryLock(channel)
                while (attempt == null) {
                    delay(100)
                    attempt = tryLock(channel)
                }
                attempt
            }
            lock.use { action() }
        }

    suspend fun abandonUnlessReleased(active: () -> Boolean): Boolean = decide {
        if (active() || released) false
        else {
            Files.deleteIfExists(request)
            true
        }
    }

    private fun tryLock(channel: FileChannel): FileLock? = try {
        channel.tryLock()
    } catch (_: OverlappingFileLockException) {
        null
    }

    fun clear() {
        Files.deleteIfExists(request)
        Files.deleteIfExists(ready)
        Files.deleteIfExists(cutover)
        Files.deleteIfExists(routing)
        Files.deleteIfExists(committed)
    }

    private fun read(path: Path): HostBackends = ConductorJson.decodeFromString(HostBackends.serializer(), Files.readString(path))

    companion object {
        const val Variable = "REAKTOR_KERNEL_REPLACEMENT"

        fun create(directory: Path, old: HostBackends): AgentHostReplacement =
            AgentHostReplacement(directory, UUID.randomUUID().toString()).also {
                atomicWrite(it.request, ConductorJson.encodeToString(HostBackends.serializer(), old))
            }

        fun find(directory: Path, token: String?): AgentHostReplacement? {
            if (token == null || runCatching { UUID.fromString(token).toString() }.getOrNull() != token) return null
            return AgentHostReplacement(directory, token).takeIf { Files.isRegularFile(it.request) }
        }
    }
}
