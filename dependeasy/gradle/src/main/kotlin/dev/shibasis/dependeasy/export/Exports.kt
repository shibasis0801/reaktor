package dev.shibasis.dependeasy.export

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.ExecutionHost
import dev.shibasis.dependeasy.model.HostPlatform
import dev.shibasis.dependeasy.model.HostRequirement
import dev.shibasis.dependeasy.model.web.ExportAllowance
import dev.shibasis.dependeasy.model.web.ExportCarry
import dev.shibasis.dependeasy.model.web.ExportCut
import dev.shibasis.dependeasy.model.web.ExportDeclaration
import dev.shibasis.dependeasy.model.web.ExportFirst
import dev.shibasis.dependeasy.model.web.ExportKernel
import dev.shibasis.dependeasy.model.web.ExportMarker
import dev.shibasis.dependeasy.model.web.ExportRewrite
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.Visibility
import dev.shibasis.dependeasy.toolchain.ExportTools
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.register
import java.io.File

fun Project.exports(block: Exports.() -> Unit) {
    require(this == rootProject) { "exports { } belongs to the root project of the root build" }
    Exports(this).apply(block).register()
}

class Exports internal constructor(private val project: Project) {
    private val repositories = linkedMapOf<String, ExportRepository>()
    private val importing = linkedSetOf<String>()

    fun repository(name: String, url: String, block: ExportRepository.() -> Unit) {
        require(name.matches(Regex("[a-z][a-z0-9-]*"))) { "An export repository name is lower case: $name" }
        require(url.isNotBlank()) { "Export repository $name needs a URL" }
        require(repositories.putIfAbsent(name, ExportRepository(name, url).apply(block)) == null) { "Export repository $name is declared twice" }
    }

    fun imports(block: Imports.() -> Unit) = Imports().block()

    inner class Imports internal constructor() {
        fun pullRequests(repository: String) = require(importing.add(repository)) { "Pull requests of $repository are already imported" }
    }

    internal fun declarations(): List<ExportDeclaration> = repositories.values.map { it.declaration() }

    internal fun register() {
        importing.forEach { require(it in repositories) { "Pull requests are imported for $it, which is not an export repository" } }
        val tools = ExportTools.get(project)
        val workspace = BuildWorkspace.get(project)
        val java = project.providers.systemProperty("java.home").map { File(it, "bin/java").absolutePath }
        val local = HostRequirement(HostPlatform.Portable, ExecutionHost.Local)
        declarations().forEach { declaration ->
            val text = BuildModelReader.json.encodeToString(declaration)
            val suffix = declaration.repository.split('-').joinToString("") { part -> part.replaceFirstChar(Char::uppercaseChar) }
            fun <T : ExportTask> TaskProvider<T>.declared(summary: String): TaskProvider<T> = apply {
                configure {
                    description = summary
                    this.declaration.set(text)
                    rootDirectory.set(project.layout.projectDirectory)
                    this.java.set(java)
                }
                workspace.reference(project, this, null, local)
            }
            val cut = declaration.cut?.let {
                val filterRepoTool = tools.filterRepo
                project.tasks.register<ExportCutTask>("exportCut$suffix") {
                    filterRepo.set(filterRepoTool.executable)
                    dependsOn(filterRepoTool.installation)
                }.declared("Cuts ${declaration.source}'s history with git-filter-repo as the first history of ${declaration.url}")
            }
            val copybaraTool = tools.copybara
            val gitleaksTool = tools.gitleaks
            project.tasks.register<ExportPlanTask>("exportPlan$suffix") {
                copybara.set(copybaraTool.executable); gitleaks.set(gitleaksTool.executable)
                dependsOn(copybaraTool.installation, gitleaksTool.installation)
                cut?.let { mustRunAfter(it) }
            }.declared("Exports ${declaration.source} into a scratch clone of ${declaration.url} and runs the gate over those commits")
            project.tasks.register<ExportApplyTask>("exportApply$suffix")
                .declared("Pushes a reviewed export plan to ${declaration.url} by SHA, fast-forward only")
            if (declaration.repository in importing) project.tasks.register<ImportPullRequestTask>("importPullRequest$suffix") {
                gitleaks.set(gitleaksTool.executable)
                dependsOn(gitleaksTool.installation)
            }.declared("Imports an outside pull request of ${declaration.url} as the branch import/${declaration.repository}/pr-<n>")
        }
    }
}

