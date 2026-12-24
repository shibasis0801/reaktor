package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlaybookPlanImportTest {
    private val thread = "codex:portable"
    private val by = BoardActor(BoardActorKind.Person, "Owner")
    private val file = PlanPlaybookFile.decode("""
        {
          "title": "Release",
          "goal": "Publish the tested build",
          "items": [
            {"key":"test","title":"Test","kind":"Check","parent":"build","after":["compile"]},
            {"key":"build","title":"Build","kind":"Component"},
            {"key":"compile","title":"Compile","parent":"build","status":"Done"},
            {"key":"approve","title":"Review evidence","kind":"Decision","after":["test"]}
          ]
        }
    """.trimIndent())

    @Test
    fun importsTheSameItemsEdgesAndStatesAsTheTwoPassWriter() {
        val seed = PlanRules.start(thread, PlanPatch(title = file.title), by, 1)
        val written = PlanRules.apply(seed, PlanPatch(goal = file.goal, ops = listOf(
            PlanOp.Add("Build", "build", kind = PlanKind.Component),
            PlanOp.Add("Test", "test", parent = "build", kind = PlanKind.Check),
            PlanOp.Add("Compile", "compile", parent = "build", status = PlanStatus.Done),
            PlanOp.Add("Review evidence", "approve", kind = PlanKind.Decision),
        )), by, 1)
        val linked = PlanRules.apply(written.plan, PlanPatch(base = written.plan.revision, ops = listOf(
            PlanOp.Connect("compile", "test"),
            PlanOp.Connect("test", "approve"),
        )), by, 1)

        val imported = file.stage(thread, null, 0, by, 1)
        assertTrue(linked.refused.isEmpty())
        assertTrue(imported.refused.isEmpty())
        fun WorkPlan.contents() = items.associate { it.id to Triple(it.parent, it.after, it.status) }
        assertEquals(linked.plan.contents(), imported.plan.contents())
        val work = PlaybookRun.instantiate(WorkGraph(), file.template(), emptyMap(), 1)
        assertEquals(listOf("compile"), work.dependencies("test"))
        assertEquals(listOf("test"), work.dependencies("approve"))
    }

    @Test
    fun repeatedImportLeavesLiveStatesAndLiveOnlyItemsAlone() {
        val imported = file.stage(thread, null, 0, by, 1).plan
        val advanced = PlanRules.apply(imported, PlanPatch(ops = listOf(
            PlanOp.Status("test", PlanStatus.Doing),
            PlanOp.Add("Local note", "local"),
        )), by, 2).plan
        assertEquals(advanced, file.stage(thread, advanced, advanced.revision, by, 3).plan)
        assertFailsWith<IllegalArgumentException> { file.stage(thread, advanced, imported.revision, by, 3) }
    }

    @Test
    fun invalidBatchCannotPartiallyChangeThePlan() {
        val imported = file.stage(thread, null, 0, by, 1).plan
        val malformed = file.copy(items = file.items + PlanPlaybookItem("bad", "Invalid ref", refs = listOf("not a ref")))
        val refused = malformed.stage(thread, imported, imported.revision, by, 2)
        assertTrue(refused.refused.isNotEmpty())
        assertEquals(imported, refused.plan)
        val circular = file.copy(items = file.items.map {
            if (it.key == "compile") it.copy(after = listOf("test")) else it
        })
        assertFailsWith<IllegalArgumentException> { circular.stage(thread, imported, imported.revision, by, 2) }
    }

    @Test
    fun removesObsoleteNeedsBeforeConnectingTheirReplacements() {
        val original = file.stage(thread, null, 0, by, 1).plan
        val changed = file.copy(items = file.items.map { item ->
            when (item.key) {
                "compile" -> item.copy(after = listOf("test"))
                "test" -> item.copy(after = emptyList())
                else -> item
            }
        }.sortedBy { it.key })
        val applied = changed.stage(thread, original, original.revision, by, 2)
        assertTrue(applied.refused.isEmpty())
        assertEquals(listOf("test"), applied.plan.item("compile")?.after)
        assertEquals(emptyList(), applied.plan.item("test")?.after)
    }

    @Test
    fun aDroppedItemCarriesItsClosingReason() {
        val dropped = PlanPlaybookItem("obsolete", "Old route", status = PlanStatus.Dropped)
        val refused = file.copy(items = file.items + dropped).stage(thread, null, 0, by, 1)
        assertTrue(refused.refused.isNotEmpty())
        assertTrue(refused.plan.items.isEmpty())
        val imported = file.copy(items = file.items + dropped.copy(reason = "The replacement is live"))
            .stage(thread, null, 0, by, 1)
        assertTrue(imported.refused.isEmpty())
        assertEquals(PlanStatus.Dropped, imported.plan.item("obsolete")?.status)
        assertEquals("The replacement is live", imported.plan.item("obsolete")?.reason)
    }
}
