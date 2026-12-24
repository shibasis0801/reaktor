package dev.shibasis.reaktor.io.process

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What of the parent's environment a child is allowed to read. */
sealed interface EnvPolicy {
    /** Everything the parent has. Only for a child trusted with the parent's secrets. */
    data object Inherit : EnvPolicy

    /** Nothing at all. */
    data object Empty : EnvPolicy

    /** Only [names], so a token in the parent's environment cannot leak into an unrelated child. */
    data class Allowlist(val names: Set<String>) : EnvPolicy

    companion object {
        /** Enough for a child to find its interpreter and write temporary files, and no more. */
        val Minimal: Allowlist = Allowlist(setOf("PATH", "HOME", "LANG", "LC_ALL", "TMPDIR"))
    }
}

/** Which pipe a line of child output arrived on. */
enum class ChildStream { Out, Err }

/** One line of child output, tagged with the pipe it came from. */
data class ChildLine(val stream: ChildStream, val text: String)

/** How a child ended. [signalled] when this process had to stop it rather than it exiting. */
data class ChildExit(val code: Int, val signalled: Boolean) {
    val succeeded: Boolean get() = !signalled && code == 0
}

/** Declarative description of a child to run. */
data class ChildSpec(
    val command: List<String>,
    val workingDirectory: Path? = null,
    val env: EnvPolicy = EnvPolicy.Minimal,
    val overrides: Map<String, String> = emptyMap(),
    val grace: Duration = 2.seconds,
    val maxBufferedLines: Int = DEFAULT_MAX_BUFFERED_LINES,
) {
    init {
        require(command.isNotEmpty()) { "A child needs a command to run" }
        require(!grace.isNegative()) { "A termination grace cannot be negative, got $grace" }
        require(maxBufferedLines > 0) {
            "maxBufferedLines must be positive, got $maxBufferedLines"
        }
    }

    companion object {
        const val DEFAULT_MAX_BUFFERED_LINES: Int = 4_096
    }
}

/**
 * A child process whose output is streamed with bounded buffering, and whose whole group is torn down.
 *
 * Reading both pipes continuously is what keeps a chatty child from deadlocking on a full pipe
 * buffer, so collect [lines] for any child that writes. Tearing down descendants is what keeps a
 * shell's own children from outliving it: killing the shell alone leaves `sleep 30 &` holding the
 * port or the lock the caller is waiting for.
 *
 * On macOS and Linux a guardian watches both the JVM and the isolated process group. This covers
 * abrupt JVM death and group members left behind when the leader exits normally. The guardian
 * requires system Python 3.8+ and uses only the standard library. Startup fails if it cannot arm
 * the watch. Processes that deliberately leave the group need their own supervision.
 *
 * The reader threads are daemons: a thread parked in a pipe read cannot be interrupted, so it ends
 * when the pipe closes — which [stop] guarantees.
 */
class ChildProcess(private val spec: ChildSpec) : AutoCloseable {
    @Volatile
    private var process: Process? = null

    @Volatile
    private var group: UnixGroup? = null

    val pid: Long get() = group?.pid ?: running().pid()
    val isAlive: Boolean get() = process?.isAlive == true
    val inputStream: InputStream get() = running().inputStream
    val errorStream: InputStream get() = running().errorStream
    val outputStream: OutputStream get() = running().outputStream

    fun toHandle(): ProcessHandle = group?.handle?.orElseThrow() ?: running().toHandle()

    fun waitFor(timeout: Long, unit: TimeUnit): Boolean = running().waitFor(timeout, unit)

    internal fun exitValue(): Int = running().exitValue()

    fun start(): ChildProcess = start(discardOutput = false, discardError = false)

    @Synchronized
    fun start(discardOutput: Boolean, discardError: Boolean): ChildProcess {
        check(process == null) { "This child has already been started" }
        val builder = builder()
        if (discardError) builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        process = if (UnixGroup.supported) {
            UnixGroup.launch(builder, discardOutput).also { group = it }.guardian
        } else {
            if (discardOutput) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            builder.start()
        }
        return this
    }

    /** Both pipes, line by line, in arrival order, bounded to [ChildSpec.maxBufferedLines]. */
    fun lines(): Flow<ChildLine> = flow {
        val child = running()
        val queue = ArrayBlockingQueue<Any>(spec.maxBufferedLines)
        val open = AtomicInteger(2)
        val cancelled = AtomicBoolean(false)
        listOf(
            reader(child.inputStream, ChildStream.Out, queue, open, cancelled),
            reader(child.errorStream, ChildStream.Err, queue, open, cancelled),
        ).forEach { it.start() }
        try {
            while (true) {
                val item = runInterruptible(Dispatchers.IO) { queue.take() }
                if (item === EndOfStream) break
                emit(item as ChildLine)
            }
        } finally {
            cancelled.set(true)
            queue.clear()
        }
    }

