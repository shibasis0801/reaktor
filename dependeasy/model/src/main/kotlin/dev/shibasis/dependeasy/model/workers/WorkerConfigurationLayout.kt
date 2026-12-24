package dev.shibasis.dependeasy.model.workers

import dev.shibasis.dependeasy.model.Wrangler
import java.io.File

object WorkerConfigurationLayout {
    const val GeneratedDirectory = "build/dependeasy/wrangler"

    fun typeConfiguration(path: String): String =
        File(path).let { it.resolveSibling("types-${it.name}").invariantSeparatorsPath }

    fun configuration(directory: File, path: String, record: (File) -> File = { it }): File {
        val root = directory.canonicalFile
        val file = File(path)
        require(path.isNotBlank() && !file.isAbsolute && file.toPath().normalize() == file.toPath() &&
            file.toPath().none { it.toString() == ".." }) { "Wrangler configuration is outside the Worker directory" }
        val name = file.name
        val generated = name.startsWith("wrangler.dependeasy-") && name.endsWith(".json")
        val paths = if (generated && file.parent in setOf(null, GeneratedDirectory)) {
            listOf("$GeneratedDirectory/$name", name)
        } else listOf(path)
        val candidates = paths.map {
            val candidate = root.resolve(it)
            require(candidate.canonicalFile == candidate) { "Wrangler configuration traverses a symbolic link" }
            record(candidate)
        }
        return candidates.firstOrNull(File::isFile) ?: candidates[paths.indexOf(path)]
    }
}
