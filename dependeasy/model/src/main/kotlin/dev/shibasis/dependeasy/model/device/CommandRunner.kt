package dev.shibasis.dependeasy.model.device

import dev.shibasis.dependeasy.model.BuildOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds

object CommandRunner {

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
            withTimeoutOrNull(timeoutSeconds.seconds) {
                coroutineScope {
                    val output = async(Dispatchers.IO) {
                        process.inputStream.bufferedReader().use { it.readText() }
                    }
                    val exited = process.onExit().awaitCancellable()
                    Result(exited.exitValue(), output.await(), "")
                }
            } ?: error("${argv.first()} timed out after ${timeoutSeconds}s")
        } finally {
            if (process.isAlive) {
                process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
                withContext(NonCancellable) { process.onExit().awaitCancellable() }
            }
        }
    }

    fun stream(argv: List<String>): Flow<String> = flow {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { emit(it) }
            }
        } finally {
            process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
        }
    }.flowOn(Dispatchers.IO)

    suspend fun runJson(argv: List<String>, timeoutSeconds: Long = 60): String {
        val output = File.createTempFile("dependeasy-devicectl", ".json")
        return try {
            val result = run(argv + listOf("--json-output", output.absolutePath), timeoutSeconds)
            val text = output.takeIf { it.length() > 0 }?.readText().orEmpty()
            if (!result.succeeded && text.isBlank()) {
                error("${argv.joinToString(" ")} failed: ${result.stderr.trim().ifBlank { result.stdout.trim() }}")
            }
            text
        } finally {
            output.delete()
        }
    }

    fun locate(name: String, directories: List<String> = BuildOption.environmentSnapshot()["PATH"].orEmpty().split(File.pathSeparator)): String? =
        directories.asSequence().filter(String::isNotBlank).map { File(it, name) }
            .firstOrNull { it.isFile && it.canExecute() }?.absolutePath

    private suspend fun <T> CompletableFuture<T>.awaitCancellable(): T = suspendCancellableCoroutine { cont ->
        whenComplete { value, error ->
            if (!cont.isActive) return@whenComplete
            if (error != null) {
                val cause = (error as? CompletionException)?.cause ?: error
                cont.resumeWithException(cause)
            } else {
                cont.resume(value)
            }
        }
    }
}
