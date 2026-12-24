package dev.shibasis.reaktor.work.graph.model

import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Construction
import dev.shibasis.reaktor.work.graph.Coupling
import dev.shibasis.reaktor.work.graph.Disagreement
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Migration
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.TestRules
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.clear
import dev.shibasis.reaktor.work.graph.couplings
import dev.shibasis.reaktor.work.graph.equals
import dev.shibasis.reaktor.work.graph.json
import dev.shibasis.reaktor.work.graph.precondition
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.with
import kotlin.test.Test
import kotlin.test.assertEquals

class MigrationTest {
    private val project = Project()
    private val owner = project.actor("owner")
    private val store = project.graph.store

    private fun Party.writes(target: WorkId, now: Long, value: Any?) = Submission(actor, grant, now, { view ->
        Patch("write", mapOf(target to view.get<Subject>(target).with(value)))
    })

    private fun subject(name: String, extent: Any?) = Subject(Kind.STATE, name, Construction, "Element", json(extent), project.scope)

    @Test
    fun shadowEvaluationReportsFalseRefusalsAndMissedConflicts() {
        val electrician = project.actor("electrician")
        val plumber = project.actor("plumber")
        val ductwork = project.actor("ductwork")
        val floor = project.element("floor 3", emptyList<String>(), level = "Spatial")
        val dry = project.proposition("floor 3 is dry", query = equals(floor, "[]"))
        val ceiling = project.element("level 3 ceiling services", "rev A", level = "System")
        val coordinated = project.proposition("the ceiling is coordinated", query = QueryExpr.Not(equals(ceiling, "\"clash\"")))
        electrician.precondition(dry, 1).admitted()
        electrician.precondition(coordinated, 1).admitted()

        val east = store.allocate()
        val west = store.allocate()
        val tray = store.allocate()
        val duct = store.allocate()
        val finer = mapOf(
            east to subject("floor 3 east", false),
            west to subject("floor 3 west", false),
            tray to subject("tray T-4", Box(0, 0, 10, 2)),
            duct to subject("duct D-12", Box(0, 5, 10, 7)),
            dry to Proposition("floor 3 east is dry", project.scope, query = equals(east, "false")),
            coordinated to Proposition("tray T-4 is clear of duct D-12", project.scope, query = clear(tray, duct)),
        )
        val migration = Migration(mapOf(floor to setOf(east, west), ceiling to setOf(tray, duct)))
        val migrated = migration.migrate(project.snapshot, finer, emptyList(), 2, TestRules)

        val wet = migration.shadow(store, migrated.store, plumber.writes(floor, 3, listOf("west")), plumber.writes(west, 3, true))
        assertEquals(Clause.GUARD, wet.refusal().clause)
        migration.shadow(store, migrated.store, ductwork.writes(ceiling, 4, "rev B"), ductwork.writes(duct, 4, Box(0, 1, 10, 3))).admitted()
        assertEquals(listOf(Disagreement.FALSE_REFUSAL, Disagreement.MISSED_CONFLICT), migration.disagreements.map { it.first })
        assertEquals(Clause.GUARD, migration.disagreements.last().second.clause)
    }

    @Test
    fun migrationExposesHiddenCouplingsAndKeepsIdsLeasesAndHistory() {
        val electrical = project.actor("electrical")
        val mechanical = project.actor("mechanical")
        val trays = project.element("cable trays", "level 3", level = "System")
        val ducts = project.element("ductwork", "level 3", level = "System")
        fun installed(subject: WorkId) = project.proposition("$subject installed", query = equals(subject, "\"installed\""))
        val trayPlaced = installed(trays)
        val ductPlaced = installed(ducts)
        val t = owner.agree(Terms(electrical.actor, owner.actor, trayPlaced, lease = setOf(trays), creditorDecides = true), electrical)
        val d = owner.agree(Terms(mechanical.actor, owner.actor, ductPlaced, lease = setOf(ducts), creditorDecides = true), mechanical)
        val before = project.snapshot
        assertEquals(emptyList<Coupling>(), before.couplings())

        val tray = store.allocate()
        val duct = store.allocate()
        val finer = mapOf(
            tray to subject("tray T-4", Box(0, 0, 10, 2)),
            duct to subject("duct D-12", Box(0, 5, 10, 7)),
            trayPlaced to Proposition("tray T-4 is placed clear of duct D-12", project.scope, query = clear(tray, duct)),
            ductPlaced to Proposition("duct D-12 is placed clear of tray T-4", project.scope, query = clear(duct, tray)),
        )
        val migrated = Migration(mapOf(trays to setOf(tray), ducts to setOf(duct))).migrate(before, finer, emptyList(), 5, TestRules)
        val after = migrated.store.snapshot()
        assertEquals(listOf<Coupling>(Coupling.CoDesign(t, d)), migrated.exposed)
        assertEquals(t, after.leaseHolder(tray))
        assertEquals(d, after.leaseHolder(duct))
        assertEquals(before.admitted(t), after.admitted(t))
        assertEquals(before.transitions().count() + 2, after.transitions().count())
    }
}