    /** Waits for the child to exit on its own; tears down the process tree on coroutine cancellation. */
    suspend fun await(): ChildExit = try {
        runInterruptible(Dispatchers.IO) {
            ChildExit(running().waitFor(), signalled = false)
        }
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { stop() }
        throw cancelled
    }

    /** Waits up to [within], then stops the whole group and reports the outcome as signalled. */
    suspend fun await(within: Duration): ChildExit = try {
        runInterruptible(Dispatchers.IO) {
            val child = running()
            if (child.waitFor(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                ChildExit(child.exitValue(), signalled = false)
            } else {
                stop()
                ChildExit(TIMED_OUT_EXIT_CODE, signalled = true)
            }
        }
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { stop() }
        throw cancelled
    }

    /** `TERM` to the child and every descendant, the grace, then `KILL` to whatever is left of the tree. */
    fun stop() {
        val child = process ?: return
        try {
            group?.stop(spec.grace) ?: terminateTree(child, spec.grace)
        } finally {
            closeStreams(child)
        }
    }

    override fun close() = stop()

    private fun running(): Process = checkNotNull(process) { "This child has not been started" }

    private fun builder(): ProcessBuilder {
        val builder = ProcessBuilder(spec.command)
        spec.workingDirectory?.let { builder.directory(it.toFile()) }
        val environment = builder.environment()
        val inherited = HashMap(environment)
        environment.clear()
        environment.putAll(admitted(inherited))
        environment.putAll(spec.overrides)
        return builder
    }

    private fun admitted(inherited: Map<String, String>): Map<String, String> = when (val policy = spec.env) {
        EnvPolicy.Inherit -> inherited
        EnvPolicy.Empty -> emptyMap()
        is EnvPolicy.Allowlist -> inherited.filterKeys { it in policy.names }
    }

    private fun reader(
        stream: InputStream,
        tag: ChildStream,
        queue: ArrayBlockingQueue<Any>,
        open: AtomicInteger,
        cancelled: AtomicBoolean,
    ): Thread = Thread({
        runCatching {
            stream.bufferedReader().use { source ->
                while (true) {
                    val line = source.readLine() ?: break
                    enqueue(queue, cancelled, ChildLine(tag, line))
                }
            }
        }
        if (open.decrementAndGet() == 0) {
            enqueue(queue, cancelled, EndOfStream)
        }
    }, "reaktor-child-${tag.name.lowercase()}").apply { isDaemon = true }

    companion object {
        /** Install once in the dedicated host JVM before any direct or library-owned launches. */
        fun superviseHost() = UnixGroup.superviseHost()

        private const val TIMED_OUT_EXIT_CODE: Int = -1
        private const val OFFER_POLL_MS: Long = 50L
        private val EndOfStream = Any()

        private fun enqueue(queue: ArrayBlockingQueue<Any>, cancelled: AtomicBoolean, item: Any) {
            while (!cancelled.get()) {
                val offered = try {
                    queue.offer(item, OFFER_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                if (offered) return
            }
        }

        private fun terminateTree(child: Process, grace: Duration) {
            var interrupted = false
            val group = child.group()
            group.forEach { runCatching { it.destroy() } }
            val graceful = try {
                child.awaitExit(group, grace)
            } catch (_: InterruptedException) {
                interrupted = true
                false
            }
            if (!graceful) {
                val survivors = (group + child.group())
                    .filter { it.isAlive }
                    .flatMap { listOf(it) + it.descendants().toList() }
                    .distinct()
                survivors.forEach { runCatching { it.destroyForcibly() } }
                try {
                    child.awaitExit(survivors, grace)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }

        private fun closeStreams(child: Process) {
            runCatching { child.outputStream.close() }
            runCatching { child.inputStream.close() }
            runCatching { child.errorStream.close() }
        }

        private fun Process.group(): List<ProcessHandle> = listOf(toHandle()) + toHandle().descendants().toList()

        /**
         * True when every member of [members] exited within [grace]. The child itself is awaited
         * through its [Process], which also reaps it, so it never lingers as a zombie that reads alive.
         */
        private fun Process.awaitExit(members: List<ProcessHandle>, grace: Duration): Boolean {
            if (members.isEmpty()) return true
            val exits = members.map { member -> if (member.pid() == pid()) onExit() else member.onExit() }
            val all = CompletableFuture.allOf(*exits.toTypedArray())
            return try {
                all.get(grace.inWholeMilliseconds.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                true
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (_: Exception) {
                false
            }
        }
    }
}
