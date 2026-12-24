package dev.shibasis.dependeasy.components

import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.TypeScriptPath
import dev.shibasis.dependeasy.model.Vitest
import dev.shibasis.dependeasy.model.WebAppSpec
import dev.shibasis.dependeasy.model.WebAsset
import dev.shibasis.dependeasy.model.WebBundle
import dev.shibasis.dependeasy.model.WebGenerator
import dev.shibasis.dependeasy.plugins.WebAppPlugin
import dev.shibasis.dependeasy.web.JavaScriptComponent
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import dev.shibasis.dependeasy.workspace.WorkspaceNodeTask
import org.gradle.api.Project
import org.gradle.language.base.plugins.LifecycleBasePlugin

fun Project.webApp(
    kotlin: List<OutputHandle> = emptyList(),
    typescript: List<String> = listOf("tsconfig.json"),
    bundle: WebBundle = WebBundle.Vite(),
    tests: Vitest? = null,
    generators: List<WebGenerator> = emptyList(),
    paths: List<TypeScriptPath> = emptyList(),
    assets: List<WebAsset> = emptyList(),
    sources: List<String> = emptyList(),
    kotlinRuntime: OutputHandle? = null,
    dataSources: Map<String, String> = emptyMap(),
    content: WebAppScope.() -> Unit = {},
): NodeHandle {
    require(plugins.hasPlugin(WebAppPlugin::class.java)) { "Apply dev.shibasis.dependeasy.web-app" }
    return bindWebApp(WebAppSpec(typescript, bundle, tests, generators, paths, assets, sources, dataSources), kotlin, kotlinRuntime).apply(content).build
}

private fun Project.bindWebApp(spec: WebAppSpec, kotlin: List<OutputHandle>, runtime: OutputHandle?): WebAppScope {
    val web = JavaScriptComponent(this, name, ".")
    BuildWorkspace.get(this).packageImport(this, projectDir, web.contractLocation)
    web.kotlinLibraries(*kotlin.toTypedArray())
    runtime?.let(web::kotlinRuntime)
    web.typeScriptPaths(*spec.paths.map { it.alias to it.paths }.toTypedArray())
    web.contract.configure { dataSources.putAll(spec.dataSources) }
    web.assets(*spec.assets.map { it.destination to rootProject.file(it.source) }.toTypedArray())
    web.sources(*spec.sources.map(rootProject::file).toTypedArray())
    web.sources(fileTree(projectDir) {
        include("src/**", "worker/**", "public/**", "tests/**")
        exclude("**/node_modules/**", "**/build/**", "**/dist/**")
        exclude(spec.generators.map { "${it.output}/**" })
    })
    val generated = spec.generators.map { generator ->
        when (generator) {
            is WebGenerator.Node -> web.generator(generator.alias, generator.script, generator.output, generator.arguments)
            is WebGenerator.WorkerTypes -> web.workerTypes(generator.configuration, "${generator.output}/worker-configuration.d.ts")
        }
    }
    val checks = listOfNotNull(spec.tests?.let { web.check(it) })
    val types = web.types(*spec.typescript.toTypedArray(), generators = generated)
    val bundle = when (val bundle = spec.bundle) {
        is WebBundle.Vite -> web.vite(bundle.output, bundle.excludedAssets)
        is WebBundle.Package -> web.script(bundle.script.name, bundle.output)
        is WebBundle.Node -> web.generator(PackageScript("build"), bundle.script, bundle.output, bundle.arguments)
    }
    val assembled = web.build("assembleWeb", bundle = bundle, typecheck = types, checks = checks, generators = generated)
    val verification = BuildWorkspace.get(this).aggregate(this, "checkWeb", NodeKind.Verification,
        checks.map { node(it) } + node(types))
    publishOutput(OutputKind.BrowserBundle, bundle.map { it.outputDirectories }, producer = bundle)
    componentRole(Workspace.Build, assembled)
    componentRole(Workspace.Web, assembled)
    componentRole(Workspace.Verify, verification)
    tasks.named(LifecycleBasePlugin.ASSEMBLE_TASK_NAME) { dependsOn(requireNotNull(assembled.task)) }
    tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(requireNotNull(verification.task)) }
    return WebAppScope(this, web, assembled, node(bundle), node(types), verification)
}

internal fun Project.componentRole(role: Workspace, node: NodeHandle) {
    val task = requireNotNull(node.task)
    publishRole(role, node, task.flatMap { (it as WorkspaceNodeTask).completionManifest })
}
