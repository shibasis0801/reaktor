package dev.shibasis.reaktor.blueprint.plan

import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanScenesTest {
    private fun sampleInput(includeDropped: Boolean = true): PlanSceneInput = PlanSceneInput(
        plan = "release-1",
        title = "Release Plan",
        items = listOf(
            PlanSceneItem("phase-1", "Phase 1", PlanNodeKind.Component, PlanNodeStatus.Todo),
            PlanSceneItem("seed", "Seed fixtures", PlanNodeKind.Task, PlanNodeStatus.Done, parent = "phase-1"),
            PlanSceneItem(
                key = "build",
                title = "Build artifacts",
                kind = PlanNodeKind.Task,
                status = PlanNodeStatus.Doing,
                parent = "phase-1",
            ),
            PlanSceneItem(
                key = "gate",
                title = "Approve cutover",
                kind = PlanNodeKind.Decision,
                status = PlanNodeStatus.Todo,
                priority = PlanNodePriority.High,
            ),
            PlanSceneItem(
                key = "verify",
                title = "Run checks",
                kind = PlanNodeKind.Check,
                status = PlanNodeStatus.Todo,
                blocked = true,
            ),
            PlanSceneItem("cut", "Abandoned task", PlanNodeKind.Task, PlanNodeStatus.Dropped),
        ),
        links = listOf(
            PlanSceneLink("seed", "build"),
            PlanSceneLink("build", "gate", waits = true),
            PlanSceneLink("gate", "verify"),
            PlanSceneLink("seed", "cut"),
            PlanSceneLink("build", "gate"),
        ),
        includeDropped = includeDropped,
    )

    @Test
    fun projectBuildsNestedGroupsDeduplicatedEdgesAndFilteredDroppedItems() {
        val full = PlanScenes.project(sampleInput(includeDropped = true))
        assertEquals(1, full.groups.size)
        assertEquals("plan:release-1", full.groups.single().key)
        assertEquals(setOf("seed", "build", "gate", "verify", "cut"), full.nodes.map { it.id }.toSet())
        assertEquals(4, full.edges.size)
        val waitingEdge = full.edges.first { it.from == "build" && it.to == "gate" }
        assertEquals(LinkKind.Route, waitingEdge.kind)

        val activeOnly = PlanScenes.project(sampleInput(includeDropped = false))
        assertFalse("cut" in activeOnly.nodes.map { it.id })
        assertEquals(3, activeOnly.edges.size)
        assertTrue(activeOnly.edges.none { it.to == "cut" || it.from == "cut" })

        val reversed = sampleInput(includeDropped = true).let { input ->
            input.copy(links = input.links.reversed())
        }
        val reversedProjection = PlanScenes.project(reversed)
        assertEquals(4, reversedProjection.edges.size)
        val reversedWaitEdge = reversedProjection.edges.first { it.from == "build" && it.to == "gate" }
        assertEquals(LinkKind.Route, reversedWaitEdge.kind)
    }

    @Test
    fun nodeShadingProvidesDistinctStatusAndAttentionFillsOnDarkAndLightThemes() {
        for (colors in listOf(MachineSignalColors.Board, MachineSignalColors.Light)) {
            val projection = PlanScenes.project(sampleInput(), colors)
            val done = assertNotNull(projection.shades["seed"])
            val doing = assertNotNull(projection.shades["build"])
            val decision = assertNotNull(projection.shades["gate"])
            val blocked = assertNotNull(projection.shades["verify"])
            val dropped = assertNotNull(projection.shades["cut"])

            assertEquals(PlanBadgeTone.Ok, done.badgeTone)
            assertEquals(PlanBadgeTone.Accent, doing.badgeTone)
            assertEquals(PlanBadgeTone.Warn, decision.badgeTone)
            assertEquals(PlanBadgeTone.Danger, blocked.badgeTone)
            assertEquals(PlanBadgeTone.Muted, dropped.badgeTone)
            assertNull(done.glow)
            assertNull(dropped.glow)
            assertNotNull(doing.glow)
            assertNotNull(decision.glow)
            assertNotNull(blocked.glow)
            assertNotEquals(doing.fill, done.fill)
            assertNotEquals(decision.fill, doing.fill)
            assertNotEquals(blocked.fill, dropped.fill)

            val urgentAttention = PlanNodeShading.forAttention(urgent = true, colors = colors)
            assertEquals(PlanBadgeTone.Danger, urgentAttention.badgeTone)
            assertEquals(colors.error, urgentAttention.rail)
        }
    }

    @Test
    fun layoutProducesDeterministicGeometryWithValidBoundsForAllLeafNodes() {
        val input = sampleInput(includeDropped = false)
        val first = PlanScenes.layout(input)
        val second = PlanScenes.layout(input)
        assertTrue(first.width > 0.0 && first.height > 0.0)
        assertEquals(first.width, second.width)
        assertEquals(first.height, second.height)
        assertEquals(setOf("seed", "build", "gate", "verify"), first.cards.keys)
        assertEquals(first.cards, second.cards)
    }
}
