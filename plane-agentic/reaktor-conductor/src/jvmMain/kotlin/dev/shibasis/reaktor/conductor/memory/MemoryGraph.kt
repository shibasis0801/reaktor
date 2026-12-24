package dev.shibasis.reaktor.conductor.memory

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Structural
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId

class MemoryGraph(facts: List<MemoryFact>, private val currentRevision: String?) : AutoCloseable {
    private val graph = WorkGraph()
    private val scope = graph.engine.add(Scope("Shared memory", ROOT), 0).id()
    private val sources = facts.flatMap { it.provenance }.map { it.agent }.distinct().associateWith { source ->
        val actor = graph.engine.add(Actor(source, ActorRole.AGENT, scope), 0).id()
        graph.party(actor, graph.engine.grant(actor, setOf(Right.WRITE, Right.ATTEST), scope, 0).id())
    }
    private val subjects = facts.flatMap(MemoryFact::links).distinct().associateWith { reference ->
        graph.engine.add(Subject(Kind.TYPE, reference, Files, "Subject", null, scope, Modality.OBSERVED, reference), 0).id()
    }
    private val records = facts.associate { fact ->
        val source = sources.getValue(fact.provenance.first().agent)
        val record = source.add(Record(fact.id, source.actor, fact.recordedAt, fact.text, scope), fact.recordedAt).id()
        val modality = if (fact.status == MemoryStatus.Kept) Modality.OBSERVED else Modality.CLAIMED
        val assertion = source.add(Subject(Kind.RECORD, fact.title, Files, "Subject", null, scope, modality), fact.recordedAt).id()
        source.add(Structural(Family.DERIVES, listOf(assertion, record), scope), fact.recordedAt).id()
        for (reference in fact.links.distinct()) {
            source.add(Structural(Family.REFERENCES, listOf(record, subjects.getValue(reference)), scope), fact.recordedAt).id()
        }
        record to (fact to assertion)
    }

    internal fun snapshot(): Snapshot = graph.store.snapshot()

    fun shape(): GraphShape {
        val at = snapshot()
        val wires = at.all<Structural>().map { it.second }
            .filter { it.family == Family.REFERENCES && it.ends.first() in records }
            .map { edge ->
                val fact = records.getValue(edge.ends.first()).first
                val target = (at[edge.ends.last()] as Subject).name
                WireShape("memory:${fact.id}", target, target, target, LinkType)
            }.toList()
        val factShapes = records.map { (id, value) ->
            val (fact, assertion) = value
            val record = at[id] as Record
            val subject = at[assertion] as Subject
            val freshness = when {
                currentRevision == null || fact.provenance.none { it.sourceRevision != null } -> "unknown"
                fact.provenance.any { it.sourceRevision == currentRevision } -> "matching source"
                else -> "stale"
            }
            NodeShape("memory:${fact.id}", "memory", subject.name, "MemoryFactNode", NodeKind.Store,
                ports = wires.filter { it.consumer == "memory:${fact.id}" }.map {
                    PortShape(it.consumerPort, LinkType, false, PortWiring.Connected, 1)
                },
                attributes = mapOf("ref" to "memory:${fact.id}", "scope" to "${fact.scope.kind}:${fact.scope.key}",
                    "status" to fact.status.name, "revision" to fact.revision.toString(), "text" to record.content,
                    "freshness" to freshness, "modality" to subject.modality.name))
        }
        val linkShapes = subjects.map { (reference, id) ->
            val subject = at[id] as Subject
            NodeShape(reference, "memory", subject.name, "MemoryLinkNode", NodeKind.External,
                ports = listOf(PortShape(reference, LinkType, true, PortWiring.Connected, wires.count { it.provider == reference })),
                attributes = mapOf("ref" to reference))
        }
        return GraphShape(listOf(ScopeShape("memory", (at[scope] as Scope).name)), factShapes + linkShapes, wires, emptyList())
    }

    override fun close() = Unit

    private fun Pair<WorkId, Outcome>.id(): WorkId {
        check(second is Outcome.Admitted) { second.toString() }
        return first
    }

    private companion object {
        const val LinkType = "MemoryLinkNode"
    }
}
