package dev.shibasis.dependeasy.settings

import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import org.gradle.api.initialization.ProjectDescriptor
import org.gradle.api.initialization.Settings

internal fun Settings.planeFolders(table: PlaneTable = ReaktorPlanes) = gradle.settingsEvaluated {
    if (rootProject.name != table.build) return@settingsEvaluated
    rootProject.descendants().forEach { project ->
        val placed = table.placedDirectory(settingsDir, project.name) ?: return@forEach
        val parent = project.parent ?: return@forEach
        if (project.projectDir.canonicalFile == parent.projectDir.resolve(project.name).canonicalFile)
            project.projectDir = placed
    }
}

private fun ProjectDescriptor.descendants(): Sequence<ProjectDescriptor> =
    children.asSequence().flatMap { sequenceOf(it) + it.descendants() }
