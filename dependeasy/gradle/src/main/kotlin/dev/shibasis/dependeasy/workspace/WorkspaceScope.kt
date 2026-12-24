package dev.shibasis.dependeasy.workspace

import dev.shibasis.dependeasy.configuration.resolve
import dev.shibasis.dependeasy.distribution.BinaryDistributionScope
import dev.shibasis.dependeasy.distribution.registerBinaryDistribution
import dev.shibasis.dependeasy.handles.NodeHandle
import dev.shibasis.dependeasy.handles.OutputHandle
import dev.shibasis.dependeasy.handles.output
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Lighthouse
import dev.shibasis.dependeasy.model.Playwright
import dev.shibasis.dependeasy.model.deploy.InfrastructureKind
import dev.shibasis.dependeasy.model.deploy.ServerOtelFields
import dev.shibasis.dependeasy.model.devices.DeviceHook
import dev.shibasis.dependeasy.model.devices.DeviceOptions
import dev.shibasis.dependeasy.model.migrations.ClickHouse
import dev.shibasis.dependeasy.model.migrations.DatabaseMigrations
import dev.shibasis.dependeasy.model.plus
import dev.shibasis.dependeasy.model.testing.Aspect
import dev.shibasis.dependeasy.model.testing.Coverage
import dev.shibasis.dependeasy.model.testing.Domain
import dev.shibasis.dependeasy.model.testing.aspect
import dev.shibasis.dependeasy.model.web.Pnpm
import dev.shibasis.dependeasy.model.workspace.ArtifactSetKernel
import dev.shibasis.dependeasy.model.workspace.DeployKernel
import dev.shibasis.dependeasy.model.workspace.ExternalKernel
import dev.shibasis.dependeasy.model.workspace.ReleaseKernel
import dev.shibasis.dependeasy.model.workspace.VerificationKernel
import dev.shibasis.dependeasy.model.workspace.WorkspaceKernel
import dev.shibasis.dependeasy.server.serverRelease
import dev.shibasis.dependeasy.verification.browserSuite
import dev.shibasis.dependeasy.verification.devicePreparation
import dev.shibasis.dependeasy.verification.lighthouseAudit
import dev.shibasis.dependeasy.verification.nodeSuite
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

@DslMarker
annotation class WorkspaceDsl

class NodeDeclaration internal constructor(internal val declare: (String) -> NodeHandle) {
    operator fun provideDelegate(owner: Any?, property: KProperty<*>): ReadOnlyProperty<Any?, NodeHandle> {
        val node = declare(property.name)
        return ReadOnlyProperty { _, _ -> node }
    }
}

@WorkspaceDsl
class WorkspaceScope internal constructor(private val project: Project, private val workspace: BuildWorkspace) {
    fun alias(name: String, node: NodeHandle, directory: java.io.File = project.rootDir, options: DeviceOptions? = null,
        before: List<NodeHandle> = emptyList(), settings: List<OptionArgument<*>> = emptyList()) =
        workspace.alias(directory, name, node, options, before, settings)

    fun packages(vararg outputs: OutputHandle) {
        outputs.forEach { dev.shibasis.dependeasy.web.pnpm.PnpmWorkspace.get(project).packages(it) }
    }

    fun packageScripts(versions: Map<String, List<String>> = emptyMap()) {
        workspace.packageScripts(versions)
    }

    fun buildTooling() = dev.shibasis.dependeasy.web.buildTooling(project)

    fun publishing(content: dev.shibasis.dependeasy.publishing.Publications.() -> Unit) =
        dev.shibasis.dependeasy.publishing.Publications(project).apply(content).also { it.install() }

    fun binaries(content: BinaryDistributionScope.() -> Unit) =
        project.registerBinaryDistribution(workspace, content)


    fun prepare(hook: DeviceHook) = NodeDeclaration { name -> project.devicePreparation(name, hook) }

