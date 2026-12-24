package dev.shibasis.dependeasy.process

import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.HostPlatform
import dev.shibasis.dependeasy.model.HostRequirement
import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.ProcessExecution
import dev.shibasis.dependeasy.model.ToolRef
import dev.shibasis.dependeasy.model.jvm.ProcessKernel
import dev.shibasis.dependeasy.workspace.declarations
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

@DisableCachingByDefault(because = "External tool outputs contain host paths")
abstract class ProcessTask : DefaultTask(), KernelSpecOwner {
    @get:Inject abstract val execOperations: ExecOperations
    @get:Internal abstract val projectRootDirectory: DirectoryProperty
    @get:Internal abstract val workingDirectory: DirectoryProperty
    @get:Input val workingDirectoryRelativePath: String
        get() {
            val work = workingDirectory.get().asFile
            val root = projectRootDirectory.get().asFile
            return runCatching { work.relativeTo(root).invariantSeparatorsPath }.getOrElse { work.name }
        }
    @get:Internal abstract val executable: Property<String>
    @get:Input val executableName: String get() = java.io.File(executable.get()).name
    @get:Input abstract val arguments: ListProperty<String>
    @get:Internal abstract val environment: MapProperty<String, String>
    @get:Input val normalizedEnvironment: Map<String, String>
        get() {
            val work = workingDirectory.get().asFile
            return environment.get().entries
                .filterNot { (key, _) -> key == "PATH" }
                .sortedBy { it.key }
                .associate { (key, value) ->
                    val normalized = if (key == "PNPM_CONFIG_WORKSPACE_DIR") {
                        runCatching { java.io.File(value).relativeTo(work).invariantSeparatorsPath }.getOrElse { value }
                    } else value
                    key to normalized
                }
        }
    @get:Input abstract val executionEffect: Property<Effect>
    @get:Input abstract val executionPlatform: Property<HostPlatform>
    @get:Internal override val kernelEffect: Effect get() = executionEffect.get()
    @get:Internal override val kernelHost: HostRequirement get() = HostRequirement(executionPlatform.get())
    @get:Input abstract val toolVersion: Property<String>
    @get:InputFiles @get:IgnoreEmptyDirectories @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection
    @get:Internal abstract val outputDirectories: ConfigurableFileCollection
    @get:OutputDirectories val keyedOutputDirectories: Map<String, java.io.File>
        get() {
            val base = workingDirectory.get().asFile
            return outputDirectories.files
                .map { file ->
                    val key = runCatching { file.relativeTo(base).invariantSeparatorsPath }.getOrElse { file.name }
                    key to file
                }
                .sortedBy { it.first }
                .toMap(LinkedHashMap())
        }
    @get:Internal abstract val outputFiles: ConfigurableFileCollection
    @get:OutputFiles val keyedOutputFiles: Map<String, java.io.File>
        get() {
            val base = workingDirectory.get().asFile
            return outputFiles.files
                .map { file ->
                    val key = runCatching { file.relativeTo(base).invariantSeparatorsPath }.getOrElse { file.name }
                    key to file
                }
                .sortedBy { it.first }
                .toMap(LinkedHashMap())
        }
    @get:Optional @get:OutputFile abstract val receiptFile: RegularFileProperty

    init {
        projectRootDirectory.convention(project.rootProject.layout.projectDirectory)
        executionEffect.convention(Effect.Build)
        executionPlatform.convention(HostPlatform.Portable)
        arguments.convention(emptyList())
        environment.convention(emptyMap())
    }

    protected open fun commandArguments(): List<String> = arguments.get()
    protected open fun executionEnvironment(): Map<String, String> = environment.get()

    protected fun executionSpec(command: List<String> = commandArguments()) = ProcessExecution(
        workingDirectory.get().asFile.absolutePath, executable.get(), command,
        environment.get().keys.sorted(), ToolRef(java.io.File(executable.get()).name, toolVersion.get()),
        emptyList(),
        outputs.files.files
            .map { it.absolutePath }.sorted(),
        sourceFiles.declarations(),
    )

    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.Process(executionSpec())

    @TaskAction fun run() {
        outputFiles.files.forEach { it.parentFile.mkdirs() }
        outputDirectories.files.forEach { it.mkdirs() }
        executeKernel()
    }

    protected open fun executeKernel() {
        ProcessKernel.run(executionSpec(), receiptFile.orNull?.asFile) { execution ->
            execOperations.exec {
                workingDir = java.io.File(execution.directory)
                executable = execution.executable
                args(execution.arguments)
                environment(executionEnvironment())
            }.assertNormalExitValue()
        }
    }
}
