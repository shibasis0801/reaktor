package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.service.AgentServiceHost
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceRoots
import dev.shibasis.reaktor.conductor.workspace.service.HostedWorkspace
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class AgentWorkspaceRootsTest {
    private val starts = listOf("bestbuds/modules/kernel/src", "bestbuds", "reaktor/reaktor-conductor/src/jvmMain", "manna/app", "gymbuddy/app",
        "manna/.claude/worktrees/atlas/app", "tmp/reaktor-plus", ".")

    @Test fun separateRepositoriesAndOneRootRepositoryFindTheSameWorkspaceForEveryFolder() {
        val expected = mapOf(
            "bestbuds/modules/kernel/src" to "bestbuds",
            "bestbuds" to "bestbuds",
            "reaktor/reaktor-conductor/src/jvmMain" to "reaktor",
            "manna/app" to "manna",
            "gymbuddy/app" to "gymbuddy",
            "manna/.claude/worktrees/atlas/app" to "manna/.claude/worktrees/atlas",
            "tmp/reaktor-plus" to ".",
            "." to ".",
        )
        assertEquals(expected, answers(single = false, hosted = true), "separate repositories")
        assertEquals(expected, answers(single = true, hosted = true), "one root repository")
    }

    @Test fun withoutTheHostTheReaktorMarkerStillFindsEachProductInOneRootRepository() {
        val separate = answers(single = false, hosted = false)
        val single = answers(single = true, hosted = false)
        listOf("bestbuds/modules/kernel/src" to "bestbuds", "reaktor/reaktor-conductor/src/jvmMain" to "reaktor", "gymbuddy/app" to "gymbuddy",
            "manna/.claude/worktrees/atlas/app" to "manna/.claude/worktrees/atlas").forEach { (start, product) ->
            assertEquals(product, separate[start], "separate repositories: $start")
            assertEquals(product, single[start], "one root repository: $start")
        }
        assertEquals("manna", separate["manna/app"])
        assertEquals(".", single["manna/app"], "an unmarked folder the host does not serve belongs to the root repository")
        assertEquals(null, separate["tmp/reaktor-plus"])
        assertEquals(".", single["tmp/reaktor-plus"])
    }

    private fun answers(single: Boolean, hosted: Boolean): Map<String, String?> {
        val home = Files.createTempDirectory("roots-home").toFile()
        try {
            val dev = File(home, "dev")
            listOf("bestbuds", "reaktor", "manna", "gymbuddy").forEach { product ->
                File(dev, product).mkdirs()
                if (!single) File(dev, "$product/.git").mkdirs()
            }
            if (single) File(dev, ".git").mkdirs()
            listOf("bestbuds", "reaktor", "gymbuddy").forEach { File(dev, "$it/.reaktor").mkdirs() }
            File(dev, "manna/.claude/worktrees/atlas").apply { mkdirs(); File(this, ".git").writeText("gitdir: elsewhere\n") }
            starts.forEach { File(dev, it).mkdirs() }
            if (hosted) {
                val registry = AgentServiceHost.directory(home).resolve("workspaces.json").toFile().apply { parentFile.mkdirs() }
                registry.writeText(ConductorJson.encodeToString(ListSerializer(HostedWorkspace.serializer()),
                    listOf(".", "bestbuds", "reaktor", "manna").map { HostedWorkspace(File(dev, it).canonicalPath) }))
            }
            val base = dev.canonicalFile
            return starts.associateWith { start ->
                AgentWorkspaceRoots.enclosing(File(dev, start), home)?.relativeTo(base)?.invariantSeparatorsPath?.ifEmpty { "." }
            }
        } finally {
            home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