class ExportRepository internal constructor(private val name: String, private val url: String) {
    private var source: String? = null
    private var sourceRef = "main"
    private var branch = "main"
    private var table: PlaneTable? = null
    private val files = mutableListOf<String>()
    private val excludes = mutableListOf<String>()
    private var submodules: String? = null
    private val carries = mutableListOf<ExportCarry>()
    private val rewrites = mutableListOf<ExportRewrite>()
    private val markers = ExportKernel.DefaultMarkers.toMutableList()
    private val allowances = mutableListOf<ExportAllowance>()
    private var author: String? = null
    private var first: ExportFirst? = null
    private var cut: ExportCut? = null

    fun source(folder: String, ref: String = "main") {
        check(source == null) { "$name declares its source twice" }
        source = relative(folder, "The source folder")
        sourceRef = ref
    }

    fun branch(name: String) { branch = name }

    fun modules(table: PlaneTable) {
        check(this.table == null) { "$name declares its plane table twice" }
        this.table = table
    }

    fun files(vararg paths: String) {
        paths.forEach { path ->
            require(relative(path, "A declared file").trimEnd('/').split('/').size <= 2) { "Declared files are top-level entries or entries of a plane folder: $path" }
            files += path
        }
    }

    fun exclude(vararg paths: String) { paths.forEach { excludes += relative(it, "An exclusion") } }

    fun submodules(file: String = ".gitmodules") { submodules = relative(file, "The submodules file") }

    fun carry(from: String, into: String = from) { carries += ExportCarry(relative(from, "A carried folder"), relative(into, "A carried folder's place")) }

    fun rewrite(before: String, after: String, vararg paths: String) {
        require(before.isNotEmpty() && before != after) {
            "A rewrite replaces a non-empty string with a different one"
        }
        require('\n' !in before && '\n' !in after && "\${" !in before && "\${" !in after) {
            "A rewrite must be single-line literal text without template variables"
        }
        require(paths.isNotEmpty()) { "A rewrite names at least one destination file path" }
        rewrites += ExportRewrite(before, after, paths.map { relative(it, "A rewrite path") })
    }

    fun marker(name: String, pattern: String) {
        require(name.matches(Regex("[a-z][a-z0-9-]*")) && markers.none { it.name == name }) { "Marker names are unique and lower case: $name" }
        require("==>" !in pattern && '\n' !in pattern) { "Marker $name cannot hold '==>' or a line break" }
        Regex(pattern)
        markers += ExportMarker(name, pattern)
    }

    fun allow(path: String, rule: String, lineHash: String) {
        require(lineHash.matches(Regex("[0-9a-f]{64}"))) { "An allowance names the sha256 of the line: $lineHash" }
        allowances += ExportAllowance(path, rule, lineHash)
    }

    fun author(identity: String) {
        ExportKernel.identity(identity)
        author = identity
    }

    fun firstExport(lastRev: String, squash: Boolean = true) {
        require(lastRev.matches(Regex("[0-9a-f]{40,64}"))) { "firstExport names the full root commit that equals public ${branch}" }
        first = ExportFirst(lastRev, squash)
    }

    fun startFrom(filterRepoCut: Boolean, formerPaths: List<String> = emptyList()) {
        cut = if (filterRepoCut) ExportCut(formerPaths.map { relative(it, "A former path") }) else null
    }

    internal fun declaration() = ExportDeclaration(
        repository = name, url = url,
        source = requireNotNull(source) { "Export repository $name declares no source(...)" },
        author = requireNotNull(author) { "Export repository $name declares no author(\"Name <email>\")" },
        branch = branch, sourceRef = sourceRef, placed = table != null,
        modules = table?.let { ExportKernel.modules(it, Visibility.Public) }.orEmpty(),
        privateModules = table?.let { ExportKernel.modules(it, Visibility.Private) }.orEmpty(),
        containers = if (table != null) ExportKernel.Containers else emptyList(),
        files = files.toList(), excludes = excludes.toList(), submodules = submodules, carries = carries.toList(),
        rewrites = rewrites.toList(), markers = markers.toList(), allowances = allowances.toList(),
        first = first, cut = cut)

    private fun relative(path: String, what: String): String {
        val plain = path.trimEnd('/')
        require(plain.isNotEmpty() && !plain.startsWith("/") && plain.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "$what must be a relative path inside the repository: $path" }
        return path
    }
}
