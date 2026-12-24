package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlanDocumentProvenanceTest {
    private val human = BoardActor(BoardActorKind.Person, "Shibasis")
    private val ownerAgent = BoardActor(BoardActorKind.Agent, "Opus 5.6", "claude:owner-1")
    private val seatedAgent = BoardActor(BoardActorKind.Agent, "Codex", "codex:eng-1")
    private val stranger = BoardActor(BoardActorKind.Agent, "Stranger", "codex:outsider")

    @Test
    fun tracksHumanAuthoredSectionsAndCapturesAgentRevisionsWithReason() {
        val started = PlanRules.start("claude:owner-1", PlanPatch(title = "Living Plan"), ownerAgent, 100)
        val initial = PlanRules.apply(
            started,
            PlanPatch(
                base = started.revision,
                documentText = "# Vision {#vision}\nShip fast.\n\n## Architecture {#arch}\nSingle module.",
            ),
            human,
            200,
        )
        assertTrue(initial.refused.isEmpty())
        assertEquals(2, initial.plan.documentSections.size)
        assertTrue(initial.plan.documentSections.all { it.by.kind == BoardActorKind.Person })
        assertTrue(initial.plan.documentAmendments.isEmpty())

        // Attach a collaborating agent seat; seated agent revises one human section to fix a missed constraint.
        val seated = PlanRules.attach(
            initial.plan.copy(items = listOf(PlanItem("arch", "Architecture", createdAt = 100))),
            PlanSeat("s1", "codex", listOf("arch"), human, 210, session = seatedAgent.session),
            210,
        )
        val revised = PlanRules.apply(
            seated,
            PlanPatch(
                base = seated.revision,
                seat = "s1",
                message = "Split into core + host modules to satisfy Copybara boundary",
                documentText = "# Vision {#vision}\nShip fast.\n\n## Architecture {#arch}\nSplit into core + host modules.",
            ),
            seatedAgent,
            300,
        )
        assertTrue(revised.refused.isEmpty())
        val visionAuthor = revised.plan.documentSections.single { it.key == "vision" }
        val archAuthor = revised.plan.documentSections.single { it.key == "arch" }
        assertEquals(BoardActorKind.Person, visionAuthor.by.kind)
        assertEquals(BoardActorKind.Agent, archAuthor.by.kind)
        assertEquals(1, revised.plan.documentAmendments.size)
        val amendment = revised.plan.documentAmendments.single()
        assertEquals("arch", amendment.sectionKey)
        assertEquals("Split into core + host modules to satisfy Copybara boundary", amendment.reason)
        assertTrue(amendment.humanText.contains("Single module."))
        assertTrue(amendment.agentText.contains("Split into core + host modules."))
        assertFalse(amendment.accepted)

        // Stranger agent still cannot change the document.
        val refused = PlanRules.apply(
            revised.plan,
            PlanPatch(base = revised.plan.revision, documentText = "# Hijack\nNope"),
            stranger,
            310,
        )
        assertEquals("Only the plan's owner can change its document", refused.refused.single().reason)

        // Accepting the revision marks it accepted and updates the human baseline.
        val accepted = PlanRules.apply(
            revised.plan,
            PlanPatch(base = revised.plan.revision, acceptAmendment = amendment.id),
            human,
            320,
        )
        assertTrue(accepted.refused.isEmpty())
        assertTrue(accepted.plan.documentAmendments.single().accepted)

        // Restoring original human text clears the amendment when written back by the human.
        val restoredText = PlanDocumentProvenance.restoreHumanSection(revised.plan.documentText.orEmpty(), amendment)
        val restored = PlanRules.apply(
            revised.plan,
            PlanPatch(base = revised.plan.revision, documentText = restoredText),
            human,
            330,
        )
        assertTrue(restored.refused.isEmpty())
        assertTrue(restored.plan.documentAmendments.isEmpty())
        assertTrue(restored.plan.documentText.orEmpty().contains("Single module."))
    }

    @Test
    fun workspacePlansPersistsSectionAuthorsAndHumanAmendmentsAcrossReload() {
        val dir = Files.createTempDirectory("plan-living-provenance-")
        try {
            val thread = "claude:owner-1"
            WorkspacePlans(dir.resolve("plans")).use { store ->
                val p1Result = store.write(
                    thread,
                    PlanPatch(title = "Shared Vision", documentText = "# Vision {#vision}\nOriginal human vision."),
                    human,
                )
                assertTrue(p1Result.refused.isEmpty())
                val p1 = p1Result.plan
                val p2Result = store.write(
                    thread,
                    PlanPatch(
                        base = p1.revision,
                        message = "Added missing latency constraint",
                        documentText = "# Vision {#vision}\nOriginal human vision with <50ms p95 latency.",
                    ),
                    ownerAgent,
                )
                assertTrue(p2Result.refused.isEmpty())
                assertEquals(1, p2Result.plan.documentAmendments.size)
            }
            WorkspacePlans(dir.resolve("plans")).use { reloaded ->
                val plan = reloaded.read(thread).plan
                assertEquals(1, plan.documentSections.size)
                assertEquals(1, plan.documentAmendments.size)
                assertEquals("Added missing latency constraint", plan.documentAmendments.single().reason)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun everyNewDagInWorkspacePlansAutomaticallyReceivesVisionAndMermaidPlanDocument() {
        val dir = Files.createTempDirectory("plan-auto-doc-")
        try {
            val thread = "claude:owner-1"
            WorkspacePlans(dir.resolve("plans")).use { store ->
                val created = store.write(
                    thread,
                    PlanPatch(
                        title = "Unified Realtime Engine",
                        goal = "Unify local and cloud state machines under one deterministic runtime.",
                        ops = listOf(
                            PlanOp.Add("Core Runtime", key = "core", kind = PlanKind.Component, detail = "Deterministic state engine."),
                            PlanOp.Add("Sync Transport", key = "sync", kind = PlanKind.Component, after = listOf("core"), detail = "Bi-directional delta sync."),
                            PlanOp.Add("Choose framing protocol", key = "dec-proto", kind = PlanKind.Decision, parent = "sync"),
                        ),
                    ),
                    ownerAgent,
                )
                assertTrue(created.refused.isEmpty())
                val doc = created.plan.documentText.orEmpty()
                assertTrue(doc.contains("## Vision & Direction {#vision}"), doc)
                assertTrue(doc.contains("Unify local and cloud state machines"), doc)
                assertTrue(doc.contains("```mermaid"), doc)
                assertTrue(doc.contains("core --> sync"), doc)
                assertTrue(doc.contains("## What We Are Planning to Achieve {#plan-ahead}"), doc)
                assertTrue(doc.contains("Choose framing protocol"), doc)
                // Auto-seeded document must not be flagged as human-edited until a person edits it.
                assertTrue(created.plan.documentSections.all { it.by.kind == BoardActorKind.Schedule })

                // Linking an explicit plans/*.md file cleanly yields the untouched auto-seed.
                val linked = store.write(
                    thread,
                    PlanPatch(base = created.plan.revision, documentPath = "plans/realtime.md"),
                    human,
                )
                assertTrue(linked.refused.isEmpty())
                assertEquals("plans/realtime.md", linked.plan.documentPath)
                assertEquals(null, linked.plan.documentText)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun recordsAndPersistsMultiAgentCouncilDecisions() {
        val dir = Files.createTempDirectory("plan-council-records-")
        try {
            val thread = "claude:owner-1"
            WorkspacePlans(dir.resolve("plans")).use { store ->
                val created = store.write(thread, PlanPatch(title = "Graph Layout Council"), ownerAgent)
                assertTrue(created.refused.isEmpty())

                val council = PlanCouncilRecord(
                    id = "trio-layout",
                    title = "DAG edge routing architecture",
                    mode = "Trio",
                    participants = listOf("Opus 5.6", "Codex", "Gemini"),
                    decision = "Adopt Sugiyama layered layout with orthogonal bundled corridors.",
                    rationale = "Minimizes edge crossings while keeping bird's-eye dependency direction immediate.",
                )
                val logged = store.write(thread, PlanPatch(base = created.plan.revision, recordCouncil = council), ownerAgent)
                assertTrue(logged.refused.isEmpty())
                assertEquals(1, logged.plan.councilRecords.size)
                assertEquals("Trio", logged.plan.councilRecords.single().mode)

                // Upsert with same id replaces rather than duplicating.
                val updated = store.write(
                    thread,
                    PlanPatch(
                        base = logged.plan.revision,
                        recordCouncil = council.copy(decision = "Adopt Sugiyama layered layout + frame gutters."),
                    ),
                    ownerAgent,
                )
                assertTrue(updated.refused.isEmpty())
                assertEquals(1, updated.plan.councilRecords.size)
                assertTrue(updated.plan.councilRecords.single().decision.contains("frame gutters"))

                // Stranger agent cannot record council decisions on another plan.
                val refused = store.write(thread, PlanPatch(recordCouncil = council.copy(id = "hijack")), stranger)
                assertEquals(1, refused.refused.size)
            }
            WorkspacePlans(dir.resolve("plans")).use { reloaded ->
                val plan = reloaded.read(thread).plan
                assertEquals(1, plan.councilRecords.size)
                assertEquals("DAG edge routing architecture", plan.councilRecords.single().title)
                assertEquals(listOf("Opus 5.6", "Codex", "Gemini"), plan.councilRecords.single().participants)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
