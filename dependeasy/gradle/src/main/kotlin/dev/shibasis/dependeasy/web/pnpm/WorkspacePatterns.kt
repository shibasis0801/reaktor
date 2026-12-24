package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.web.PnpmMembership
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

internal fun workspaceManifests(project: Project) = with(project) {
    val root = rootDir.canonicalFile
    val patterns = providers.of(WorkspacePatternsSource::class.java) {
        parameters.definition.set(rootProject.layout.projectDirectory.file("pnpm-workspace.yaml"))
    }.get()
    val (external, local) = patterns.partition { !root.resolve(it.removePrefix("!")).normalize().startsWith(root) }
    val tree = fileTree(root) {
        include("package.json")
        local.forEach { pattern ->
            if (pattern.startsWith("!")) exclude("${pattern.drop(1)}/**") else include("$pattern/package.json")
        }
        exclude("**/node_modules/**")
        exclude(org.gradle.api.specs.Spec<org.gradle.api.file.FileTreeElement> { !it.file.canonicalFile.startsWith(root) })
    }
    val ownership = ExternalFolders(root)
    files(tree, external.map { ownership.resolve("$it/package.json", "Workspace manifest") }.filter(File::isFile))
}

internal abstract class WorkspacePatternsSource : ValueSource<List<String>, WorkspacePatternsSource.Parameters>, org.gradle.api.Describable {
    override fun getDisplayName(): String = "Pnpm workspace membership"
    interface Parameters : ValueSourceParameters {
        val definition: RegularFileProperty
    }
    override fun obtain(): List<String> = workspacePatterns(parameters.definition.get().asFile)
}

internal fun workspacePatterns(definition: File): List<String> {
    val ownership = ExternalFolders(definition.absoluteFile.parentFile)
    return PnpmMembership.patterns(definition).onEach { ownership.workspacePattern(it) }
}
