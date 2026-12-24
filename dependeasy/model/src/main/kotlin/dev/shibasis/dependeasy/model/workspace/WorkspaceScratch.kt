package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.model.ExternalFolders
import java.io.File

object WorkspaceScratch {
    fun directory(root: File): File {
        val folders = ExternalFolders(root)
        return folders.locationChoices("scratch-output").firstOrNull()
            ?: folders.location("scratch", "tmp")
    }

    fun existing(root: File, path: String): File {
        val preferred = file(root, path)
        val legacy = ExternalFolders(root).resolve("tmp/$path", "Legacy scratch path")
        require(legacy == root.canonicalFile.resolve("tmp/$path").normalize()) {
            "Legacy scratch path traverses a symbolic link: $path"
        }
        return if (preferred.exists() || !legacy.exists()) preferred else legacy
    }

    fun file(root: File, path: String): File {
        val folders = ExternalFolders(root)
        val relative = File(path)
        require(path.isNotBlank() && !relative.isAbsolute && relative.toPath().none { it.toString() == ".." }) {
            "Scratch path must stay inside its output directory"
        }
        val target = directory(root).resolve(relative)
        return folders.resolve(folders.identity(target, "Scratch path"), "Scratch path").also {
            require(it == target.absoluteFile.normalize()) { "Scratch path traverses a symbolic link: $path" }
        }
    }
}
