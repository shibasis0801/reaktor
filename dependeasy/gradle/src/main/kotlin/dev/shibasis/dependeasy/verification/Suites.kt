package dev.shibasis.dependeasy.verification

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Lighthouse
import dev.shibasis.dependeasy.model.Playwright
import dev.shibasis.dependeasy.model.testing.K6SuiteKernel
import dev.shibasis.dependeasy.model.testing.KarateSuiteKernel
import dev.shibasis.dependeasy.model.testing.VerificationTarget
import dev.shibasis.dependeasy.model.web.BrowserSuiteKernel
import dev.shibasis.dependeasy.model.web.LighthouseKernel
import dev.shibasis.dependeasy.model.workspace.EnvironmentFiles
import dev.shibasis.dependeasy.process.ProcessTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.work.DisableCachingByDefault

@DisableCachingByDefault(because = "Browser verification observes a running application")
abstract class BrowserSuite : ProcessTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val configuration: RegularFileProperty
    @get:Input abstract val policy: org.gradle.api.provider.Property<String>
    init { executionEffect.set(Effect.Verify); outputs.upToDateWhen { false } }
    @get:Internal override val kernelSpec: KernelSpec get() {
        val suite = BuildModelReader.json.decodeFromString<Playwright>(policy.get())
            .copy(configuration = configuration.get().asFile.absolutePath)
        val spec = KernelSpec.BrowserSuite(executionSpec(arguments.get()), suite)
        return spec.copy(execution = BrowserSuiteKernel.plan(spec))
    }
    override fun executeKernel() {
        BrowserSuiteKernel.run(kernelSpec as KernelSpec.BrowserSuite, receiptFile.orNull?.asFile) { execution ->
            execOperations.exec {
                workingDir = java.io.File(execution.directory)
                executable = execution.executable
                args(execution.arguments)
                environment(executionEnvironment())
            }.assertNormalExitValue()
        }
    }
}

@DisableCachingByDefault(because = "Lighthouse observes browser timing")
abstract class LighthouseAudit : ProcessTask() {
    @get:Input abstract val policy: org.gradle.api.provider.Property<String>
    @get:Optional @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bundleDirectory: org.gradle.api.file.DirectoryProperty
    init { executionEffect.set(Effect.Verify); outputs.upToDateWhen { false } }
    @get:Internal override val kernelSpec: KernelSpec get() {
        val declared = BuildModelReader.json.decodeFromString<Lighthouse>(policy.get())
        val audit = declared.copy(page = when (val page = declared.page) {
            is Lighthouse.Page.Remote -> page
            is Lighthouse.Page.Bundle -> {
                val root = bundleDirectory.get().asFile.canonicalFile
                val directory = root.resolve(page.directory).canonicalFile
                require(directory.toPath().startsWith(root.toPath())) { "Lighthouse must serve its published bundle" }
                page.copy(directory = directory.absolutePath)
            }
        })
        val spec = KernelSpec.LighthouseAudit(executionSpec(arguments.get()), audit)
        return spec.copy(execution = LighthouseKernel.plan(spec))
    }
    override fun executeKernel() {
        LighthouseKernel.run(kernelSpec as KernelSpec.LighthouseAudit, receiptFile.orNull?.asFile) { execution ->
            execOperations.exec {
                workingDir = java.io.File(execution.directory)
                executable = execution.executable
                args(execution.arguments)
                environment(executionEnvironment())
            }.assertNormalExitValue()
        }
    }
}

@DisableCachingByDefault(because = "External tool outputs contain host paths")
abstract class NodeTestSuite : dev.shibasis.dependeasy.web.pnpm.PackageCommand() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val environmentFiles: ConfigurableFileCollection
    override fun executionEnvironment() = EnvironmentFiles.read(environmentFiles.files) + environment.get()
    @get:Internal override val kernelSpec: KernelSpec get() = KernelSpec.PackageCommand(executionSpec().copy(
        environmentKeys = (EnvironmentFiles.read(environmentFiles.files).keys + environment.get().keys).sorted()))
}

abstract class RemoteVerificationSuite : ProcessTask() {
    @get:Optional @get:Input abstract val verificationTarget: Property<VerificationTarget>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val environmentFiles: ConfigurableFileCollection

    init { executionEffect.set(Effect.Verify); outputs.upToDateWhen { false } }

    override fun executionEnvironment() = EnvironmentFiles.read(environmentFiles.files) + environment.get()
}

@DisableCachingByDefault(because = "Verification may contact a live service")
abstract class KarateSuite : RemoteVerificationSuite() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val jar: RegularFileProperty
    @get:Input abstract val suites: ListProperty<String>
    @get:Input abstract val tags: ListProperty<String>
    init { tags.convention(emptyList()) }
    override fun commandArguments() = (kernelSpec as KernelSpec.KarateSuite).execution.arguments
    @get:Internal override val kernelSpec: KernelSpec get() {
        val spec = KernelSpec.KarateSuite(executionSpec(arguments.get()).copy(
            environmentKeys = (EnvironmentFiles.read(environmentFiles.files).keys + environment.get().keys).sorted()),
            suites.get(), tags.get(), jar.get().asFile.absolutePath, outputDirectories.singleFile.absolutePath, arguments.get())
        return spec.copy(execution = KarateSuiteKernel.plan(spec))
    }
}

@DisableCachingByDefault(because = "Verification may contact a live service")
abstract class K6Suite : RemoteVerificationSuite() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val script: RegularFileProperty
    override fun commandArguments() = (kernelSpec as KernelSpec.K6Suite).execution.arguments
    @get:Internal override val kernelSpec: KernelSpec get() {
        val spec = KernelSpec.K6Suite(executionSpec(arguments.get()).copy(
            environmentKeys = (EnvironmentFiles.read(environmentFiles.files).keys + environment.get().keys).sorted()),
            script.get().asFile.absolutePath, outputFiles.singleFile.absolutePath, arguments.get())
        return spec.copy(execution = K6SuiteKernel.plan(spec))
    }
}
