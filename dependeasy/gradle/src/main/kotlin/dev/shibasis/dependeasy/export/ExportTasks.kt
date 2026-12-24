package dev.shibasis.dependeasy.export

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.ExecutionHost
import dev.shibasis.dependeasy.model.HostPlatform
import dev.shibasis.dependeasy.model.HostRequirement
import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.ProcessExecution
import dev.shibasis.dependeasy.model.ToolRef
import dev.shibasis.dependeasy.model.web.ExportBinaries
import dev.shibasis.dependeasy.model.web.ExportCommand
import dev.shibasis.dependeasy.model.web.ExportDeclaration
import dev.shibasis.dependeasy.model.web.ExportKernel
import dev.shibasis.dependeasy.model.web.ExportOutput
import dev.shibasis.dependeasy.model.web.ExportPlan
import dev.shibasis.dependeasy.model.web.ExportProtocol
import dev.shibasis.dependeasy.process.KernelSpecOwner
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.UUID
import javax.inject.Inject

@DisableCachingByDefault(because = "Exports read and write Git repositories outside the build")
abstract class ExportTask : DefaultTask(), KernelSpecOwner {
    @get:Inject abstract val execOperations: ExecOperations
    @get:Input abstract val declaration: Property<String>
    @get:Internal abstract val rootDirectory: DirectoryProperty
    @get:Internal abstract val java: Property<String>
    @get:Internal abstract val copybara: RegularFileProperty
    @get:Internal abstract val gitleaks: RegularFileProperty
    @get:Internal abstract val filterRepo: RegularFileProperty
    @get:Internal abstract val python: Property<String>

    @get:Internal protected val export: ExportDeclaration get() = BuildModelReader.json.decodeFromString(declaration.get())
    @get:Internal override val kernelHost: HostRequirement get() = HostRequirement(HostPlatform.Portable, ExecutionHost.Local)
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.Process(ProcessExecution(rootDirectory.get().asFile.absolutePath,
        "git", listOf(name), emptyList(), ToolRef("git", "system"), emptyList(), emptyList()))

    init {
        group = "export"
        python.convention("python3")
        outputs.upToDateWhen { false }
    }

    @get:Internal protected val binaries: ExportBinaries get() = ExportBinaries(java.orNull, copybara.orNull?.asFile?.absolutePath,
        gitleaks.orNull?.asFile?.absolutePath, filterRepo.orNull?.asFile?.absolutePath, python.get())

    @get:Internal protected val runner: String get() = InetAddress.getLocalHost().hostName

    protected fun identity() = UUID.randomUUID().toString()

    protected fun shell(command: ExportCommand): ExportOutput {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        val result = execOperations.exec {
            workingDir = command.directory
            commandLine(command.arguments)
            environment(command.environment)
            standardOutput = output
            errorOutput = error
            isIgnoreExitValue = true
            command.input?.let { standardInput = ByteArrayInputStream(it.toByteArray(Charsets.UTF_8)) }
        }
        return ExportOutput(result.exitValue, output.toString(Charsets.UTF_8), error.toString(Charsets.UTF_8))
    }
}

abstract class ExportPlanTask : ExportTask() {
    @get:Input abstract val squash: Property<Boolean>

    @Option(option = "squash", description = "Export everything since the last export as one commit, after the gate refused a commit inside it")
    fun squashRange(value: Boolean) { squash.set(value) }

    @get:Internal override val kernelEffect: Effect get() = Effect.Verify

    init { squash.convention(false) }

    @TaskAction fun plan() {
        val root = rootDirectory.get().asFile
        val plan = ExportKernel.plan(ExportKernel.PlanRequest(export, root, binaries, identity(), runner, squash.get()), ::shell)
        val digest = ExportKernel.store(root, plan)
        logger.lifecycle(summary(plan, digest))
        if (plan.refusals.isNotEmpty()) throw GradleException("The export gate refused plan $digest for ${plan.repository}: ${plan.refusals.size} refusals")
    }

    private fun summary(plan: ExportPlan, digest: String) = buildString {
        appendLine("Export plan $digest for ${plan.repository}: ${plan.commits.size} commits from ${plan.range}${if (plan.squashed) ", squashed" else ""}")
        appendLine("  public ${plan.branch} ${plan.publicHead ?: "(new)"}, planned head ${plan.head}, tree ${plan.tree}")
        plan.commits.forEach { appendLine("  commit ${it.sha.take(12)} ${it.subject}${it.origin?.let { origin -> " (root ${origin.take(12)})" }.orEmpty()}") }
        plan.leftOut.forEach { appendLine("  left out ${it.path}: ${it.reason}") }
        if (plan.removedFromPublic.isNotEmpty()) appendLine("  removed from public ${plan.branch}: ${plan.removedFromPublic.joinToString()}")
        if (plan.gitlinks.isNotEmpty()) appendLine("  gitlinks ${plan.gitlinks.keys.sorted().joinToString()}")
        appendLine("  findings: ${plan.findings.size} refused, ${plan.allowed.size} allowed")
        plan.refusals.forEach { appendLine("  refused: $it") }
        if (plan.refusals.isEmpty()) appendLine("  After review: exportApply${plan.repository.split('-').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }} --plan $digest")
    }
}

abstract class ExportApplyTask : ExportTask() {
    @get:Input @get:Optional abstract val plan: Property<String>

    @Option(option = "plan", description = "The digest of the reviewed export plan to push")
    fun reviewedPlan(value: String) { plan.set(value) }

    @get:Internal override val kernelEffect: Effect get() = Effect.Deploy

    init { plan.convention(project.providers.gradleProperty(ExportProtocol.PlanOption)) }

    @TaskAction fun push() {
        val digest = plan.orNull ?: throw GradleException("exportApply pushes a reviewed plan: pass --plan <digest> or -P${ExportProtocol.PlanOption}=<digest>")
        val receipt = ExportKernel.apply(ExportKernel.ApplyRequest(export, rootDirectory.get().asFile, digest, identity(), runner), ::shell)
        logger.lifecycle("Export plan {} is public: {} {} is {} ({})", digest, export.url, export.branch, receipt.head, receipt.message)
    }
}

abstract class ExportCutTask : ExportTask() {
    @TaskAction fun cut() {
        val record = ExportKernel.cut(ExportKernel.CutRequest(export, rootDirectory.get().asFile, binaries), ::shell)
        logger.lifecycle("Cut {}: {} commits ending at {}, from root {}", export.repository, record.commits, record.head, record.lastRoot)
    }
}

abstract class ImportPullRequestTask : ExportTask() {
    @get:Input @get:Optional abstract val pullRequest: Property<String>

    @Option(option = "pull-request", description = "The number of the outside pull request to import")
    fun number(value: String) { pullRequest.set(value) }

    @TaskAction fun importPullRequest() {
        val number = pullRequest.orNull?.toIntOrNull() ?: throw GradleException("importPullRequest needs --pull-request <number>")
        val receipt = ExportKernel.importPullRequest(ExportKernel.ImportRequest(export, rootDirectory.get().asFile, number, binaries, identity(), runner), ::shell)
        logger.lifecycle(receipt.message)
    }
}
