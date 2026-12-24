package dev.shibasis.dependeasy.plugins

import dev.shibasis.dependeasy.verification.physicalDevicesOnly
import dev.shibasis.dependeasy.web.pnpm.installKotlinPnpmBridge
import org.gradle.api.Plugin
import org.gradle.api.Project

/** Declarative pipelines for pnpm, SwiftPM and CMake without imposing Kotlin or Android. */
class PipelinePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        if (project.extensions.findByType(DependeasyExtension::class.java) == null) {
            DependeasyExtension.create(project)
        }
        if (project == project.rootProject) {
            configureWorkspaceIde(project)
            dev.shibasis.dependeasy.handles.Reaktor.check(project)
            dev.shibasis.dependeasy.workspace.BuildWorkspace.get(project)
            dev.shibasis.dependeasy.repositories.dependencyRepositories(project) {}
            physicalDevicesOnly(project)
            installKotlinPnpmBridge(project)
        }
    }
}
