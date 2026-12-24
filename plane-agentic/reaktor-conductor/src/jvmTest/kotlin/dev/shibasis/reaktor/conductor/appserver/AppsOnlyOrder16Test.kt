package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.*
import dev.shibasis.reaktor.tooling.SupervisedProcessExecutor
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class AppsOnlyOrder16Test {
    @Test fun automaticCompareAndCouncilUseTheNativeAppRuntimes() {
        val root = Files.createTempDirectory("apps-only-order16").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            SupervisedProcessExecutor().use { executor ->
                val configured = AgentRuntimes.interactive(scope)
                val batch = AgentRuntimes.workspaceBatch(executor, configured)
                AgentWorkspace(root, root.resolve("plane").toPath(), configured,
                    scope = scope, discover = { ProviderCapability(it) }, background = false,
                    batchRuntimes = batch).use { workspace ->
                    for (kind in listOf(AgentCollaboration.Compare, AgentCollaboration.Council)) {
                        val request = AgentSubmission("apps-only-${kind.name}", RuntimeKind.Codex, "Invented comparison",
                            collaboration = kind, partner = AgentPartner(RuntimeKind.Gemini), transport = AgentTransport.Automatic)
                        val selected = workspace.runtimesFor(request)
                        assertSame(batch.getValue(RuntimeKind.Gateway), selected.getValue(RuntimeKind.Gateway))
                        for (provider in listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode, RuntimeKind.Gemini)) {
                            assertSame(configured.getValue(provider), selected.getValue(provider), "$provider in $kind")
                        }
                    }
                }
            }
        } finally {
            scope.cancel()
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
