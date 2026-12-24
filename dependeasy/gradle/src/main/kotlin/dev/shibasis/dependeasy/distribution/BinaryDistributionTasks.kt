package dev.shibasis.dependeasy.distribution

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.HostPlatform
import dev.shibasis.dependeasy.model.workspace.BinaryDistributionKernel
import dev.shibasis.dependeasy.model.workspace.BinaryDistributionSpec
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.process.ProcessTask
import kotlinx.serialization.encodeToString
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@DisableCachingByDefault(because = "Syncs mutable local product build outputs into the workspace binary directory")
abstract class SyncBinariesTask : ProcessTask() {
    @get:Input abstract val specification: Property<String>
    @get:OutputFile abstract val reportFile: RegularFileProperty

    init {
        group = "distribution"
        description = "Sync locally built runnable product binaries into the workspace binaries directory"
        executable.convention("java")
        toolVersion.convention("jvm-runtime")
        executionEffect.convention(Effect.Build)
        executionPlatform.convention(HostPlatform.Portable)
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val root = workingDirectory.get().asFile
        val spec = BuildModelReader.json.decodeFromString<BinaryDistributionSpec>(specification.get())
        val report = BinaryDistributionKernel.sync(root, spec)
        reportFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(BuildModelReader.json.encodeToString(report) + "\n")
        }
        report.synced.forEach { entry ->
            logger.lifecycle("  ✓ {} ({} bytes)", entry.targetPath, entry.bytes)
        }
        if (report.skippedSources.isNotEmpty()) {
            logger.lifecycle("  Skipped {} missing source path(s)", report.skippedSources.size)
        }
        logger.lifecycle("Synced {} artifact(s) into {}/", report.synced.size, report.outputDirectory)
    }
}

@DisableCachingByDefault(because = "Publishes runnable product binaries to a remote GitHub Release")
abstract class PublishBinariesTask : ProcessTask() {
    @get:Input abstract val specification: Property<String>
    @get:Input abstract val syncFirst: Property<Boolean>
    @get:Input abstract val stageOnly: Property<Boolean>
    @get:Input @get:Optional abstract val releaseTag: Property<String>
    @get:Input @get:Optional abstract val releaseRepository: Property<String>
    @get:Input abstract val deployAction: Property<String>
    @get:Input @get:Optional abstract val protocolAction: Property<String>
    @get:OutputFile abstract val manifestReportFile: RegularFileProperty

    @Option(option = "sync", description = "Sync product build outputs before staging and publishing")
    fun syncOption(enabled: Boolean) { syncFirst.set(enabled) }

    @Option(option = "stage-only", description = "Stage archives, checksums, and manifest without uploading to GitHub")
    fun stageOnlyOption(enabled: Boolean) { stageOnly.set(enabled) }

    @Option(option = "tag", description = "Override the target GitHub Release tag (default from workspace declaration)")
    fun tagOption(value: String) { releaseTag.set(value) }

    @Option(option = "repo", description = "Override the target GitHub repository in owner/repo format")
    fun repoOption(value: String) { releaseRepository.set(value) }

    @Option(option = "deploy-action", description = "apply (publish to GitHub Releases) or plan (dry-run stage only)")
    fun deployActionOption(value: String) {
        require(value in setOf("apply", "plan")) { "deploy-action accepts only 'apply' or 'plan': $value" }
        deployAction.set(value)
    }

    init {
        group = "distribution"
        description = "Stage and publish runnable product binaries to GitHub Releases with SHA-256 checksums and manifest"
        executable.convention("gh")
        toolVersion.convention("host-provided (unversioned)")
        executionEffect.convention(Effect.Deploy)
        executionPlatform.convention(HostPlatform.Portable)
        syncFirst.convention(project.providers.gradleProperty("dependeasy.binaries.sync").map(String::toBoolean).orElse(false))
        stageOnly.convention(project.providers.gradleProperty("dependeasy.binaries.stageOnly").map(String::toBoolean).orElse(false))
        releaseTag.convention(project.providers.gradleProperty("dependeasy.binaries.tag"))
        releaseRepository.convention(project.providers.gradleProperty("dependeasy.binaries.repo"))
        deployAction.convention("apply")
        protocolAction.convention(project.providers.gradleProperty(GradleProtocol.DeployActionOption))
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val root = workingDirectory.get().asFile
        val spec = BuildModelReader.json.decodeFromString<BinaryDistributionSpec>(specification.get())
        if (syncFirst.get()) {
            val synced = BinaryDistributionKernel.sync(root, spec)
            logger.lifecycle("Synced {} artifact(s) into {}/ before release staging", synced.synced.size, synced.outputDirectory)
        }

        val planOnly = stageOnly.get() || deployAction.get() == "plan" || protocolAction.orNull == "plan"
        val ghExecutable = executable.get()
        if (!planOnly) verifyGhAuth(root, ghExecutable)

        val stageDir = Files.createTempDirectory("dependeasy-binaries-release-").toFile()
        try {
            val commitSha = gitOutput(root, "rev-parse", "HEAD") ?: "unknown"
            val branch = gitOutput(root, "rev-parse", "--abbrev-ref", "HEAD") ?: "unknown"
            val publishedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC).toInstant())
            val staged = BinaryDistributionKernel.stageRelease(
                root = root,
                spec = spec,
                stageDirectory = stageDir,
                commitSha = commitSha,
                branch = branch,
                publishedAtUtc = publishedAt,
                repositoryOverride = releaseRepository.orNull,
                tagOverride = releaseTag.orNull,
            )