    fun nodeTests(files: FileSet, vararg artifacts: OutputHandle, run: Run = Run.Default, environmentFiles: List<String> = emptyList(),
        sources: List<FileInput> = emptyList(), live: Boolean = false): NodeDeclaration =
        NodeDeclaration { name ->
            project.nodeSuite(name, files, run, environmentFiles, sources, live).also { node ->
                artifacts.forEach { workspace.consume(node, it) }
                workspace.alias(project.projectDir, name, node)
            }
        }

    fun browserTests(suite: Playwright, vararg artifacts: OutputHandle, after: List<NodeHandle> = emptyList(),
        run: Run = Run.Default): NodeDeclaration = NodeDeclaration { name ->
        project.browserSuite(name, suite, run).after(*after.toTypedArray()).also { node ->
            artifacts.forEach { workspace.consume(node, it) }
            node.covers(Coverage(setOf(Domain.Web, Domain.Site), setOf(Aspect.EndToEnd)))
            workspace.alias(project.projectDir, name, node)
        }
    }

    fun lighthouse(audit: Lighthouse, vararg artifacts: OutputHandle, after: List<NodeHandle> = emptyList(),
        run: Run = Run.Default): NodeDeclaration = NodeDeclaration { name ->
        project.lighthouseAudit(name, audit, artifacts.toList(), run).after(*after.toTypedArray()).also { node ->
            node.covers(Coverage(Domain.Web, Aspect.EndToEndPerformance))
            workspace.alias(project.projectDir, name, node)
        }
    }

    fun external(call: ExternalCall, removal: String, run: Run = Run.Default,
        runner: Runner = when (call) { is ExternalCall.Fastlane -> Runner.Fastlane; is ExternalCall.Package -> Runner.Pnpm; is ExternalCall.BashScript -> Runner.Shell }, content: ExternalSpec.() -> Unit = {}): NodeDeclaration {
        require(removal.isNotBlank()) { "An external call needs its kernel replacement condition" }
        val declaration = NodeContent(project, run)
        ExternalSpec(declaration).apply(content)
        val site = project.declarationSite()
        return NodeDeclaration { name ->
            declaration.includes.add(project.externalCommand("${name}Command", call, removal,
                if (call is ExternalCall.Fastlane) Effect.Build else Effect.Verify, run))
            workspace.emit(project, declaration.spec(name, NodeKind.External).copy(
                effect = if (call is ExternalCall.Fastlane) Effect.Build else Effect.Verify,
                runner = runner), ExternalKernel, site, null,
                declaration.includes.toList(), declaration.consumes.toList(), declaration.after.toList()).also(declaration::covered)
        }
    }

    fun product(shared: ProjectDependency, content: ProductScope.() -> Unit = {}) =
        ProductScope(project, project.parts(listOf(shared)), listOf(shared.path)).apply(content).build()

    fun product(modules: List<ModuleHandle>, content: ProductScope.() -> Unit = {}) =
        ProductScope(project, project.parts(modules), modules.map { it.path }).apply(content).build()

    fun include(build: BuildHandle): IncludedBuild {
        workspace.includedBuild(build)
        return IncludedBuild(build)
    }

    fun includeIf(option: BuildOption<Boolean>, build: BuildHandle): IncludedBuild? =
        if (project.resolve(option).get().value) include(build) else null

    fun includeIfPresent(build: BuildHandle): IncludedBuild? =
        if (project.gradle.includedBuilds.any { it.name == build.name }) include(build) else null

    fun verify(parts: Parts, role: Workspace? = null, run: Run = Run.Default, content: VerifySpec.() -> Unit = {}) =
        verification(emptyList(), role, run, content).consuming(project, workspace, parts, Workspace.Verify)

    fun verify(part: ProjectDependency, role: Workspace? = null, run: Run = Run.Default, content: VerifySpec.() -> Unit = {}) =
        verification(listOf(project.output(part, OutputKind.WorkspaceCompletion, Workspace.Verify)), role, run, content)

