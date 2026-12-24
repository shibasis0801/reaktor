package dev.shibasis.dependeasy.plugins

import dev.shibasis.dependeasy.module.jvmConfiguration
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.ApplicationPlugin

class JvmPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.apply(PipelinePlugin::class.java)
        project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        project.pluginManager.apply("org.jetbrains.kotlin.plugin.serialization")
        project.pluginManager.apply("java-library")
        project.jvmConfiguration()
        project.pluginManager.apply(StylePlugin::class.java)
    }
}

class CliPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.apply(JvmPlugin::class.java)
        project.pluginManager.apply(ApplicationPlugin::class.java)
    }
}
