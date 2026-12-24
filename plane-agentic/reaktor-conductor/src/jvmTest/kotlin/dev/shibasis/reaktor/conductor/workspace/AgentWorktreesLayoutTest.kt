package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorktree
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktreeInput
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktrees
import dev.shibasis.reaktor.conductor.workspace.service.SourceCandidates
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentWorktreesLayoutTest {
    private val temporary = File(System.getProperty("java.io.tmpdir")).canonicalFile

    private fun git(directory: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", directory.path) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }

    private fun repository(folder: File) {
        git(folder, "init", "-q")
        git(folder, "config", "user.name", "Test"); git(folder, "config", "user.email", "test@localhost")
        git(folder, "add", "."); git(folder, "commit", "-qm", "base")
    }

    private fun <T> layout(single: Boolean, body: (dev: File, data: File) -> T): T {
        val dev = Files.createTempDirectory("reaktor-layout-").toFile().canonicalFile
        val data = Files.createTempDirectory("reaktor-layout-data-").toFile().canonicalFile
        try {
            listOf("bestbuds", "reaktor").forEach { product ->
                File(dev, "$product/source.txt").apply { parentFile.mkdirs(); writeText("base\n") }
                File(dev, "$product/other.txt").writeText("other\n")
                File(dev, "$product/agent/Source.kt").apply { parentFile.mkdirs(); writeText("tracked evidence\n") }
            }
            File(dev, "bestbuds/records/.archive-paths").apply { parentFile.mkdirs(); writeText("agent:agent-capture\n") }
            if (single) repository(dev) else listOf("bestbuds", "reaktor").forEach { repository(File(dev, it)) }
            return body(dev, data)
        } finally {
            data.deleteTreeSafely(within = temporary)
            dev.deleteTreeSafely(within = temporary)
        }
    }

    private data class Landing(val shown: List<String>, val changed: List<String>, val products: Set<String>, val commits: Int,
        val committed: List<String>, val live: List<String>, val dirty: String, val staged: String, val registered: Boolean, val removed: Boolean)

    private fun landing(single: Boolean) = layout(single) { dev, data ->
        val root = File(dev, "bestbuds")
        val framework = File(dev, "reaktor")
        File(dev, ".remote-dev").mkdir()
        File(dev, ".remote-dev/config.json").writeText("""{"projects":["bestbuds","reaktor"]}""")
        File(root, "other.txt").writeText("dirty other\n")
        val artifacts = LocalAgentArtifacts(File(data, "artifacts").toPath())
        val candidates = SourceCandidates(root, artifacts, listOf(root, framework))
        val store = AgentWorktrees(root, File(data, "worktrees").toPath(), artifacts)
        val tree = store.prepare("a".repeat(64), "builder") { candidates.capture() }
        val checkout = File(tree.roots.single { it.source == root.path }.path)
        val included = File(tree.roots.single { it.source == framework.path }.path)
        assertEquals(checkout.parentFile, included.parentFile, "the products stay siblings inside the worktree")
        val registry = File(dev, ".remote-dev/worktrees").listFiles()!!.single()
        val registered = ConductorJson.decodeFromString(AgentWorktree.serializer(), registry.readText()) == tree
        val shown = listOf(File(checkout, "agent").exists().toString(), File(checkout, "other.txt").readText(), File(included, "agent/Source.kt").readText())
        val captured = store.capture(tree.id)
        assertTrue(captured.complete && captured.changedFiles.isEmpty(), captured.toString())
        File(checkout, "source.txt").writeText("bestbuds work\n")
        File(included, "source.txt").writeText("reaktor work\n")
        val review = store.review(tree.id)
        assertTrue(review.conflicts.isEmpty(), review.conflicts.toString())
        val commits = store.land(tree.id, review.patchDigest, review.sourceRevision, "Land both products")
        assertEquals(git(root, "rev-parse", "HEAD").trim(), commits.getValue("bestbuds"))
        assertEquals(git(framework, "rev-parse", "HEAD").trim(), commits.getValue("reaktor"))
        val committed = listOf(git(root, "show", "HEAD:./source.txt"), git(framework, "show", "HEAD:./source.txt"), git(root, "show", "HEAD:./other.txt"))
        val live = listOf(File(root, "source.txt").readText(), File(framework, "source.txt").readText(), File(root, "other.txt").readText())
        val dirty = git(root, "diff", "--relative", "--name-only")
        val staged = git(root, "diff", "--cached", "--name-only")
        store.remove(tree.id)
        Landing(shown, review.changedFiles, commits.keys, commits.values.distinct().size, committed, live, dirty, staged, registered,
            !checkout.exists() && !included.exists() && File(dev, ".remote-dev/worktrees").listFiles()!!.isEmpty())
    }

    @Test fun bothLayoutsIsolateTheSameSourceAndLandOncePerRepository() {
        val separate = landing(single = false)
        val single = landing(single = true)
        assertEquals(listOf("false", "dirty other\n", "tracked evidence\n"), separate.shown)
        assertEquals(listOf("bestbuds/source.txt", "reaktor/source.txt"), separate.changed)
        assertEquals(setOf("bestbuds", "reaktor"), separate.products)
        assertEquals(listOf("bestbuds work\n", "reaktor work\n", "other\n"), separate.committed)
        assertEquals(listOf("bestbuds work\n", "reaktor work\n", "dirty other\n"), separate.live)
        assertEquals("other.txt\n", separate.dirty)
        assertEquals("", separate.staged)
        assertTrue(separate.registered && separate.removed)
        assertEquals(2, separate.commits, "two repositories land two commits")
        assertEquals(1, single.commits, "one repository lands one commit for both products")
        assertEquals(separate.copy(commits = 1), single)
    }

    @Test fun graphBaselinesAndIntegrationKeepOneRepositoryCommitPerProduct() {
        val answers = listOf(false, true).map { single ->
            layout(single) { dev, data ->
                val root = File(dev, "bestbuds")
                val artifacts = LocalAgentArtifacts(File(data, "artifacts").toPath())
                val store = AgentWorktrees(root, File(data, "worktrees").toPath(), artifacts)
                val base = store.freeze("G1")
                assertEquals(setOf(root.path), base.keys)
                assertEquals(base.getValue(root.path), git(root, "for-each-ref", "--format=%(objectname)", "refs/reaktor/graphs/").trim())
                val first = store.prepareFrom("run-one", "T1", base, emptyList())
                File(first.roots.single().path, "source.txt").writeText("task one\n")
                val second = store.prepareFrom("run-two", "T2", base, emptyList())
                File(second.roots.single().path, "other.txt").writeText("task two\n")
                val inputs = listOf(AgentWorktreeInput("T1", first.id, store.capture(first.id).id), AgentWorktreeInput("T2", second.id, store.capture(second.id).id))
                val merged = store.prepareFrom("run-merge", "merge", base, inputs)
                val checkout = File(merged.roots.single().path)
                val answer = listOf(File(checkout, "source.txt").readText(), File(checkout, "other.txt").readText(), File(checkout, "agent").exists().toString(),
                    File(checkout.parentFile, "reaktor").exists().toString(), merged.conflicts.toString(),
                    git(root, "for-each-ref", "--format=%(refname)", "refs/reaktor/candidates/").lines().count(String::isNotBlank).toString())
                answer
            }
        }
        assertEquals(listOf("task one\n", "task two\n", "false", "false", "[]", "2"), answers.first())
        assertEquals(answers.first(), answers.last(), "the root repository checks out only the product's scope")
    }

    @Test fun aWorktreeFromBeforeTheConversionKeepsItsStoreAndRefusesToLandInTheRoot() = layout(single = false) { dev, data ->
        val root = File(dev, "bestbuds")
        val framework = File(dev, "reaktor")
        val artifacts = LocalAgentArtifacts(File(data, "artifacts").toPath())
        val store = AgentWorktrees(root, File(data, "worktrees").toPath(), artifacts)
        val tree = store.prepare("c".repeat(64), "builder") { SourceCandidates(root, artifacts, listOf(root, framework)).capture() }
        File(tree.roots.single { it.source == root.path }.path, "source.txt").writeText("work from before\n")
        val backups = File(data, "backups").apply { mkdirs() }
        listOf(root, framework).forEach { product ->
            val backup = File(backups, "${product.name}.git")
            Files.move(File(product, ".git").toPath(), backup.toPath())
            git(data, "--git-dir=${backup.path}", "worktree", "repair", tree.roots.single { it.source == product.path }.path)
        }
        repository(dev)
        val head = git(dev, "rev-parse", "HEAD")
        assertContains(assertFailsWith<IllegalArgumentException> { store.review(tree.id) }.message.orEmpty(), "no longer the top of its own git repository")
        assertEquals(head, git(dev, "rev-parse", "HEAD"))
        assertEquals("base\n", File(root, "source.txt").readText())
        val snapshot = store.retainSnapshot(tree.id)
        assertEquals(1, git(data, "--git-dir=${File(backups, "bestbuds.git").path}", "for-each-ref", "refs/reaktor/abandoned/").lines().count(String::isNotBlank))
        assertEquals("", git(dev, "for-each-ref", "refs/reaktor/"))
        store.abandon(tree.id, snapshot)
        assertFalse(File(tree.roots.first().path).exists())
        assertEquals(1, git(data, "--git-dir=${File(backups, "bestbuds.git").path}", "for-each-ref", "refs/reaktor/abandoned/").lines().count(String::isNotBlank))
    }
}
