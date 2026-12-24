package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.export.ExportApplyTask
import dev.shibasis.dependeasy.export.ExportPlanTask
import dev.shibasis.dependeasy.export.ExportTask
import dev.shibasis.dependeasy.export.exports
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.web.ExportAllowance
import dev.shibasis.dependeasy.model.web.ExportCarry
import dev.shibasis.dependeasy.model.web.ExportCut
import dev.shibasis.dependeasy.model.web.ExportDeclaration
import dev.shibasis.dependeasy.model.web.ExportFirst
import dev.shibasis.dependeasy.model.web.ExportKernel
import dev.shibasis.dependeasy.model.web.ExportMarker
import dev.shibasis.dependeasy.model.web.ExportModule
import dev.shibasis.dependeasy.model.web.ExportRewrite
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.planes.Visibility
import dev.shibasis.dependeasy.toolchain.toolPlatform
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ExportsTest {
    @TempDir lateinit var directory: File

    private val table = PlaneTable("fixture", "dev.fixture", listOf(
        Placement("core", Plane.Origin, Visibility.Public, Stage.Stable),
        Placement("closed", Plane.Data, Visibility.Private, Stage.Stable)))

    private fun root() = ProjectBuilder.builder().withProjectDir(directory.canonicalFile.resolve("root").apply { mkdirs() })
        .withGradleUserHomeDir(directory.canonicalFile.resolve("home")).build()

    @Test fun `each export repository gets its plan, apply, cut and import tasks and one declaration`() {
        val root = root()
        assumeTrue(root.toolPlatform() in setOf("darwin-arm64", "linux-arm64", "linux-x64"))
        root.exports {
            repository("reaktor", "https://example.com/reaktor.git") {
                source("reaktor")
                modules(table)
                files("README.md", "gradle/")
                exclude("**/.claude/", "plans/")
                submodules()
                carry("dependeasy")
                rewrite(
                    "link:../dependeasy/javascript",
                    "link:./dependeasy/javascript",
                    "package.json",
                    "pnpm-lock.yaml",
                )
                author("Owner <owner@example.com>")
                firstExport(lastRev = "a".repeat(40))
                marker("private-host", "build-box\\.internal")
                allow("core/A.kt", "marker:home-path", "b".repeat(64))
            }
            repository("dependeasy", "https://example.com/dependeasy.git") {
                source("dependeasy")
                author("Owner <owner@example.com>")
                startFrom(filterRepoCut = true, formerPaths = listOf("reaktor/dependeasy"))
            }
            imports { pullRequests("reaktor") }
        }
        assertEquals(setOf("exportPlanReaktor", "exportApplyReaktor", "importPullRequestReaktor", "exportPlanDependeasy", "exportApplyDependeasy",
            "exportCutDependeasy"), root.tasks.filter { it.group == "export" }.map { it.name }.toSet())
        val plan = root.tasks.getByName("exportPlanReaktor") as ExportPlanTask
        assertEquals(ExportDeclaration("reaktor", "https://example.com/reaktor.git", "reaktor", "Owner <owner@example.com>", placed = true,
            modules = listOf(ExportModule("core", listOf("core", "plane-origin/core"))), privateModules = listOf(ExportModule("closed", listOf("closed", "plane-data/closed"))),
            containers = ExportKernel.Containers, files = listOf("README.md", "gradle/"), excludes = listOf("**/.claude/", "plans/"), submodules = ".gitmodules",
            carries = listOf(ExportCarry("dependeasy", "dependeasy")),
            rewrites = listOf(
                ExportRewrite(
                    "link:../dependeasy/javascript",
                    "link:./dependeasy/javascript",
                    listOf("package.json", "pnpm-lock.yaml"),
                ),
            ),
            markers = ExportKernel.DefaultMarkers + ExportMarker("private-host", "build-box\\.internal"),
            allowances = listOf(ExportAllowance("core/A.kt", "marker:home-path", "b".repeat(64))), first = ExportFirst("a".repeat(40))),
            BuildModelReader.json.decodeFromString<ExportDeclaration>(plan.declaration.get()))
        assertEquals(root.projectDir, plan.rootDirectory.get().asFile)
        assertEquals(setOf("copybaraSetup", "gitleaksSetup"), plan.taskDependencies.getDependencies(plan).map { it.name }.toSet())
        val cut = root.tasks.getByName("exportCutDependeasy") as ExportTask
        assertEquals(setOf("gitFilterRepoSetup"), cut.taskDependencies.getDependencies(cut).map { it.name }.toSet())
        val dependeasy = BuildModelReader.json.decodeFromString<ExportDeclaration>(cut.declaration.get())
        assertEquals(ExportCut(listOf("reaktor/dependeasy")), dependeasy.cut)
        assertFalse(dependeasy.placed)
        val apply = root.tasks.getByName("exportApplyReaktor") as ExportApplyTask
        assertEquals(Effect.Deploy, apply.kernelEffect)
        assertEquals(emptySet(), apply.taskDependencies.getDependencies(apply).map { it.name }.toSet())
        assertEquals(null, apply.plan.orNull)
        val pullRequests = root.tasks.getByName("importPullRequestReaktor")
        assertEquals(setOf("gitleaksSetup"), pullRequests.taskDependencies.getDependencies(pullRequests).map { it.name }.toSet())
    }

    @Test fun `declarations that could leak or never build are refused while configuring`() {
        val root = root()
        assertContains(assertFailsWith<IllegalArgumentException> {
            ProjectBuilder.builder().withParent(root).withName("child").build().exports { }
        }.message.orEmpty(), "root project")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { source("reaktor") } }
        }.message.orEmpty(), "author")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { source("../outside") } }
        }.message.orEmpty(), "relative path")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { marker("split", "a==>b") } }
        }.message.orEmpty(), "==>")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { files("a/b/c") } }
        }.message.orEmpty(), "top-level")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { rewrite("", "b", "package.json") } }
        }.message.orEmpty(), "non-empty")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { rewrite("same", "same", "package.json") } }
        }.message.orEmpty(), "different")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { rewrite("a\${x}", "b", "package.json") } }
        }.message.orEmpty(), "template")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { rewrite("a", "b") } }
        }.message.orEmpty(), "at least one")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { rewrite("a", "b", "../package.json") } }
        }.message.orEmpty(), "relative path")
        assertContains(assertFailsWith<IllegalArgumentException> {
            root.exports { repository("reaktor", "u") { source("reaktor"); author("Owner <o@example.com>") }; imports { pullRequests("consumer") } }
        }.message.orEmpty(), "consumer")
        assertEquals(emptyList(), root.tasks.filter { it.group == "export" })
    }
}
