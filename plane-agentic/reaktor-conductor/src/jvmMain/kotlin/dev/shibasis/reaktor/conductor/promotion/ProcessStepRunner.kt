package dev.shibasis.reaktor.conductor.promotion

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Runs promoted workflow steps as plain child processes in [workspace]. There is no model client here:
 * an [AcceptedWorkflow] driven by this runner makes zero model calls on every run.
 */
class ProcessStepRunner(
    workspace: Path,
    private val timeout: Duration = 30.minutes,
) : (String, String, List<String>) -> StepExecutionReceipt {
    private val workspace: Path = workspace.toRealPath()

    init {
        require(Files.isDirectory(this.workspace)) { "Workflow workspace must be a directory" }
        require(timeout.isPositive()) { "Step timeout must be positive" }
    }

    override fun invoke(stepId: String, command: String, args: List<String>): StepExecutionReceipt {
        val output = Files.createTempFile("reaktor-step-", ".out")
        try {
            val process = ProcessBuilder(listOf(command) + args)
                .directory(workspace.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start()
            process.outputStream.close()
            val finished = process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly().waitFor()
            val exitCode = if (finished) process.exitValue() else TIMEOUT_EXIT
            return StepExecutionReceipt(stepId, command, args, exitCode, "sha256:" + sha256(output))
        } finally {
            Files.deleteIfExists(output)
        }
    }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TIMEOUT_EXIT: Int = 124
        const val BUFFER: Int = 64 * 1024
    }
}
