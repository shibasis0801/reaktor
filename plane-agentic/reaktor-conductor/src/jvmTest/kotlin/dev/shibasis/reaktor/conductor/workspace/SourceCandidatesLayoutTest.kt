package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktrees
import dev.shibasis.reaktor.conductor.workspace.service.SourceCandidates
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceCandidatesLayoutTest {
    private fun git(directory: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", directory.path) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }

    private data class Answers(val manifest: Map<String, String>, val changed: Set<String>, val sourceDigest: String, val diff: String, val scoped: String)

    private fun answers(single: Boolean): Answers {
        val dev = Files.createTempDirectory("reaktor-layout-").toFile().canonicalFile
        try {
            listOf("bestbuds", "reaktor").forEach { product ->
                File(dev, "$product/source.txt").apply { parentFile.mkdirs(); writeText("base\n") }
                File(dev, "$product/gone.txt").writeText("gone\n")
                File(dev, "$product/old.txt").writeText("old\n")
                File(dev, "$product/agent/Source.kt").apply { parentFile.mkdirs(); writeText("tracked evidence\n") }
            }
            val records = mapOf(
                "records/agent-capture-20261007/Capture.kt" to "archived agent capture",
                "records/benchmark-20261028/render.png" to "archived render",
                "records/benchmark-20261028/README.md" to "archived report text",
                "records/reference/figure.png" to "paper figure",
            )
            val root = File(dev, "bestbuds")
            records.forEach { (path, contents) -> File(root, path).apply { parentFile.mkdirs(); writeText(contents) } }
            File(root, "records/.archive-paths").writeText("agent:agent-capture-20261007\nreport:benchmark-20261028\n")
            (if (single) listOf(dev) else listOf(File(dev, "bestbuds"), File(dev, "reaktor"))).forEach { repository ->
                git(repository, "init", "-q")
                git(repository, "config", "user.name", "Test"); git(repository, "config", "user.email", "test@localhost")
                git(repository, "add", "."); git(repository, "commit", "-qm", "base")
            }
            records.forEach { (path, contents) -> File(root, path).writeText("Changed " + contents) }
            File(root, "source.txt").writeText("staged source\n")
            git(root, "add", "source.txt")
            File(root, "source.txt").writeText("dirty authored source\n")
            File(root, "new.kt").writeText("new authored source\n")
            File(root, "gone.txt").delete()
            git(root, "mv", "old.txt", "renamed.txt")
            File(root, "agent/Source.kt").writeText("changed evidence\n")
            File(dev, "reaktor/source.txt").writeText("framework edit\n")
            val artifacts = LocalAgentArtifacts(File(dev, "artifacts").toPath())
            val candidates = SourceCandidates(root, artifacts)
            val captured = candidates.capture()
            assertTrue(captured.complete, captured.notices.toString())
            return Answers(candidates.dirtyManifest().entries, captured.changedFiles.toSet(), captured.sourceDigest,
                captured.diff?.let(artifacts::text).orEmpty(), candidates.diffOf(listOf("source.txt", "new.kt", "agent/Source.kt") + records.keys).text)
        } finally {
            dev.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")).canonicalFile)
        }
    }

    @Test fun sharedServiceChangesContributeToTheDigestAndSurviveWorktreeIsolation() {
        val workspace = Files.createTempDirectory("shared-service-source-").toFile().canonicalFile
        try {
            val product = workspace.resolve("product").apply { mkdir() }
            git(workspace, "init", "-q")
            git(workspace, "config", "user.name", "Test")
            git(workspace, "config", "user.email", "test@localhost")
            workspace.resolve(".dependeasy-ownership.json").writeText("""{
                "privateBuilds":["product"],"locations":{"product":{
                    "project/endpoint":["services/endpoint"],"worker/docs":["services/docs"],
                    "worker/events":["services/events"],"worker/metrics":["services/metrics"]
                }}
            }""")
            product.resolve("root.txt").writeText("owner")
            val files = listOf("endpoint/build.gradle.kts", "docs/wrangler.json", "events/wrangler.json", "metrics/wrangler.json")
                .map { workspace.resolve("services/$it").apply { parentFile.mkdirs(); writeText("base") } }
            git(workspace, "add", ".")
            git(workspace, "commit", "-qm", "source")
            val artifacts = LocalAgentArtifacts(workspace.resolve("artifacts").toPath())
            val candidates = SourceCandidates(product, artifacts)
            var digest = candidates.capture().sourceDigest
            files.forEach { file ->
                file.writeText("edited")
                val revised = candidates.capture()
                assertTrue(revised.complete, revised.notices.toString())
                assertTrue(revised.sourceDigest != digest)
                assertTrue("../" + file.relativeTo(workspace).invariantSeparatorsPath in revised.changedFiles)
                digest = revised.sourceDigest
            }
            val worktrees = AgentWorktrees(product, workspace.resolve("isolated").toPath(), artifacts)
            val isolated = worktrees.prepare("source", "test")
            val services = File(isolated.roots.single { File(it.source).name == "services" }.path)
            files.forEach { assertEquals("edited", services.resolve(it.relativeTo(workspace.resolve("services"))).readText()) }
            worktrees.remove(isolated.id)
        } finally {
            workspace.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")).canonicalFile)
        }
    }

    @Test fun aProductInOneRootRepositoryRecordsTheSameEditsAsItsOwnRepository() {
        val separate = answers(single = false)
        val single = answers(single = true)
        assertEquals(setOf("source.txt", "new.kt", "gone.txt", "renamed.txt",
            "records/benchmark-20261028/README.md", "records/reference/figure.png"), separate.manifest.keys)
        assertEquals("absent", separate.manifest.getValue("gone.txt"))
        assertEquals(separate.manifest, single.manifest, "the dirty manifest keeps product paths and reads the real files")
        assertTrue(separate.changed.containsAll(listOf("source.txt", "new.kt", "gone.txt", "renamed.txt")), separate.changed.toString())
        assertTrue(separate.changed.none { it.startsWith("agent/") || it.startsWith("bestbuds/") || it.startsWith("reaktor/") }, separate.changed.toString())
        assertEquals(separate.changed, single.changed)
        assertEquals(separate.sourceDigest, single.sourceDigest)
        assertTrue("a/source.txt" in separate.diff && "dirty authored source" in separate.diff, separate.diff)
        assertFalse("framework edit" in single.diff || "changed evidence" in single.diff, single.diff)
        assertEquals(separate.diff, single.diff, "diff paths are product paths in both layouts")
        assertTrue("dirty authored source" in separate.scoped && "new authored source" in separate.scoped, separate.scoped)
        assertFalse("evidence" in separate.scoped, separate.scoped)
        assertTrue("Changed paper figure" in single.scoped && "Changed archived report text" in single.scoped, single.scoped)
        assertFalse("archived agent capture" in single.scoped || "archived render" in single.scoped, single.scoped)
        assertEquals(separate.scoped, single.scoped)
    }
}