    fun verify(role: Workspace? = null, run: Run = Run.Default, content: VerifySpec.() -> Unit = {}) =
        verification(emptyList(), role, run, content)

    private fun verification(outputs: List<OutputHandle>, role: Workspace?, run: Run, content: VerifySpec.() -> Unit): NodeDeclaration {
        val declaration = NodeContent(project, run).apply { consumes.addAll(outputs) }
        VerifySpec(declaration).apply(content)
        return emit(declaration, NodeKind.Verification, role, project.declarationSite(), VerificationKernel)
    }

    fun artifacts(parts: Parts, role: Workspace? = null, run: Run = Run.Default, content: ArtifactsSpec.() -> Unit = {}) =
        artifacts(emptyList(), role, run, content).consuming(project, workspace, parts, Workspace.Build)

    fun artifacts(part: ProjectDependency, role: Workspace? = null, run: Run = Run.Default, content: ArtifactsSpec.() -> Unit = {}) =
        artifacts(listOf(project.output(part, OutputKind.WorkspaceCompletion, Workspace.Build)), role, run, content)

    fun artifacts(role: Workspace? = null, run: Run = Run.Default, content: ArtifactsSpec.() -> Unit = {}) =
        artifacts(emptyList(), role, run, content)

    private fun artifacts(outputs: List<OutputHandle>, role: Workspace?, run: Run, content: ArtifactsSpec.() -> Unit): NodeDeclaration {
        val declaration = NodeContent(project, run).apply { consumes.addAll(outputs) }
        ArtifactsSpec(declaration).apply(content)
        return emit(declaration, NodeKind.ArtifactSet, role, project.declarationSite(), ArtifactSetKernel)
    }

    fun migrate(database: DatabaseMigrations): NodeDeclaration = NodeDeclaration { name ->
        project.databaseMigration(name, database)
    }
    fun migrate(database: DatabaseMigrations.ClickHouse, kubeconfig: BuildOption<String>): NodeDeclaration = NodeDeclaration { name ->
        project.databaseMigration(name, database, kubeconfig)
    }

    fun delivery(after: NodeHandle, run: Run = Run.Default, content: DeliveryScope.() -> Unit) {
        DeliveryScope(project, workspace, after, run).apply(content)
    }

    private fun emit(content: NodeContent, kind: NodeKind, role: Workspace?, site: SourceSite?, kernel: WorkspaceKernel) =
        NodeDeclaration { name -> workspace.emit(project, content.spec(name, kind), kernel, site, role, content.includes.toList(), content.consumes.toList(), content.after.toList()).also(content::covered) }
}

