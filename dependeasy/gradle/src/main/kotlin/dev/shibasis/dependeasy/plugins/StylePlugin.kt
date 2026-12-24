package dev.shibasis.dependeasy.plugins

import dev.shibasis.dependeasy.model.codegen.StyleStructureKernel
import dev.shibasis.dependeasy.model.codegen.StyleStructurePolicy
import dev.shibasis.dependeasy.model.style.StyleDebt
import dev.shibasis.dependeasy.plugins.style.styleRatchet
import dev.shibasis.dependeasy.toolchain.BuildLibraries
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Per-module configuration for Reaktor's unified Detekt 2.0 + KtLint + structural craft gate.
 *
 * Canary modules (`reaktor-exemplar`, `reaktor-state`) default to [strict] = `true` (zero
 * baseline and zero `@Suppress` allowed) and attach automatically to `check`.
 */
abstract class ReaktorStyleExtension {
    abstract val strict: Property<Boolean>
    abstract val autoAttachToCheck: Property<Boolean>
    abstract val maxFilesPerPackage: Property<Int>
    abstract val detektConfig: RegularFileProperty
    abstract val baselineFile: RegularFileProperty
    abstract val structureBaselineFile: RegularFileProperty
    abstract val copybaraForbiddenTokens: ListProperty<String>
}

@DisableCachingByDefault(because = "Extracts tiny bundled style config and custom rules JAR into build/")
abstract class PrepareStyleAssetsTask : DefaultTask() {
    @get:OutputFile abstract val configOutput: RegularFileProperty
    @get:OutputFile abstract val rulesJarOutput: RegularFileProperty

    @TaskAction
    fun extract() {
        val loader = PrepareStyleAssetsTask::class.java.classLoader
        writeResource(loader, "dev/shibasis/dependeasy/style/reaktor-detekt.yml", configOutput.get().asFile)
        writeResource(loader, "META-INF/dependeasy/reaktor-style-rules.jar", rulesJarOutput.get().asFile)
    }

    private fun writeResource(loader: ClassLoader, resourcePath: String, destination: File) {
        val stream = requireNotNull(loader.getResourceAsStream(resourcePath)) {
            "Missing bundled Dependeasy style resource: $resourcePath"
        }
        destination.parentFile?.mkdirs()
        stream.use { input ->
            destination.outputStream().use { output -> input.copyTo(output) }
        }
    }
}

@CacheableTask
abstract class VerifyStyleStructureTask : DefaultTask() {
    @get:Input abstract val moduleName: Property<String>
    @get:Input abstract val strict: Property<Boolean>
    @get:Input abstract val maxFilesPerPackage: Property<Int>
    @get:Input abstract val forbiddenPublicTokens: ListProperty<String>
    @get:Internal abstract val sourceDirectories: ListProperty<String>
    @get:Input abstract val relativeSourceRoots: ListProperty<String>
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE) abstract val baselineFile: RegularFileProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sourceFiles: ConfigurableFileCollection
    @get:OutputFile abstract val resultFile: RegularFileProperty

    init {
        resultFile.convention(project.layout.buildDirectory.file("dependeasy/checks/verifyStyleStructure.txt"))
    }

    @TaskAction
    fun verify() {
        val roots = sourceDirectories.get().map(::File).filter(File::isDirectory)
        val baseline = baselineFile.orNull?.asFile
        val policy = StyleStructurePolicy(
            moduleName = moduleName.get(),
            strict = strict.get(),
            maxFilesPerPackage = maxFilesPerPackage.get(),
            forbiddenPublicTokens = forbiddenPublicTokens.get(),
        )
        StyleStructureKernel.verify(
            sourceRoots = roots,
            policy = policy,
            baselineFile = baseline,
            resultFile = resultFile.get().asFile,
            onInfo = { logger.lifecycle(it) },
            onWarn = { logger.warn(it) },
        )
    }
}

@DisableCachingByDefault(because = "Generates a module's structural style baseline file in-place")
abstract class GenerateStyleStructureBaselineTask : DefaultTask() {
    @get:Input abstract val moduleName: Property<String>
    @get:Input abstract val strict: Property<Boolean>
    @get:Input abstract val maxFilesPerPackage: Property<Int>
    @get:Input abstract val forbiddenPublicTokens: ListProperty<String>
    @get:Input abstract val sourceDirectories: ListProperty<String>
    @get:OutputFile abstract val baselineFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val roots = sourceDirectories.get().map(::File).filter(File::isDirectory)
        val policy = StyleStructurePolicy(
            moduleName = moduleName.get(),
            strict = strict.get(),
            maxFilesPerPackage = maxFilesPerPackage.get(),
            forbiddenPublicTokens = forbiddenPublicTokens.get(),
        )
        StyleStructureKernel.writeBaseline(
            sourceRoots = roots,
            policy = policy,
            baselineFile = baselineFile.get().asFile,
            onInfo = { logger.lifecycle(it) },
        )
    }
}

