package dev.shibasis.reaktor.conductor.workspace.team

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Structural
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.json.JsonElement

internal class TeamLedger(val snapshot: Snapshot) {
    private val subjects = snapshot.all<Subject>().filter { it.second.address?.startsWith("team:") == true }.toList()
    private val members = subjects.filter { it.second.address == "team:member" }.associate { (id, subject) ->
        val actor = snapshot.incident(id).mapNotNull { snapshot[it] as? Structural }
            .first { it.family == Family.REFERENCES && it.ends.first() == id }.ends.last()
        val profile = (snapshot[actor] as Actor).name
        actor to ConductorJson.decodeFromJsonElement(TeamMember.serializer(), requireNotNull(subject.extent)).copy(profile = profile)
    }
    private val edges = subjects.filter { it.second.address == "team:link" }.map { (id, subject) ->
        val relation = snapshot.incident(id).mapNotNull { snapshot[it] as? Structural }
            .first { it.family == Family.REFERENCES && it.ends.first() == id }.ends.last()
        val grant = snapshot[relation] as Grants
        require(!grant.revoked)
        val link = ConductorJson.decodeFromJsonElement(TeamLink.serializer(), requireNotNull(subject.extent))
        require(link.kind.rights == grant.rights)
        link.copy(from = members.getValue(grant.grantee).profile, to = members.getValue(grant.grantor).profile)
    }

    fun team(): AgentTeam {
        val card = subjects.single { it.second.address == "team:directory" }.second
        return ConductorJson.decodeFromJsonElement(AgentTeam.serializer(), requireNotNull(card.extent))
            .copy(members = members.values.toList(), links = edges)
    }

    companion object {
        private val TeamLinkKind.rights: Set<Right> get() = when (this) {
            TeamLinkKind.Supervises -> setOf(Right.DECIDE, Right.ACCEPT)
            TeamLinkKind.CriticOf -> setOf(Right.DECIDE)
            TeamLinkKind.PairsWith -> setOf(Right.ACT_FOR)
        }
        private val memberRights = setOf(Right.WRITE, Right.DECIDE, Right.ACCEPT)

        fun of(team: AgentTeam): TeamLedger {
            val graph = WorkGraph()
            val engine = graph.engine
            val now = team.updatedAt
            val scope = engine.add(Scope("Team", ROOT), now).id()
            fun card(kind: String, name: String, data: JsonElement, describes: WorkId? = null) {
                val subject = engine.add(Subject(Kind.RECORD, name, Files, "Subject", data, scope, address = "team:$kind"), now).id()
                describes?.let { engine.add(Structural(Family.REFERENCES, listOf(subject, it), scope), now).id() }
            }
            card("directory", "Team directory", ConductorJson.encodeToJsonElement(AgentTeam.serializer(), team.copy(members = emptyList(), links = emptyList())))
            val actors = team.members.associate { member ->
                val id = engine.add(Actor(member.profile, ActorRole.AGENT, scope), now).id()
                card("member", member.profile, ConductorJson.encodeToJsonElement(TeamMember.serializer(), member), id)
                val grant = member.takeIf { it.retired == null }?.let { engine.grant(id, memberRights, scope, now).id() }
                member.profile to (id to grant)
            }
            for (link in team.links) {
                val (actor, grant) = actors.getValue(link.to)
                val authority = graph.party(actor, requireNotNull(grant))
                val linkGrant = authority.grant(actors.getValue(link.from).first, link.kind.rights, scope, now).id()
                card("link", link.kind.label, ConductorJson.encodeToJsonElement(TeamLink.serializer(), link), linkGrant)
            }
            return TeamLedger(graph.store.snapshot())
        }

        private fun Pair<WorkId, Outcome>.id(): WorkId {
            check(second is Outcome.Admitted) { second.toString() }
            return first
        }
    }
}
