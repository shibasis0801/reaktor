package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.handles.node
import dev.shibasis.dependeasy.process.nodeScript
import dev.shibasis.dependeasy.web.JavaScriptRuntime
import dev.shibasis.dependeasy.web.NodeGenerator
import org.gradle.api.Project
import java.io.File

internal fun Project.exportManifest(name: String, script: Any, output: Any,
                                   directory: () -> String, inputs: Array<out Any>,
                                   sourceRoots: List<File> = emptyList()): org.gradle.api.tasks.TaskProvider<NodeGenerator> =
    nodeScript(name, script) {
        val runtime = JavaScriptRuntime(project)
        val rootDirFile = rootDir
        val bundle = file(directory()).relativeTo(rootDirFile).invariantSeparatorsPath.ifEmpty { "." }
        val destination = file(output).relativeTo(rootDirFile).invariantSeparatorsPath
        val root = "."
        val sources = files(*inputs)
        arguments.addAll(listOf("--root", root, "--bundle", bundle, "--output", destination))
        arguments.addAll(sourceRoots.flatMap { listOf("--source-root", it.relativeTo(rootDirFile).invariantSeparatorsPath.ifEmpty { "." }) })
        arguments.addAll(sources.elements.map { locations ->
            locations.map { it.asFile.relativeTo(rootDirFile).invariantSeparatorsPath.ifEmpty { "." } }.sorted()
                .flatMap { listOf("--source", it) }
        })
        dependsOn(runtime.install)
        sourceFiles.from(rootProject.files("pnpm-workspace.yaml", "pnpm-lock.yaml"), runtime.sources, fileTree(directory()) {
                exclude("node_modules", "node_modules/**")
            }, inputs)
        outputFiles.from(file(output))
    }.also { task ->
        val model = dev.shibasis.dependeasy.workspace.BuildWorkspace.get(this)
        val workspace = PnpmWorkspace.get(this)
        model.connect(node(task), listOf(rootProject.node(workspace.install)))
        JavaScriptRuntime(this).output?.let { runtime -> model.consume(node(task), runtime) }
    }
