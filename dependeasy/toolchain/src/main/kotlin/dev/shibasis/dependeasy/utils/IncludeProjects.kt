package dev.shibasis.dependeasy.utils

import dev.shibasis.dependeasy.model.ExternalFolders
import org.gradle.api.initialization.Settings
import java.io.File

fun Settings.includeWithPath(name: String, path: String? = null) {
    val newName = ":$name"
    include(newName)
    if (path != null) {
        val root = settingsDir.canonicalFile
        val directory = File(path).let { if (it.isAbsolute) it else root.resolve(it) }
        if (!directory.normalize().startsWith(root) || !directory.canonicalFile.startsWith(root)) {
            project(newName).projectDir = ExternalFolders(root).resolve(path, "Declared Gradle project")
        } else project(newName).projectDir = directory
    }
}
