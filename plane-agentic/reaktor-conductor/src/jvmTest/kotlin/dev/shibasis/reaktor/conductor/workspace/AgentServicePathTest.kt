package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.service.agentServicePath
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class AgentServicePathTest {
    @Test fun finderLaunchesCanDiscoverNvmWithoutSourcingShellProfiles() {
        val home = Files.createTempDirectory("agent-path").toFile()
        try {
            val bin = File(home, ".nvm/versions/node/v22/bin").apply { mkdirs() }
            File(bin, "codex").apply { writeText("fixture"); setExecutable(true) }
            val path = agentServicePath("/custom/bin:/usr/bin", home).split(File.pathSeparator)
            assertEquals("/custom/bin", path.first())
            assertTrue(bin.path in path)
            assertEquals(path.distinct(), path)
        } finally { home.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun launchAgentPathStripsEphemeralDirsAndDeduplicatesNormalizedEntries() {
        val home = Files.createTempDirectory("agent-path-sanitize").toFile()
        try {
            val inherited = listOf(
                "/opt/homebrew/bin/",
                "/var/folders/ab/cd/T/ephemeral-wrapper",
                "/private/var/folders/xy/zw/T/tool",
                "/tmp/scratch-bin",
                "/private/tmp/temp-tools",
                "/opt/homebrew/bin",
                "/opt/homebrew/bin/.",
                "/usr/local/bin/",
                "",
                "   ",
            ).joinToString(File.pathSeparator)
            val entries = agentServicePath(inherited, home).split(File.pathSeparator)
            assertEquals(entries.distinct(), entries)
            assertEquals(1, entries.count { it == "/opt/homebrew/bin" })
            assertEquals(1, entries.count { it == "/usr/local/bin" })
            assertTrue(entries.none { it == "/tmp/scratch-bin" || it == "/private/tmp/temp-tools" })
            assertTrue(entries.none { it.contains("ephemeral-wrapper") || it.contains("/private/var/folders/xy") })
        } finally { home.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }
}
