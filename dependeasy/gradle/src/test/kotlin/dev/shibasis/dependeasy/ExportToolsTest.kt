package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.ToolHandle
import dev.shibasis.dependeasy.toolchain.ExportTools
import dev.shibasis.dependeasy.toolchain.InstalledTool
import dev.shibasis.dependeasy.toolchain.ToolArchive
import dev.shibasis.dependeasy.toolchain.toolPlatform
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class ExportToolsTest {
    @TempDir lateinit var directory: File

    private val gitleaksReleases = mapOf(
        "darwin-arm64" to ("darwin_arm64" to "b40ab0ae55c505963e365f271a8d3846efbc170aa17f2607f13df610a9aeb6a5"),
        "linux-arm64" to ("linux_arm64" to "e4a487ee7ccd7d3a7f7ec08657610aa3606637dab924210b3aee62570fb4b080"),
        "linux-x64" to ("linux_x64" to "551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb"),
    )

    @Test fun `export tools are the reviewed releases, cached once per version and host`() {
        val home = directory.canonicalFile.resolve("home")
        val root = ProjectBuilder.builder().withProjectDir(directory.canonicalFile.resolve("root").apply { mkdirs() }).withGradleUserHomeDir(home).build()
        val child = ProjectBuilder.builder().withParent(root).withName("child").build()
        val host = root.toolPlatform()
        val tools = ExportTools.get(child)
        assertSame(tools, ExportTools.get(root))

        fun pinned(tool: InstalledTool, name: String, version: String, url: String, checksum: String, binary: String, format: ToolArchive) {
            val cache = home.resolve("dependeasy/tools/$name/$version/$host")
            val installation = tool.installation.get()
            assertEquals("${name}Setup", installation.name)
            assertSame(root, installation.project)
            assertEquals(url, installation.url.get())
            assertEquals(checksum, installation.checksum.get())
            assertEquals(format, installation.format.get())
            assertEquals(binary, installation.binaryName.get())
            assertEquals(if (format == ToolArchive.RawFile) null else binary, installation.archiveEntry.orNull)
            assertEquals(cache, installation.destination.get().asFile)
            assertEquals(cache.resolve(binary), tool.executable.get().asFile)
            assertEquals(ToolHandle(name, version), tool.handle)
        }

        pinned(tools.copybara, "copybara", "20261116",
            "https://github.com/google/copybara/releases/download/v20261116/copybara_deploy.jar",
            "50c3b0157770f3ae8e686be8beee59aec8ad5252d259cd277d6d2b8e18d1b066", "copybara_deploy.jar", ToolArchive.RawFile)
        pinned(tools.filterRepo, "gitFilterRepo", "2.47.0",
            "https://raw.githubusercontent.com/newren/git-filter-repo/v2.47.0/git-filter-repo",
            "67447413e273fc76809289111748870b6f6072f08b17efe94863a92d810b7d94", "git-filter-repo", ToolArchive.RawFile)
        val release = gitleaksReleases[host]
        if (release == null) {
            assertContains(assertFailsWith<IllegalStateException> { tools.gitleaks }.message.orEmpty(), "not $host")
        } else {
            pinned(tools.gitleaks, "gitleaks", "8.30.1",
                "https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_${release.first}.tar.gz",
                release.second, "gitleaks", ToolArchive.TarGzip)
        }
    }
}
