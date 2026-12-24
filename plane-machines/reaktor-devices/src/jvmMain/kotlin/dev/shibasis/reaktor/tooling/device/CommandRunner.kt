package dev.shibasis.reaktor.tooling.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

internal object CommandRunner {

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
        val succeeded: Boolean get() = exitCode == 0

        fun requireSuccess(what: String): String {
            require(succeeded) { "$what failed (exit $exitCode): ${stderr.trim().ifBlank { stdout.trim() }}" }
            return stdout
        }
    }

    suspend fun run(
        argv: List<String>,
        timeoutSeconds: Long = 60,
        directory: File? = null,
        environment: Map<String, String>? = null,
    ): Result = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(argv).directory(directory).redirectErrorStream(true)
        environment?.let { values -> builder.environment().apply { clear(); putAll(values) } }
        val process = builder.start()
        try {
            val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
            withTimeoutOrNull(timeoutSeconds.seconds) {
                val exited = process.onExit().await()
                Result(exited.exitValue(), output.await(), "")
            } ?: error("${argv.first()} timed out after ${timeoutSeconds}s")
        } finally {
            if (process.isAlive) {
                process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
                withContext(NonCancellable) { process.onExit().await() }
            }
        }
    }

    fun stream(argv: List<String>): Flow<String> = flow {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        try {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { emit(it) } }
        } finally {
            process.destroyForcibly()
        }
    }.flowOn(Dispatchers.IO)

    data class JsonResult(val payload: String, val succeeded: Boolean)

    suspend fun runJson(argv: List<String>, timeoutSeconds: Long = 60): JsonResult {
        val output = File.createTempFile("reaktor-devicectl", ".json")
        return try {
            val result = run(argv + listOf("--json-output", output.absolutePath), timeoutSeconds)
            val text = output.takeIf { it.length() > 0 }?.readText().orEmpty()
            if (!result.succeeded && text.isBlank()) {
                error("${argv.joinToString(" ")} failed: ${result.stderr.trim().ifBlank { result.stdout.trim() }}")
            }
            JsonResult(text, result.succeeded)
        } finally {
            output.delete()
        }
    }

    fun locate(name: String, directories: List<String> = System.getenv("PATH").orEmpty().split(File.pathSeparator)): String? =
        directories.asSequence().filter(String::isNotBlank).map { File(it, name) }
            .firstOrNull { it.isFile && it.canExecute() }?.absolutePath
}
