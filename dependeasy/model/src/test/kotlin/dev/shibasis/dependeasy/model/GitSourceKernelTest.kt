package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.GitSourceKernel
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class GitSourceKernelTest {
    @TempDir lateinit var directory: File

    private fun git(arguments: List<String>): String {
        val process = ProcessBuilder(listOf("git") + arguments).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output.trim()
    }

    private fun repository(name: String, contents: String): File = directory.resolve(name).apply {
        mkdirs()
        git(Git.initialize(path))
        resolve("source").writeText(contents)
        git(listOf("-C", path, "add", "source"))
        git(listOf("-C", path, "-c", "user.name=Test", "-c", "user.email=test@localhost", "commit", "-qm", "seed"))
    }

    private fun spec(origin: File, revision: String, checkout: File) =
        KernelSpec.GitSource(origin.toPath().toUri().toASCIIString(), revision, checkout.path, ToolRef("git", "local"))

    @Test fun `pinned seed objects produce a clean independent checkout`() {
        val seed = repository("seed", "pinned")
        val revision = git(Git.revision(seed.path))
        seed.resolve("source").writeText("local edit")
        val checkout = directory.resolve("slot/.stash/reaktor/native/flatbuffers")
        val source = spec(directory.resolve("unreachable"), revision, checkout)
        GitSourceKernel.prepare(source, listOf(seed), ::git)
        assertEquals("pinned", checkout.resolve("source").readText())
        assertEquals(revision, git(Git.revision(checkout.path)))
        assertEquals("local edit", seed.resolve("source").readText())
        assertFalse(checkout.resolve(".git/objects/info/alternates").exists())
        checkout.resolve("source").writeText("slot edit")
        assertFailsWith<IllegalStateException> { GitSourceKernel.prepare(source, listOf(seed), ::git) }
        assertEquals("slot edit", checkout.resolve("source").readText())
    }

    @Test fun `an absent pin falls back to the declared origin`() {
        val seed = repository("old", "old")
        val origin = repository("origin", "wanted")
        val revision = git(Git.revision(origin.path))
        val checkout = directory.resolve("slot/.stash/sample/native/hermes")
        GitSourceKernel.prepare(spec(origin, revision, checkout), listOf(seed), ::git)
        assertEquals(revision, git(Git.revision(checkout.path)))
        assertEquals("wanted", checkout.resolve("source").readText())
    }
}
