package dev.shibasis.dependeasy.toolchain

import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.model.ToolHandle
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register

class ExportTools private constructor(private val project: Project) {
    private val host = project.toolPlatform()

    private fun install(name: String, version: String, url: String, checksum: String, binary: String, format: ToolArchive): InstalledTool {
        val directory = project.gradle.gradleUserHomeDir.resolve("dependeasy/tools/$name/$version/$host")
        val task = project.tasks.register<InstallTool>("${name}Setup") {
            group = "dependeasy"
            this.url.set(url); this.checksum.set(checksum); binaryName.set(binary); this.format.set(format)
            if (format != ToolArchive.RawFile) archiveEntry.set(binary)
            destination.set(directory)
        }
        BuildWorkspace.get(project).reference(project, task, OutputKind.GeneratedContract)
        return InstalledTool(ToolHandle(name, version), project.objects.fileProperty().fileValue(directory.resolve(binary)), task, project.provider { emptyMap() })
    }

    val copybara: InstalledTool by lazy {
        install("copybara", ToolchainVersions.Copybara,
            "https://github.com/google/copybara/releases/download/v${ToolchainVersions.Copybara}/copybara_deploy.jar",
            "50c3b0157770f3ae8e686be8beee59aec8ad5252d259cd277d6d2b8e18d1b066", "copybara_deploy.jar", ToolArchive.RawFile)
    }

    val gitleaks: InstalledTool by lazy {
        val release = mapOf(
            "darwin-arm64" to ("darwin_arm64" to "b40ab0ae55c505963e365f271a8d3846efbc170aa17f2607f13df610a9aeb6a5"),
            "linux-arm64" to ("linux_arm64" to "e4a487ee7ccd7d3a7f7ec08657610aa3606637dab924210b3aee62570fb4b080"),
            "linux-x64" to ("linux_x64" to "551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb"),
        )[host] ?: error("gitleaks ${ToolchainVersions.Gitleaks} is pinned for darwin-arm64, linux-arm64 and linux-x64, not $host")
        install("gitleaks", ToolchainVersions.Gitleaks,
            "https://github.com/gitleaks/gitleaks/releases/download/v${ToolchainVersions.Gitleaks}/gitleaks_${ToolchainVersions.Gitleaks}_${release.first}.tar.gz",
            release.second, "gitleaks", ToolArchive.TarGzip)
    }

    val filterRepo: InstalledTool by lazy {
        install("gitFilterRepo", ToolchainVersions.GitFilterRepo,
            "https://raw.githubusercontent.com/newren/git-filter-repo/v${ToolchainVersions.GitFilterRepo}/git-filter-repo",
            "67447413e273fc76809289111748870b6f6072f08b17efe94863a92d810b7d94", "git-filter-repo", ToolArchive.RawFile)
    }

    companion object {
        fun get(project: Project): ExportTools = project.rootProject.run {
            extensions.findByType(ExportTools::class.java) ?: ExportTools(this).also { extensions.add("dependeasyExportTools", it) }
        }
    }
}
