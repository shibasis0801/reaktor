package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.team.AgentTeam
import dev.shibasis.reaktor.conductor.workspace.team.TeamLedger
import dev.shibasis.reaktor.conductor.workspace.team.TeamLink
import dev.shibasis.reaktor.conductor.workspace.team.TeamLinkKind
import dev.shibasis.reaktor.conductor.workspace.team.TeamMember
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.View
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TeamLedgerTest {
    private val team = AgentTeam(
        members = listOf("first", "second", "third").map { TeamMember(it) },
        links = listOf(
            TeamLink("first", "second", TeamLinkKind.PairsWith),
            TeamLink("third", "first", TeamLinkKind.PairsWith),
            TeamLink("second", "third", TeamLinkKind.Supervises),
        ),
    )

    @Test
    fun noMemberCanActForTheEngine() {
        val snapshot = TeamLedger.of(team).snapshot
        val view = View(snapshot, 0L)
        val people = snapshot.all<Actor>().filter { it.second.name in team.members.map(TeamMember::profile) }
        for ((id, _) in people) {
            assertFalse(view.actsFor(id, Store.ENGINE))
            val grant = snapshot.all<Grants>().single { it.second.grantor == Store.ENGINE && it.second.grantee == id }.second
            assertEquals(setOf(Right.WRITE, Right.DECIDE, Right.ACCEPT), grant.rights)
        }
        assertEquals(3, people.count())
    }

    @Test
    fun pairedMemberCanActForOnlyTheMemberWhoIssuedTheLink() {
        val ledger = TeamLedger.of(team)
        val actors = ledger.snapshot.all<Actor>().associate { (id, actor) -> actor.name to id }
        val view = View(ledger.snapshot, 0L)
        val first = actors.getValue("first")
        val second = actors.getValue("second")
        val third = actors.getValue("third")
        assertTrue(view.actsFor(first, second))
        assertTrue(view.actsFor(third, first))
        assertFalse(view.actsFor(third, second))
        assertFalse(view.actsFor(second, first))
        assertFalse(view.actsFor(second, third))
        assertEquals(team.links.toSet(), ledger.team().links.toSet())
    }
}