/**
 * Dependeasy convention plugin (`dev.shibasis.dependeasy.style`) wiring Detekt 2.0, KtLint
 * formatting, custom Reaktor AST rules, and structural craft checks with an isolated classpath.
 */
class StylePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        if (project.extensions.findByName(EXTENSION_NAME) != null) return

        val isCanary = project.name in STRICT_CANARY_MODULES
        val defaultBaseline = project.layout.projectDirectory.file("detekt-baseline.xml")
        val extension = project.extensions.create(EXTENSION_NAME, ReaktorStyleExtension::class.java).apply {
            strict.convention(isCanary)
            autoAttachToCheck.convention(isCanary || defaultBaseline.asFile.isFile)
            maxFilesPerPackage.convention(20)
            baselineFile.convention(defaultBaseline)
            structureBaselineFile.convention(project.layout.projectDirectory.file("style-structure-baseline.txt"))
            copybaraForbiddenTokens.convention(resolveDefaultCopybaraTokens(project))
        }

        val cliConfiguration = project.configurations.create("reaktorStyleCli") {
            isCanBeConsumed = false
            isCanBeResolved = true
        }
        val pluginConfiguration = project.configurations.create("reaktorStylePlugins") {
            isCanBeConsumed = false
            isCanBeResolved = true
        }
        project.dependencies.add(cliConfiguration.name, "dev.detekt:detekt-cli:${BuildLibraries.Detekt}")
        project.dependencies.add(
            pluginConfiguration.name,
            "dev.detekt:detekt-rules-ktlint-wrapper:${BuildLibraries.Detekt}",
        )

        val prepareAssets = project.tasks.register<PrepareStyleAssetsTask>("prepareStyleAssets") {
            group = "dependeasy"
            configOutput.set(project.layout.buildDirectory.file("dependeasy/style/reaktor-detekt.yml"))
            rulesJarOutput.set(project.layout.buildDirectory.file("dependeasy/style/reaktor-style-rules.jar"))
        }

        val srcDir = project.layout.projectDirectory.dir("src").asFile
        val structureTask = project.tasks.register<VerifyStyleStructureTask>("verifyStyleStructure") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Checks package file ceilings, dotted/empty directories, Copybara hygiene, and strict @Suppress policy."
            moduleName.set(project.name)
            strict.set(extension.strict)
            maxFilesPerPackage.set(extension.maxFilesPerPackage)
            forbiddenPublicTokens.set(extension.copybaraForbiddenTokens)
            val projectDir = project.projectDir
            sourceDirectories.set(project.provider { discoverKotlinSourceRoots(srcDir).map(File::getAbsolutePath) })
            relativeSourceRoots.set(project.provider {
                discoverKotlinSourceRoots(srcDir).map { it.relativeTo(projectDir).invariantSeparatorsPath }.sorted()
            })
            baselineFile.fileProvider(extension.structureBaselineFile.map { it.asFile.takeIf(File::isFile) })
            sourceFiles.from(project.fileTree(srcDir) { include("**/*.kt") })
        }

        project.tasks.register<GenerateStyleStructureBaselineTask>("generateStyleStructureBaseline") {
            group = "formatting"
            description = "Generates style-structure-baseline.txt for existing modules (refused on strict canary modules)."
            moduleName.set(project.name)
            strict.set(extension.strict)
            maxFilesPerPackage.set(extension.maxFilesPerPackage)
            forbiddenPublicTokens.set(extension.copybaraForbiddenTokens)
            sourceDirectories.set(project.provider { discoverKotlinSourceRoots(srcDir).map(File::getAbsolutePath) })
            baselineFile.set(extension.structureBaselineFile)
            outputs.upToDateWhen { false }
            onlyIf { srcDir.isDirectory && discoverKotlinSourceRoots(srcDir).isNotEmpty() }
        }

        val verifyStyle = registerDetektTask(
            project = project,
            name = "verifyStyle",
            description = "Runs Detekt 2.0 + KtLint + custom Reaktor rules and structural craft checks.",
            mode = DetektMode.Verify,
            extension = extension,
            cliConfiguration = cliConfiguration,
            pluginConfiguration = pluginConfiguration,
            prepareAssets = prepareAssets,
            srcDir = srcDir,
        )
        val ratchet = project.styleRatchet(extension)
        val hasReference = project.providers.gradleProperty("dependeasy.styleBase").isPresent ||
            generateSequence(project.rootDir) { it.parentFile }.any { it.resolve(".git").exists() }
        verifyStyle.configure {
            dependsOn(structureTask)
            if (hasReference) dependsOn(ratchet)
        }

        registerDetektTask(
            project = project,
            name = "formatStyle",
            description = "Auto-formats Kotlin sources using Reaktor's KtLint rules and root .editorconfig.",
            mode = DetektMode.Format,
            extension = extension,
            cliConfiguration = cliConfiguration,
            pluginConfiguration = pluginConfiguration,
            prepareAssets = prepareAssets,
            srcDir = srcDir,
        )

        registerDetektTask(
            project = project,
            name = "generateStyleBaseline",
            description = "Generates detekt-baseline.xml for existing modules (refused on strict canary modules).",
            mode = DetektMode.Baseline,
            extension = extension,
            cliConfiguration = cliConfiguration,
            pluginConfiguration = pluginConfiguration,
            prepareAssets = prepareAssets,
            srcDir = srcDir,
        )

        project.afterEvaluate {
            if (extension.autoAttachToCheck.get()) {
                project.tasks.matching { it.name == LifecycleBasePlugin.CHECK_TASK_NAME }.configureEach {
                    dependsOn(verifyStyle)
                }
            }
        }
    }

    private enum class DetektMode { Verify, Format, Baseline }

    private fun registerDetektTask(
        project: Project,
        name: String,
        description: String,
        mode: DetektMode,
        extension: ReaktorStyleExtension,
        cliConfiguration: org.gradle.api.artifacts.Configuration,
        pluginConfiguration: org.gradle.api.artifacts.Configuration,
        prepareAssets: org.gradle.api.tasks.TaskProvider<PrepareStyleAssetsTask>,
        srcDir: File,
    ) = project.tasks.register<JavaExec>(name) {
        group = if (mode == DetektMode.Verify) LifecycleBasePlugin.VERIFICATION_GROUP else "formatting"
        this.description = description
        dependsOn(prepareAssets)
        classpath(cliConfiguration)
        mainClass.set("dev.detekt.cli.Main")
        workingDir = project.projectDir
        maxHeapSize = "3g"
        jvmArgs("-XX:SoftRefLRUPolicyMSPerMB=10000")

        val strictProvider = extension.strict
        val customConfigProvider = extension.detektConfig
        val baselineProvider = extension.baselineFile
        val defaultConfigProvider = prepareAssets.flatMap { it.configOutput }
        val customRulesJarProvider = prepareAssets.flatMap { it.rulesJarOutput }
        val pluginClasspathFiles = project.files(pluginConfiguration, customRulesJarProvider)
        val moduleName = project.name
        val projectDir = project.projectDir

        inputs.property("strict", strictProvider)
        inputs.files(pluginClasspathFiles).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.file(defaultConfigProvider).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(project.provider { listOfNotNull(customConfigProvider.orNull?.asFile?.takeIf(File::isFile)) })
            .withPathSensitivity(PathSensitivity.NONE)
            .withPropertyName("customDetektConfig")
        inputs.files(project.provider { listOfNotNull(baselineProvider.orNull?.asFile?.takeIf(File::isFile)) })
            .withPathSensitivity(PathSensitivity.NONE)
            .withPropertyName("detektBaseline")
        val editorConfigs = generateSequence(projectDir) { it.parentFile }
            .map { it.resolve(".editorconfig") }.filter(File::isFile).toList()
        inputs.files(editorConfigs).withPathSensitivity(PathSensitivity.NONE).withPropertyName("editorConfig")
        inputs.files(project.fileTree(srcDir) { include("**/*.kt", "**/.editorconfig") })
            .withPathSensitivity(PathSensitivity.RELATIVE)
        val candidate = project.layout.buildDirectory.file("dependeasy/style/current-baseline.xml")
        if (mode == DetektMode.Baseline) {
            doLast { StyleDebt.replace(baselineProvider.get().asFile, candidate.get().asFile) }
        }
        if (mode == DetektMode.Verify) {
            val stampFile = project.layout.buildDirectory.file("dependeasy/checks/verifyStyle.stamp")
            outputs.file(stampFile).withPropertyName("verifyStyleStamp")
            outputs.cacheIf { true }
            doLast {
                stampFile.get().asFile.apply {
                    parentFile?.mkdirs()
                    writeText("ok\n")
                }
            }
        }
        onlyIf { srcDir.isDirectory && discoverKotlinSourceRoots(srcDir).isNotEmpty() }

        doFirst {
            val isStrict = strictProvider.get()
            val baselineFile = baselineProvider.orNull?.asFile
            if (mode == DetektMode.Baseline && isStrict) {
                throw IllegalStateException(
                    "$moduleName is a strict style canary module and cannot generate a Detekt baseline.",
                )
            }
            if (mode == DetektMode.Verify && isStrict && baselineFile != null && baselineFile.isFile) {
                throw IllegalStateException(
                    "$moduleName is a strict style canary module and must not carry ${baselineFile.name}.",
                )
            }

            val configFile = customConfigProvider.orNull?.asFile?.takeIf(File::isFile)
                ?: defaultConfigProvider.get().asFile
            val pluginJars = pluginClasspathFiles.files
                .map(File::getAbsolutePath)
                .distinct()
                .sorted()
                .joinToString(File.pathSeparator)
            val inputsArg = discoverKotlinSourceRoots(srcDir).joinToString(File.pathSeparator) { it.absolutePath }

            val cliArgs = mutableListOf(
                "--input", inputsArg,
                "--config", configFile.absolutePath,
                "--plugins", pluginJars,
                "--build-upon-default-config",
                "--base-path", projectDir.absolutePath,
            )
            when (mode) {
                DetektMode.Verify -> {
                    if (!isStrict && baselineFile != null && baselineFile.isFile) {
                        cliArgs += listOf("--baseline", baselineFile.absolutePath)
                    }
                }
                DetektMode.Format -> {
                    cliArgs += "--auto-correct"
                    if (!isStrict && baselineFile != null && baselineFile.isFile) {
                        cliArgs += listOf("--baseline", baselineFile.absolutePath)
                    }
                }
                DetektMode.Baseline -> {
                    val target = candidate.get().asFile
                    target.delete()
                    cliArgs += listOf("--create-baseline", "--baseline", target.absolutePath)
                }
            }
            args = cliArgs
        }
    }

    companion object {
        const val EXTENSION_NAME: String = "reaktorStyle"
        const val COPYBARA_TOKENS_FILE: String = ".copybara-forbidden-tokens"
        const val COPYBARA_TOKENS_PROPERTY: String = "dependeasy.copybaraForbiddenTokens"
        val PUBLIC_EXPORT_ROOTS: Set<String> = setOf("reaktor", "dependeasy")
        val STRICT_CANARY_MODULES: Set<String> = setOf("reaktor-exemplar", "reaktor-state", "reaktor-crypto")
    }
}