            manifestReportFile.get().asFile.apply {
                parentFile.mkdirs()
                writeText(File(staged.manifestFile).readText())
            }
            staged.manifest.assets.forEach { asset ->
                logger.lifecycle("  + {} ({} bytes, sha256={})", asset.name, asset.bytes, asset.sha256.take(12))
            }

            val repo = staged.manifest.repo
            val tag = staged.manifest.tag
            if (planOnly) {
                logger.lifecycle("[dry-run] Staged {} asset(s) for https://github.com/{}/releases/tag/{}",
                    staged.stagedFiles.size, repo, tag)
                logger.lifecycle("[dry-run] Manifest written to {}", manifestReportFile.get().asFile.path)
                return
            }

            val releaseExists = runGhExitCode(root, ghExecutable, BinaryDistributionKernel.releaseViewCommand(repo, tag)) == 0
            val commands = BinaryDistributionKernel.publishCommands(
                repo = repo,
                tag = tag,
                commitSha = commitSha,
                notesFile = File(staged.notesFile),
                assets = staged.stagedFiles.map(::File),
                releaseExists = releaseExists,
            )
            commands.forEach { command ->
                execOperations.exec {
                    workingDir = root
                    executable = ghExecutable
                    args(command)
                }.assertNormalExitValue()
            }
            logger.lifecycle("Published {} asset(s) to https://github.com/{}/releases/tag/{}",
                staged.stagedFiles.size, repo, tag)
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun verifyGhAuth(root: File, ghExecutable: String) {
        val status = runGhExitCode(root, ghExecutable, listOf("auth", "status"))
        if (status != 0) {
            throw GradleException(
                "GitHub CLI ($ghExecutable) is not authenticated. Run `gh auth refresh -h github.com` (or `gh auth login -h github.com`) and retry.",
            )
        }
    }

    private fun runGhExitCode(root: File, ghExecutable: String, arguments: List<String>): Int =
        execOperations.exec {
            workingDir = root
            executable = ghExecutable
            args(arguments)
            isIgnoreExitValue = true
            standardOutput = ByteArrayOutputStream()
            errorOutput = ByteArrayOutputStream()
        }.exitValue

    private fun gitOutput(root: File, vararg arguments: String): String? {
        val output = ByteArrayOutputStream()
        val result = execOperations.exec {
            workingDir = root
            executable = "git"
            args(arguments.toList())
            isIgnoreExitValue = true
            standardOutput = output
            errorOutput = ByteArrayOutputStream()
        }
        return if (result.exitValue == 0) output.toString(Charsets.UTF_8).trim().ifBlank { null } else null
    }
}

@DisableCachingByDefault(because = "Downloads latest release artifacts from GitHub Releases into the workspace")
abstract class DownloadBinariesTask : ProcessTask() {
    @get:Input abstract val specification: Property<String>
    @get:Input @get:Optional abstract val releaseTag: Property<String>
    @get:Input @get:Optional abstract val releaseRepository: Property<String>
    @get:OutputFile abstract val reportFile: RegularFileProperty

    @Option(option = "tag", description = "Override the source GitHub Release tag (default from workspace declaration)")
    fun tagOption(value: String) { releaseTag.set(value) }

    @Option(option = "repo", description = "Override the source GitHub repository in owner/repo format")
    fun repoOption(value: String) { releaseRepository.set(value) }

    init {
        group = "distribution"
        description = "Download latest runnable product binaries from GitHub Releases, verify SHA-256 checksums, and restore local layout"
        executable.convention("gh")
        toolVersion.convention("host-provided (unversioned)")
        executionEffect.convention(Effect.Build)
        executionPlatform.convention(HostPlatform.Portable)
        releaseTag.convention(project.providers.gradleProperty("dependeasy.binaries.tag"))
        releaseRepository.convention(project.providers.gradleProperty("dependeasy.binaries.repo"))
        outputs.upToDateWhen { false }
    }

    override fun executeKernel() {
        val root = workingDirectory.get().asFile
        val spec = BuildModelReader.json.decodeFromString<BinaryDistributionSpec>(specification.get())
        val repo = releaseRepository.orNull?.takeIf(String::isNotBlank) ?: spec.repository
        val tag = releaseTag.orNull?.takeIf(String::isNotBlank) ?: spec.tag
        val ghExecutable = executable.get()

        val stageDir = Files.createTempDirectory("dependeasy-binaries-download-").toFile()
        try {
            execOperations.exec {
                workingDir = root
                executable = ghExecutable
                args(BinaryDistributionKernel.downloadCommand(repo, tag, stageDir))
            }.assertNormalExitValue()

            val report = BinaryDistributionKernel.verifyAndRestore(stageDir, root, spec)
            reportFile.get().asFile.apply {
                parentFile.mkdirs()
                writeText(BuildModelReader.json.encodeToString(report) + "\n")
            }
            report.restoredPaths.forEach { path -> logger.lifecycle("  ✓ {}", path) }
            logger.lifecycle("Restored {} path(s) ({} checksums verified) into {}/",
                report.restoredPaths.size, report.verifiedChecksums, report.outputDirectory)
        } finally {
            stageDir.deleteRecursively()
        }
    }
}