@WorkspaceDsl
class DeliveryScope internal constructor(
    private val project: Project,
    private val workspace: BuildWorkspace,
    private val gate: NodeHandle,
    private val run: Run,
) {
    fun release(output: OutputHandle, lane: LaneHandle, run: Run = this.run, content: ReleaseSpec.() -> Unit = {}): NodeDeclaration =
        release(listOf(output), lane, run, content)

    fun release(outputs: List<OutputHandle>, lane: LaneHandle, run: Run = this.run, content: ReleaseSpec.() -> Unit = {}): NodeDeclaration {
        require(outputs.isNotEmpty()) { "A release needs the outputs it ships" }
        val declaration = NodeContent(project, run).apply { consumes.addAll(outputs); after.add(gate) }
        ReleaseSpec(declaration).apply(content)
        val site = project.declarationSite()
        return NodeDeclaration { name ->
            declaration.includes.add(project.externalCommand("${name}Lane", ExternalCall.Fastlane(lane), "Kotlin store release kernel", Effect.Deploy, run))
            workspace.emit(project, declaration.spec(name, NodeKind.Release), ReleaseKernel, site, null,
                declaration.includes.toList(), declaration.consumes.toList(), declaration.after.toList())
        }
    }

    fun deploy(worker: WorkerRef, producer: NodeHandle, environments: List<Environment>, run: Run = this.run,
        content: DeploySpec.() -> Unit = {}): NodeDeclaration {
        val declaration = NodeContent(project, run).apply { includes.add(producer); after.add(gate) }
        DeploySpec(declaration).apply(content)
        val site = project.declarationSite()
        return NodeDeclaration { name -> workspace.emit(project, declaration.spec(name, NodeKind.Deploy).copy(worker = worker, environments = environments),
            DeployKernel, site, null, declaration.includes.toList(), emptyList(), declaration.after.toList()) }
    }

    fun server(archive: OutputHandle, repository: String, kubeconfig: BuildOption<String>, environment: Environment,
        manifest: kotlinx.serialization.json.JsonObject, ownership: ServerOtelFields = ServerOtelFields()): NodeDeclaration {
        val config = project.resolve(kubeconfig)
        return NodeDeclaration { name -> with(project) {
            serverRelease(name, archive, repository, config.get().value, environment, manifest, ownership, gate)
        } }
    }

    fun bootstrapK3s(program: String, kubeconfig: BuildOption<String>, environment: Environment,
        sources: FileSet): NodeDeclaration = infrastructure(InfrastructureKind.BootstrapK3s, program, kubeconfig, environment, sources)

    fun observability(program: String, kubeconfig: BuildOption<String>, environment: Environment,
        sources: FileSet, exporter: OutputHandle, exporterFile: String): NodeDeclaration =
        infrastructure(InfrastructureKind.Observability, program, kubeconfig, environment, sources, exporter, exporterFile)

    private fun infrastructure(kind: InfrastructureKind, program: String, kubeconfig: BuildOption<String>, environment: Environment,
        sources: FileSet, generated: OutputHandle? = null, generatedFile: String? = null): NodeDeclaration {
        val config = project.resolve(kubeconfig)
        return NodeDeclaration { name ->
            project.infrastructureDelivery(name, kind, program, config.get().value, environment, sources, run, generated, generatedFile)
        }
    }

    fun migrate(output: OutputHandle, run: Run = this.run, content: DeploySpec.() -> Unit = {}): NodeDeclaration {
        require(output.kind == OutputKind.DatabaseMigration) { "A migration needs a component's database migration output" }
        return deploy(output, run, content)
    }

    fun publish(output: OutputHandle, run: Run = this.run, content: ReleaseSpec.() -> Unit = {}): NodeDeclaration {
        require(output.kind == OutputKind.PublishedModules) { "A publication needs a component's published modules output" }
        val declaration = NodeContent(project, run).apply { consumes.add(output); after.add(gate) }
        ReleaseSpec(declaration).apply(content)
        val site = project.declarationSite()
        return NodeDeclaration { name -> workspace.emit(project, declaration.spec(name, NodeKind.Release), ReleaseKernel, site, null,
            emptyList(), declaration.consumes.toList(), declaration.after.toList()) }
    }

    fun deploy(parts: Parts, run: Run = this.run, content: DeploySpec.() -> Unit = {}) =
        deploy(emptyList(), run, content).consuming(project, workspace, parts, Workspace.Deploy)

    fun deploy(part: ProjectDependency, run: Run = this.run, content: DeploySpec.() -> Unit = {}) =
        deploy(project.output(part, OutputKind.WorkspaceCompletion, Workspace.Deploy), run, content)

    fun deploy(output: OutputHandle, run: Run = this.run, content: DeploySpec.() -> Unit = {}) =
        deploy(listOf(output), run, content)

    private fun deploy(outputs: List<OutputHandle>, run: Run, content: DeploySpec.() -> Unit): NodeDeclaration {
        val declaration = NodeContent(project, run).apply { consumes.addAll(outputs); after.add(gate) }
        DeploySpec(declaration).apply(content)
        val site = project.declarationSite()
        return NodeDeclaration { name -> workspace.emit(project, declaration.spec(name, NodeKind.Deploy), DeployKernel, site, null,
            declaration.includes.toList(), declaration.consumes.toList(), declaration.after.toList()) }
    }
}

