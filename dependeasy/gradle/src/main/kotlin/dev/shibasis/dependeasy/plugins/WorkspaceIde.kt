package dev.shibasis.dependeasy.plugins

import dev.shibasis.dependeasy.native.nativeCheckoutDirectory
import org.gradle.api.Project
import org.gradle.plugins.ide.idea.model.IdeaModel

internal fun configureWorkspaceIde(project: Project) {
    val checkout = project.rootDir.parentFile
    val exclusions = checkout?.resolve(".stash/root/idea-excludes.txt")
        ?.takeIf { it.isFile }?.readLines()?.map { checkout.resolve(it) }.orEmpty()

    val nativeCheckout = project.nativeCheckoutDirectory().get().asFile
    project.allprojects.forEach { child ->
        child.pluginManager.apply("idea")
        val module = child.extensions.getByType(IdeaModel::class.java).module
        val content = child.projectDir.toPath()
        val generated = listOf("build", ".gradle", "node_modules", ".stash", ".github_modules").map(child.projectDir::resolve)
        val insideContent = (exclusions + nativeCheckout).filter { it.toPath().normalize().startsWith(content) }
        child.afterEvaluate {
            val sources = module.sourceDirs + module.resourceDirs + module.generatedSourceDirs +
                module.testSources.files + module.testResources.files
            module.excludeDirs = (module.excludeDirs + generated + insideContent).filterNot { excluded ->
                sources.any { it.toPath().startsWith(excluded.toPath()) }
            }.toMutableSet()
        }
    }
}
