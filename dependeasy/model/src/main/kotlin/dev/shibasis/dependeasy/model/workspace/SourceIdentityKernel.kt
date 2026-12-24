package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.model.KernelSpec
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

object SourceIdentityKernel {
    private const val PARALLEL_THRESHOLD = 64
    private const val PARALLEL_BATCH_SIZE = 128
    private const val MAX_PREFETCH_BYTES = 1_048_576L

    fun generate(spec: KernelSpec.SourceIdentity, files: Map<String, Set<File>>, revisions: Map<String, String>, output: File) {
        val entries = spec.sources.flatMap { group ->
            val directory = File(group.directory).canonicalFile
            files.getValue(group.name).filter(File::isFile).map { file ->
                require(file.canonicalFile.toPath().startsWith(directory.toPath())) { "Identity source escapes ${group.name}: $file" }
                "${group.name}/${file.canonicalFile.relativeTo(directory).invariantSeparatorsPath}" to file
            }
        }.sortedBy { it.first }
        val digest = MessageDigest.getInstance("SHA-256")
        if (entries.size < PARALLEL_THRESHOLD) {
            entries.forEach { (path, file) -> hashSequential(digest, path, file) }
        } else {
            val threads = minOf(8, Runtime.getRuntime().availableProcessors()).coerceAtLeast(2)
            val pool = Executors.newFixedThreadPool(threads) { task ->
                Thread(task, "source-identity-read").apply { isDaemon = true }
            }
            try {
                for (batch in entries.chunked(PARALLEL_BATCH_SIZE)) {
                    val prefetched = batch.map { (_, file) ->
                        pool.submit(Callable<ByteArray?> {
                            if (file.length() > MAX_PREFETCH_BYTES) null
                            else try { Files.readAllBytes(file.toPath()) }
                            catch (_: NoSuchFileException) { MISSING_SENTINEL }
                        })
                    }
                    for ((entry, future) in batch.zip(prefetched)) {
                        val bytes = try { future.get() } catch (e: ExecutionException) { throw (e.cause ?: e) }
                        when {
                            bytes === MISSING_SENTINEL -> continue
                            bytes != null -> {
                                digest.update(entry.first.toByteArray(Charsets.UTF_8))
                                digest.update(0.toByte())
                                digest.update(bytes)
                            }
                            else -> hashSequential(digest, entry.first, entry.second)
                        }
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
        val values = revisions.toMutableMap()
        values["sourceDigest"] = digest.digest().joinToString("") { "%02x".format(it) }
        if (spec.recordTime) values["builtAt"] = Instant.now().toString()
        val destination = output.resolve(spec.fileName)
        require(destination.toPath().normalize().startsWith(output.toPath().normalize())) { "Identity output escapes its directory" }
        destination.parentFile.mkdirs()
        destination.writeText(values.toSortedMap().entries.joinToString("\n", postfix = "\n") { (key, value) ->
            "${escape(key)}=${escape(value)}"
        }, Charsets.ISO_8859_1)
    }

    private val MISSING_SENTINEL = ByteArray(0)

    private fun hashSequential(digest: MessageDigest, path: String, file: File) {
        val input = try { Files.newInputStream(file.toPath()) }
        catch (_: NoSuchFileException) { return }
        input.use {
            digest.update(path.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            val buffer = ByteArray(8192)
            var size = input.read(buffer)
            while (size >= 0) { digest.update(buffer, 0, size); size = input.read(buffer) }
        }
    }

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\n", "\\n")
        .replace("\r", "\\r").replace("\t", "\\t").replace(" ", "\\ ").replace("=", "\\=")
        .replace(":", "\\:").replace("#", "\\#").replace("!", "\\!")
}
