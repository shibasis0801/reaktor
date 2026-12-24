package dev.shibasis.reaktor.conductor.subject

import dev.shibasis.reaktor.conductor.EchoRuntime
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.workspace.AgentRunStatus
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WorkspaceSubjectTest {
    @Test fun aRunsSubjectAndPreflightTravelOverTheWorkspaceTools() = runBlocking {
        val temporary = File(System.getProperty("java.io.tmpdir"))
        val root = Files.createTempDirectory("subject-root").toRealPath().toFile()
        val data = Files.createTempDirectory("subject-data")
        try {
            root.resolve("Source.kt").writeText("val source = 1\n")
            val runtimes = mapOf(RuntimeKind.Echo to EchoRuntime())
            val connection = AgentWorkspaceConnection.open(
                root,
                data,
                runtimes,
                discover = { ProviderCapability(it) },
                grantAdvisory = { _, _ -> null },
            )
            connection.use { owner ->
                val run = owner.submit(AgentSubmission("subject", RuntimeKind.Echo, "Read the source"))
                var record = run
                withTimeout(10_000) {
                    while (record.status == AgentRunStatus.Running) {
                        record = owner.wait(record.id, record.revision, 5_000)
                    }
                }
                assertEquals(AgentRunStatus.Completed, record.status)
                val subject = owner.subject(run.id)
                assertEquals(run.id, subject.run)
                assertEquals(run.threadId, subject.evidence)
                assertNotNull(subject.candidate)
                assertNotNull(subject.revision)
                assertNull(subject.graph)
                assertNull(subject.planItem)
                assertEquals(subject.copy(nodes = emptyList()), WorkSubject.parse(subject.address))

                val desktop = AgentSubmission("ask", RuntimeKind.Echo, "Read", target = ExecutionTarget.Desktop)
                val preflight = owner.preflight(desktop)
                assertFalse(preflight.admitted)
                assertEquals("target", preflight.refusal?.capability)
            }
        } finally {
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }
}
