package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentWorkspaceDrainLeaseTest {
    @Test fun aDrainLapsesWhenNobodyRenewsItAndEndsWhenTheUpgraderTurnsItOff() {
        val root = Files.createTempDirectory("drain-lease-root").toFile()
        val state = Files.createTempDirectory("drain-lease-state")
        var now = 0L
        try {
            AgentWorkspace(root, state, emptyMap(), background = false, discover = { ProviderCapability(it) },
                drainLeaseNanos = 1_000, monotonicNanos = { now }).use { workspace ->
                assertTrue(workspace.acceptsWork())
                workspace.drain(true)
                now = 999
                assertFalse(workspace.acceptsWork())
                workspace.drain(true)
                now = 1_998
                assertFalse(workspace.acceptsWork())
                now = 2_000
                assertTrue(workspace.acceptsWork())
                workspace.drain(true)
                assertFalse(workspace.acceptsWork())
                workspace.drain(false)
                assertTrue(workspace.acceptsWork())
            }
        } finally {
            root.deleteTreeSafely(within = root.parentFile)
            state.toFile().deleteTreeSafely(within = state.parent.toFile())
        }
    }
}