@WorkspaceDsl
class VerifySpec internal constructor(private val content: NodeContent) {
    fun include(node: NodeHandle, vararg others: NodeHandle) { content.includes.addAll(listOf(node) + others) }
    fun include(output: OutputHandle, vararg others: OutputHandle) { content.consumes.addAll(listOf(output) + others) }
    fun after(vararg nodes: NodeHandle) { content.after.addAll(nodes) }
    fun <T : Any> require(option: BuildOption<T>, value: T) { content.require(option, value) }
    fun covers(domain: Domain, vararg aspects: Aspect) { content.covers(Coverage(domain, *aspects)) }
    fun covers(aspect: Aspect, vararg aspects: Aspect) { content.covers(Coverage(aspects = setOf(aspect) + aspects)) }
    fun covers(coverage: Coverage) { content.covers(coverage) }
}

@WorkspaceDsl
class ArtifactsSpec internal constructor(private val content: NodeContent) {
    fun outputs(vararg outputs: OutputHandle) { content.consumes.addAll(outputs) }
    fun include(vararg nodes: NodeHandle) { content.includes.addAll(nodes) }
}

@WorkspaceDsl
class DeploySpec internal constructor(private val content: NodeContent) {
    fun after(vararg nodes: NodeHandle) { content.after.addAll(nodes) }
    fun <T : Any> require(option: BuildOption<T>, value: T) { content.require(option, value) }
}

@WorkspaceDsl
class ReleaseSpec internal constructor(private val content: NodeContent) {
    fun after(vararg nodes: NodeHandle) { content.after.addAll(nodes) }
    fun <T : Any> require(option: BuildOption<T>, value: T) { content.require(option, value) }
}

@WorkspaceDsl
class ExternalSpec internal constructor(private val content: NodeContent) {
    fun include(vararg nodes: NodeHandle) { content.includes.addAll(nodes) }
    fun after(vararg nodes: NodeHandle) { content.after.addAll(nodes) }
    fun <T : Any> require(option: BuildOption<T>, value: T) { content.require(option, value) }
    fun covers(domain: Domain, vararg aspects: Aspect) { content.covers(Coverage(domain, *aspects)) }
    fun covers(aspect: Aspect, vararg aspects: Aspect) { content.covers(Coverage(aspects = setOf(aspect) + aspects)) }
    fun covers(coverage: Coverage) { content.covers(coverage) }
}

internal class NodeContent(private val project: Project, private val run: Run) {
    val includes = linkedSetOf<NodeHandle>()
    val consumes = linkedSetOf<OutputHandle>()
    val after = linkedSetOf<NodeHandle>()
    private val requirements = mutableListOf<OptionRequirement>()
    private var coverage: Coverage? = null

    fun covers(declared: Coverage) { coverage = coverage?.plus(declared) ?: declared }

    fun covered(node: NodeHandle) { coverage?.let { BuildWorkspace.get(project).cover(node.id, it) } }

    fun <T : Any> require(option: BuildOption<T>, value: T) {
        requirements.add(OptionRequirement(project.resolve(option).get().evidence, value.toString()))
    }

    fun spec(name: String, kind: NodeKind) = KernelSpec.WorkspaceNode(NodeId(project.rootProject.name, project.path, name), kind, run,
        includes.map { it.id }, consumes.map { it.nodeId }.distinct(), after.map { it.id }, requirements.toList())
}

private fun NodeDeclaration.consuming(project: Project, workspace: BuildWorkspace, parts: Parts, role: Workspace) = NodeDeclaration { name ->
    val node = declare(name)
    project.gradle.projectsEvaluated {
        val outputs = parts.roles(role)
        require(role != Workspace.Deploy || outputs.isNotEmpty()) { "A deployment needs a component's declared deploy output" }
        workspace.configure(node) { consumes(*outputs.toTypedArray()) }
    }
    node
}
