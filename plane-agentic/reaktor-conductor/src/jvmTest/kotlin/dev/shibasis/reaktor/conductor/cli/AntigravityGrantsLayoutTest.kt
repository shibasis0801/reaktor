package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AntigravityGrantsLayoutTest {
    private val products = listOf("bestbuds", "reaktor")

    private fun git(directory: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", directory.path) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
    }

    private fun <T> layout(single: Boolean, body: (File) -> T): T {
        val dev = Files.createTempDirectory("grants-layout-").toFile().canonicalFile
        try {
            products.forEach { File(dev, "$it/gradlew").apply { parentFile.mkdirs(); writeText("#!/bin/sh\n"); setExecutable(true) } }
            if (single) git(dev, "init", "-q") else products.forEach { git(File(dev, it), "init", "-q") }
            return body(File(dev, "bestbuds"))
        } finally {
            dev.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")).canonicalFile)
        }
    }

    @Test fun aProductInOneRootRepositoryReadsOnlyItsOwnFolderAndGetsNoGitAddRule() {
        val agy = Files.createTempFile("fake-agy", ".sh").toFile().apply {
            writeText("#!/bin/sh\n" + listOf("git status", "git diff", "git log").joinToString("\n") { "printf 'shared\\tallow\\tcommand($it)\\n'" } + "\n")
            setExecutable(true)
            deleteOnExit()
        }
        val (separate, single) = listOf(false, true).map { shared ->
            layout(shared) { product -> AntigravityGrants.expectedFor(product, writes = true) to AntigravityGrants.advisory(product, writes = true, binary = agy.path).orEmpty() }
        }
        assertEquals(listOf("git status", "git diff", "git log", "git add", "./gradlew"), separate.first)
        assertEquals(listOf("git status --short -- .", "git diff -- .", "git log -- .", "./gradlew"), single.first)
        assertTrue("command(git add), command(./gradlew)" in separate.second && "shares one Git index" !in separate.second, separate.second)
        assertTrue("rule for: ./gradlew." in single.second && "shares one Git index" in single.second, single.second)
    }
}
