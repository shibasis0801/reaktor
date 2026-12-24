package dev.shibasis.reaktor.conductor.subject

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.AgentTaskTarget
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardStage
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.TaskPlan
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidate
import dev.shibasis.reaktor.conductor.workspace.board.AgentGraphSubject
import dev.shibasis.reaktor.conductor.workspace.board.AgentTaskEvidence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkSubjectTest {
    private val run = "a".repeat(64)
    private val full = WorkSubject(
        planItem = "plan:hangar:thread#build",
        graph = "G1",
        task = "T1",
        attempt = 2,
        run = run,
        evidence = "T1",
        candidate = "c2",
        revision = "digest-2",
    )

    @Test fun theAddressRoundTripsEveryScalarFacet() {
        val refs = listOf(
            "plan:hangar:thread#build", "taskgraph:G1", "task:T1#2", "hangar:$run", "evidence:T1", "candidate:c2",
            "source:digest-2",
        )
        assertEquals(refs, full.refs)
        assertEquals(full, WorkSubject.parse(full.address))
        assertEquals(full, WorkSubject.of(full.refs.reversed()))
        assertEquals(WorkSubject(task = "T1"), WorkSubject.parse("task:T1"))
        assertEquals(WorkSubject(), WorkSubject.parse(""))
    }

    @Test fun aSubjectIsBoundToOneValuePerFacet() {
        val conflict = assertFailsWith<IllegalArgumentException> { full.join(WorkSubject(candidate = "c1")) }
        assertEquals("The subject is bound to candidate c2, not c1", conflict.message)
        assertFailsWith<IllegalArgumentException> { WorkSubject.of(listOf("candidate:c1", "candidate:c2")) }
        assertEquals(full, WorkSubject(graph = "G1").join(full))
        assertTrue(full.covers(WorkSubject(run = run, candidate = "c2")))
        assertFalse(full.covers(WorkSubject(task = "T2")))
        assertFalse(WorkSubject(graph = "G1").covers(full))
        val nodes = full.copy(nodes = listOf("node:core"))
        assertEquals(nodes, full.join(WorkSubject(nodes = listOf("node:core"))))
        assertFailsWith<IllegalArgumentException> { nodes.join(WorkSubject(nodes = listOf("node:ui"))) }
    }

    @Test fun malformedReferencesAreRefused() {
        val malformed = listOf(
            "plan:thread", "plan:#item", "task:T1#first", "candidate:", "hangar:", "unknown:x", "taskgraph:G 1",
        )
        malformed.forEach { ref ->
            assertFailsWith<IllegalArgumentException>(ref) { WorkSubject.of(listOf(ref)) }
        }
    }

    @Test fun aGraphTaskBindsOnlyTheCandidateOfItsCurrentAttempt() {
        val graphNode = AgentGraphSubject("node:hangar/core")
        val candidate = AgentCandidate(
            "c2", "/source", "base", "digest-2", 0, listOf("Source.kt"), null, true, subjects = listOf(graphNode),
        )
        val evidence = AgentTaskEvidence("T1", listOf(candidate))
        val outcome = TaskOutcome(attempt = 2, candidateId = "c2")
        val plan = TaskPlan("G1", state = TaskState.Succeeded, attempt = 2, runId = "run-2", outcome = outcome)
        val person = BoardActor(BoardActorKind.Person, "owner")
        val task = BoardTask(
            "T1", "T1", stage = BoardStage.Review, createdBy = person, createdAt = 0, updatedAt = 0,
            stageChangedAt = 0, graph = plan,
        )
        val expected = WorkSubject(
            graph = "G1",
            task = "T1",
            attempt = 2,
            run = "run-2",
            evidence = "T1",
            candidate = "c2",
            revision = "digest-2",
            nodes = listOf("node:hangar/core"),
        )
        assertEquals(expected, WorkSubject.of(task, evidence))
        assertNull(WorkSubject.of(task.copy(graph = plan.copy(attempt = 3)), evidence).candidate)
        val legacy = task.copy(graph = plan.copy(outcome = TaskOutcome(candidateId = "c2")))
        assertEquals("c2", WorkSubject.of(legacy, evidence).candidate)
        assertNull(WorkSubject.of(task, evidence.copy(taskId = "T9")).revision)
        assertFailsWith<IllegalArgumentException> { WorkSubject.of(task.copy(graph = null), evidence) }
    }

    @Test fun evidenceIsKeyedByTheTaskTargetOrTheConversation() {
        assertEquals("thread", WorkSubject.evidenceKey(null, "thread"))
        assertEquals("T1", WorkSubject.evidenceKey(AgentTaskTarget("G1", "T1", 1), "thread"))
        assertEquals("T0", WorkSubject.evidenceKey(AgentTaskTarget("G1", "T1", 1, evidenceTask = "T0"), "thread"))
    }

    @Test fun theSubjectSerializesWithItsGraphNodesWhileTheAddressStaysScalar() {
        val nodes = full.copy(nodes = listOf("node:with space"))
        val json = ConductorJson.encodeToString(WorkSubject.serializer(), nodes)
        assertEquals(nodes, ConductorJson.decodeFromString(WorkSubject.serializer(), json))
        assertEquals(full.address, nodes.address)
    }
}
