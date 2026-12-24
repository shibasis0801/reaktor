package dev.shibasis.reaktor.work.graph

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files as Disk
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal class ShadowLog(private val directory: Path, name: String, private val what: String, private val clock: () -> Long) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name(what.replace(' ', '-')).factory())
    private val log = directory.resolve(name)
    private val rolled = directory.resolve("${name.substringBeforeLast('.')}.1.${name.substringAfterLast('.')}")

    fun submit(work: () -> Unit) {
        try {
            worker.execute {
                runCatching(work).onFailure { failure ->
                    System.err.println("The $what in $directory failed: $failure")
                    runCatching { append(listOf(buildJsonObject { put("failure", failure.toString().take(2_000)) })) }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    fun <T> write(lines: List<T>, serializer: KSerializer<T>) = append(lines.map { Lines.encodeToJsonElement(serializer, it).jsonObject })

    fun drain() {
        runCatching { worker.submit {}.get(30, TimeUnit.SECONDS) }
    }

    override fun close() {
        worker.shutdown()
        worker.awaitTermination(10, TimeUnit.SECONDS)
    }

    private fun append(lines: List<JsonObject>) {
        if (lines.isEmpty()) return
        val at = clock()
        Disk.createDirectories(directory)
        if (Disk.exists(log) && Disk.size(log) > MaxBytes) Disk.move(log, rolled, StandardCopyOption.REPLACE_EXISTING)
        val text = lines.joinToString("") { line -> JsonObject(mapOf("at" to JsonPrimitive(at)) + line).toString() + "\n" }
        Disk.writeString(log, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private companion object {
        const val MaxBytes = 8L * 1024 * 1024
        val Lines = Json { encodeDefaults = true }
    }
}
