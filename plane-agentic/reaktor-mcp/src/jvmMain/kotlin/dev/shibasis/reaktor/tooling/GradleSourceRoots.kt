package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.BuildModel
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.ExternalFolders
import java.io.File

data class GradleSourceRoots(val roots: List<File>, val unresolved: Boolean)

fun gradleSourceRoots(root: File): GradleSourceRoots {
    val ownership = ExternalFolders(root)
    val external = ownership.externalSourceRoots() + ownership.compositeDirectories()
    val modelRoot = BuildModelReader.workspaceRoot(root)
    val model = readableBuildModel(root)
    val declared = model?.builds.orEmpty().filterNot { it.directory == "." }
        .map { modelRoot.resolve(it.directory).canonicalFile }
    return GradleSourceRoots((declared + external).filterNot { root.canonicalFile.toPath().startsWith(it.toPath()) }.distinct(),
        model == null && listOf("settings.gradle.kts", "settings.gradle").any { modelRoot.resolve(it).isFile })
}

internal fun readableBuildModel(root: File): BuildModel? = BuildModelReader.workspaceRoot(root)
    .takeIf { it.resolve(BuildModelReader.RelativePath).isFile }
    ?.let { runCatching { BuildModelReader.readAllowingStale(it) }.getOrNull() }
