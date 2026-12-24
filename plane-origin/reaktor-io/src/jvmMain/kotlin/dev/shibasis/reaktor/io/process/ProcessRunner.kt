package dev.shibasis.reaktor.io.process

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Declarative specification for executing a bounded child subprocess. */
data class ProcessSpec(
    val command: List<String>,
    val workingDirectory: Path? = null,
    val environment: Map<String, String> = emptyMap(),
    val timeout: Duration = 60.seconds,
    val maxOutputBytes: Int = 1_048_576,
    val env: EnvPolicy = EnvPolicy.Inherit,
    val grace: Duration = 2.seconds,
) {
    init {
        require(command.isNotEmpty()) { "ProcessSpec.command must not be empty" }
        require(maxOutputBytes > 0) { "ProcessSpec.maxOutputBytes must be positive" }
        require(!timeout.isNegative()) { "ProcessSpec.timeout must be non-negative" }
        require(!grace.isNegative()) { "ProcessSpec.grace must be non-negative" }
    }
}

/** Captured result of a [ProcessRunner.run] execution. */
data class ProcessOutcome(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
) {
    val succeeded: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Bounded subprocess runner that drains stdout and stderr concurrently to prevent pipe deadlocks
 * and tears down the entire process tree on timeout or thread interruption.
 */
object ProcessRunner {
    fun run(spec: ProcessSpec): ProcessOutcome {
        val child = ChildSpec(spec.command, spec.workingDirectory, spec.env, spec.environment, spec.grace)
        return ChildProcess(child).use { process ->
            process.start()
            process.outputStream.close()
            capture(process, spec)
        }
    }

    private fun capture(process: ChildProcess, spec: ProcessSpec): ProcessOutcome {
        val stdoutCapture = BoundedStreamCapture(process.inputStream, spec.maxOutputBytes)
        val stderrCapture = BoundedStreamCapture(process.errorStream, spec.maxOutputBytes)
        val stdoutThread = startDrainThread("reaktor-proc-stdout", stdoutCapture)
        val stderrThread = startDrainThread("reaktor-proc-stderr", stderrCapture)
        return try {
            val finished = process.waitFor(spec.timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            if (!finished) process.stop()
            joinDrain(stdoutThread, stderrThread)
            ProcessOutcome(
                exitCode = if (finished) process.exitValue() else TIMEOUT_EXIT_CODE,
                stdout = stdoutCapture.text(),
                stderr = stderrCapture.text(),
                timedOut = !finished,
                stdoutTruncated = stdoutCapture.truncated,
                stderrTruncated = stderrCapture.truncated,
            )
        } catch (interrupted: InterruptedException) {
            process.stop()
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    private fun startDrainThread(name: String, capture: BoundedStreamCapture): Thread =
        Thread(capture::drain, name).apply {
            isDaemon = true
            start()
        }

    private fun joinDrain(stdoutThread: Thread, stderrThread: Thread) {
        stdoutThread.join(JOIN_GRACE_MS)
        stderrThread.join(JOIN_GRACE_MS)
    }

    private class BoundedStreamCapture(
        private val stream: InputStream,
        private val maxBytes: Int,
    ) {
        private val output = ByteArrayOutputStream()

        @Volatile
        var truncated: Boolean = false
            private set

        fun drain() {
            runCatching {
                stream.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        appendChunk(buffer, read)
                    }
                }
            }
        }

        private fun appendChunk(buffer: ByteArray, read: Int) {
            val remaining = maxBytes - output.size()
            if (remaining <= 0) {
                truncated = true
                return
            }
            val toWrite = minOf(read, remaining)
            output.write(buffer, 0, toWrite)
            if (toWrite < read) truncated = true
        }

        fun text(): String = output.toByteArray().decodeToString()
    }

    private const val BUFFER_SIZE: Int = 8_192
    private const val JOIN_GRACE_MS: Long = 2_000L
    private const val TIMEOUT_EXIT_CODE: Int = -1
}
