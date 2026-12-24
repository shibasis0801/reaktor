package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.asInt
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.with
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals

fun task(project: Project, agent: Party): WorkId {
    val goal = project.flag("goal of ${agent.actor}").second
    return agent.propose(Terms(debtor = agent.actor, creditor = agent.actor, consequent = goal), 1).admitted()
}

fun increment(element: Element) = (element as Subject).with(element.extent.asInt() + 1)

class StoreTest {
    @Test
    fun capacityBudgetsAndIntervalsBoundReservations() {
        val project = Project()
        val lift = project.engine.add(Resource("scissor lift", 2, project.scope), 0).admitted()
        val crew = project.actor("crew", budget = mapOf(lift to 3))
        val job = task(project, crew)
        crew.reserve(job, lift, 1, 0, 10, 2).admitted()
        crew.reserve(job, lift, 1, 0, 10, 2).admitted()
        assertEquals(Clause.AUTHORITY, crew.reserve(job, lift, 1, 5, 15, 2).refusal().clause)
        crew.reserve(job, lift, 1, 10, 20, 2).admitted()
        assertEquals(lift, crew.reserve(job, lift, 1, 30, 40, 2).refusal().predicate)
        crew.cancel(job, "weather", 3).admitted()
        assertEquals(2, project.snapshot.available(lift, 0, 10, 3))
    }

    @Test
    fun independentChangesCommuteInEitherOrder() {
        fun run(firstLeft: Boolean): Map<String, JsonElement?> {
            val project = Project()
            val left = project.element("left", 1, Files, "Subject")
            val right = project.element("right", 2, Files, "Subject")
            val editor = project.actor("editor")
            val base = project.snapshot
            fun change(target: WorkId, value: Int) = Submission(editor.actor, editor.grant, 3, { view ->
                Patch("write", mapOf(target to view.get<Subject>(target).with(value)))
            }, base = base)
            val order = if (firstLeft) listOf(change(left, 10), change(right, 20)) else listOf(change(right, 20), change(left, 10))
            order.forEach { project.graph.store.submit(it).admitted() }
            return project.snapshot.all<Subject>().associate { (_, s) -> s.name to s.extent }
        }
        assertEquals(run(firstLeft = true), run(firstLeft = false))
    }

    @Test
    fun readersKeepTheirSnapshotWhileWritersPublish() {
        val project = Project()
        val cell = project.element("cell", 0, Files, "Subject")
        val writer = project.actor("writer")
        val pinned = project.snapshot
        repeat(10) { writer.write(cell, 2, edit = ::increment).admitted() }
        assertEquals(0, (pinned[cell] as Subject).extent.asInt())
        assertEquals(10, project.extent(cell).asInt())
        assertEquals(pinned.revision + 10, project.snapshot.revision)
    }
}
