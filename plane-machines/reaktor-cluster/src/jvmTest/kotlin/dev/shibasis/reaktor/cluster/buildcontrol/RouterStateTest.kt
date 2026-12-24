package dev.shibasis.reaktor.cluster.build

import dev.shibasis.reaktor.cluster.SystemClusterCommands
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RouterStateTest {
    @Test fun aProductWorktreeIsRecognisedByItsOwnGitFile() = fixture { root, state ->
        val pair = root.parent.resolve("agents/pair")
        for (name in Products) {
            write(root.resolve("$name/source.kt"), name)
            commit(root.resolve(name), ".")
            git(root.resolve(name), "worktree", "add", "-q", "--detach", pair.resolve(name).toString())
        }
        register(state, "a".repeat(64), Products.map { root.resolve(it) to pair.resolve(it) })
        assertEquals("a".repeat(64), RouterState(state, root).worktree(pair, "bestbuds", SystemClusterCommands))
    }

    @Test fun aRootWorktreeIsRecognisedByItsTopAndACopyInsideTheRootIsNot() = fixture { root, state ->
        val roots = Products + "sibling"
        for (name in roots) write(root.resolve("$name/source.kt"), name)
        commit(root, *roots.toTypedArray())
        val top = root.parent.resolve("agents/pair/dev")
        git(root, "worktree", "add", "-q", "--detach", top.toString())
        register(state, "a".repeat(64), roots.map { root.resolve(it) to top.resolve(it) })
        val router = RouterState(state, root)
        assertEquals("a".repeat(64), router.worktree(top, "reaktor", SystemClusterCommands))
        assertNull(router.worktree(top, "sibling", SystemClusterCommands))
        val copy = root.resolve("tmp/copy/dev")
        for (name in Products) write(copy.resolve("$name/source.kt"), name)
        Files.delete(state.resolve("worktrees/${"a".repeat(64)}.json"))
        register(state, "b".repeat(64), Products.map { root.resolve(it) to copy.resolve(it) })
        assertNull(router.worktree(copy, "reaktor", SystemClusterCommands))
    }

    private fun register(state: Path, id: String, roots: List<Pair<Path, Path>>) = write(state.resolve("worktrees/$id.json"),
        roots.joinToString(",", """{"roots":[""", "]}") { (source, path) -> """{"source":"$source","path":"$path"}""" })

    private fun commit(directory: Path, vararg paths: String) {
        if (!Files.exists(directory.resolve(".git"))) git(directory, "init", "-q")
        git(directory, "add", *paths)
        git(directory, "-c", "user.name=Fixture", "-c", "user.email=fixture@localhost", "commit", "-qm", "fixture")
    }

    private fun git(directory: Path, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-C", directory.toString()) + arguments).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "git ${arguments.joinToString(" ")}: $output" }
    }

    private fun write(path: Path, text: String) { Files.createDirectories(path.parent); Files.writeString(path, text) }

    private fun fixture(block: (Path, Path) -> Unit) {
        val temp = Files.createTempDirectory("router-state-").toRealPath()
        try {
            val root = Files.createDirectories(temp.resolve("dev"))
            val state = Files.createDirectories(root.resolve(".remote-dev"))
            write(state.resolve("config.json"), """{"host":"fixture","remote_root":"/fixture","projects":["bestbuds","reaktor"]}""")
            block(root, state)
        } finally { temp.toFile().deleteTreeSafely(within = Path.of(System.getProperty("java.io.tmpdir")).toFile()) }
    }

    private companion object {
        val Products = listOf("bestbuds", "reaktor")
    }
}
