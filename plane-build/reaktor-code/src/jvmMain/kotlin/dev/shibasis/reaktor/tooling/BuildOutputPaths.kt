package dev.shibasis.reaktor.tooling

import java.io.File
import java.nio.file.Path

/**
 * Distinguishes Gradle/tool `build/` output directories from Kotlin/Java package directories
 * named `build` underneath a `src/` tree (e.g. `src/main/kotlin/build/reaktor/...` or
 * `src/jvmMain/kotlin/.../panes/build/...`).
 */
object BuildOutputPaths {
    fun hasBuildOutputSegment(segments: Iterable<String>): Boolean {
        for (segment in segments) {
            when (segment) {
                "src" -> return false
                "build" -> return true
            }
        }
        return false
    }

    fun hasBuildOutputSegment(relativeSlashPath: String): Boolean =
        hasBuildOutputSegment(relativeSlashPath.split('/'))

    fun isBuildOutput(relative: Path): Boolean {
        for (part in relative) {
            when (part.toString()) {
                "src" -> return false
                "build" -> return true
            }
        }
        return false
    }

    fun isExcludedRelativePath(segments: Iterable<String>, excluded: Set<String>): Boolean {
        var seenSrc = false
        for (segment in segments) {
            if (segment == "src") {
                seenSrc = true
                continue
            }
            if (segment == "build") {
                if (!seenSrc && "build" in excluded) return true
                continue
            }
            if (segment in excluded) return true
        }
        return false
    }

    fun isExcludedRelativePath(relativeSlashPath: String, excluded: Set<String>): Boolean =
        isExcludedRelativePath(relativeSlashPath.split('/'), excluded)

    fun isExcludedRelativePath(relative: Path, excluded: Set<String>): Boolean {
        var seenSrc = false
        for (part in relative) {
            val segment = part.toString()
            if (segment == "src") {
                seenSrc = true
                continue
            }
            if (segment == "build") {
                if (!seenSrc && "build" in excluded) return true
                continue
            }
            if (segment in excluded) return true
        }
        return false
    }

    fun isExcludedDirectory(root: File, dir: File, excluded: Set<String>): Boolean {
        if (dir == root) return false
        val name = dir.name
        if (name !in excluded) return false
        if (name != "build") return true
        val rel = runCatching { root.toPath().relativize(dir.toPath()) }.getOrNull() ?: return true
        return isBuildOutput(rel)
    }

    fun isExcludedDirectory(root: Path, dir: Path, excluded: Set<String>): Boolean {
        if (dir == root) return false
        val name = dir.fileName?.toString() ?: return false
        if (name !in excluded) return false
        if (name != "build") return true
        val rel = runCatching { root.relativize(dir) }.getOrNull() ?: return true
        return isBuildOutput(rel)
    }
}
