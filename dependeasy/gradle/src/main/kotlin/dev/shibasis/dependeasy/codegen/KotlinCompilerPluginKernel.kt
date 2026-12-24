package dev.shibasis.dependeasy.codegen

import dev.shibasis.dependeasy.common.dependencyNotation
import dev.shibasis.dependeasy.model.ModuleHandle
import org.gradle.api.Project

internal class KotlinCompilerPluginKernel(private val project: Project, private val module: ModuleHandle) {
    fun install() {
        val notation = project.dependencyNotation(module)
        project.configurations.matching {
            it.name == "kotlinCompilerPluginClasspath" || it.name == "kotlinNativeCompilerPluginClasspath"
        }.configureEach {
            project.dependencies.add(name, notation)
        }
    }
}
