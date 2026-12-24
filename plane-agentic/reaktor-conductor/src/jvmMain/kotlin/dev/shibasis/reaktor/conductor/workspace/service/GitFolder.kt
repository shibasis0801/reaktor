package dev.shibasis.reaktor.conductor.workspace.service

import java.io.File
import java.util.concurrent.TimeUnit

data class GitFolder(val top: File, val prefix: String, val store: File) {
    val folder: File get() = if (prefix.isEmpty()) top else File(top, prefix)
    val main: File get() = if (prefix.isEmpty()) store.parentFile else File(store.parentFile, prefix)
    val scope: List<String> get() = if (prefix.isEmpty()) emptyList() else listOf("--", ":(top)$prefix")

    fun local(path: String): String? = when {
        prefix.isEmpty() -> path
        path.startsWith("$prefix/") -> path.removePrefix("$prefix/").takeIf(String::isNotEmpty)
        else -> null
    }

    fun shared(path: String): String = if (prefix.isEmpty()) path else "$prefix/$path"

    companion object {
        fun of(folder: File): GitFolder? = runCatching {
            val process = ProcessBuilder("git", "--no-optional-locks", "-C", folder.canonicalPath, "rev-parse", "--path-format=absolute",
                "--show-toplevel", "--git-common-dir", "--show-prefix").redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val lines = process.inputStream.bufferedReader().use { it.readText() }.lines()
                check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0 && lines.size >= 3 && lines[0].isNotEmpty())
                GitFolder(File(lines[0]).canonicalFile, lines[2].trimEnd('/'), File(lines[1]).canonicalFile)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }.getOrNull()
    }
}
