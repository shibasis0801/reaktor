package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.WorkspaceScratch
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkspaceScratchTest {
    @Test fun picksExistingStashAndPreservesReadsOfLegacyOutputs() = fixture { root, stash ->
        val legacy = root.resolve("tmp/runner")
        assertEquals(legacy, WorkspaceScratch.file(root, "runner"))
        legacy.parentFile.mkdirs()
        legacy.writeText("synthetic")
        stash.mkdirs()
        val current = stash.resolve("runner")
        assertEquals(current, WorkspaceScratch.file(root, "runner"))
        assertEquals(legacy, WorkspaceScratch.existing(root, "runner"))
        current.writeText("synthetic")
        assertEquals(current, WorkspaceScratch.existing(root, "runner"))
    }

    @Test fun activationSelectsStashBeforeItExists() = fixture("scratch-output") { root, stash ->
        assertEquals(stash.resolve("runner"), WorkspaceScratch.file(root, "runner"))
    }

    @Test fun refusesTraversalAndSymbolicLinks() = fixture { root, stash ->
        assertFailsWith<IllegalArgumentException> { WorkspaceScratch.file(root, "../elsewhere") }
        stash.mkdirs()
        val target = stash.resolve("target").apply { mkdirs() }
        Files.createSymbolicLink(stash.resolve("runner").toPath(), target.toPath())
        assertFailsWith<IllegalArgumentException> { WorkspaceScratch.file(root, "runner/new") }
    }

    private fun fixture(role: String = "scratch", exercise: (File, File) -> Unit) {
        val repository = createTempDirectory("scratch-layout").toFile().canonicalFile
        try {
            repository.resolve(".git").mkdir()
            val root = repository.resolve("operator").apply { mkdir() }
            repository.resolve(".dependeasy-ownership.json").writeText(
                """{"privateBuilds":["operator"],"locations":{"operator":{"$role":[".stash/operator/tmp"]}}}"""
            )
            exercise(root, repository.resolve(".stash/operator/tmp"))
        } finally {
            repository.deleteRecursively()
        }
    }
}