private fun resolveDefaultCopybaraTokens(project: Project): Provider<List<String>> {
    val rootDir = project.rootProject.layout.projectDirectory
    val localTokens = project.providers.fileContents(rootDir.file(StylePlugin.COPYBARA_TOKENS_FILE))
        .asText
        .orElse("")
    if (project.rootProject.name !in StylePlugin.PUBLIC_EXPORT_ROOTS) {
        return localTokens.map(::parseCopybaraForbiddenTokens)
    }
    val workspaceTokens = if (project.rootDir.parentFile != null) {
        project.providers.fileContents(rootDir.file("../${StylePlugin.COPYBARA_TOKENS_FILE}"))
            .asText
            .orElse("")
    } else {
        project.providers.provider { "" }
    }
    val propertyTokens = project.providers.gradleProperty(StylePlugin.COPYBARA_TOKENS_PROPERTY).orElse("")
    return localTokens
        .zip(workspaceTokens) { local, workspace -> "$local\n$workspace" }
        .zip(propertyTokens) { files, property -> parseCopybaraForbiddenTokens("$files\n$property") }
}

internal fun parseCopybaraForbiddenTokens(raw: String): List<String> = raw
    .lineSequence()
    .map { line -> line.substringBefore('#').trim() }
    .flatMap { line -> line.split(',').asSequence() }
    .map(String::trim)
    .filter(String::isNotEmpty)
    .distinct()
    .toList()

private fun discoverKotlinSourceRoots(srcDir: File): List<File> {
    if (!srcDir.isDirectory) return emptyList()
    return srcDir.listFiles()
        .orEmpty()
        .filter(File::isDirectory)
        .map { sourceSetDir -> sourceSetDir.resolve("kotlin") }
        .filter(File::isDirectory)
        .sortedBy(File::getAbsolutePath)
}
