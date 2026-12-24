package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.PortShape
import dev.shibasis.reaktor.graph.core.PortWiring
import dev.shibasis.reaktor.graph.core.ScopeShape
import dev.shibasis.reaktor.graph.core.WireShape

fun Snapshot.toGraphShape(): GraphShape {
    val scopes = all<Scope>().map { (id, scope) -> ScopeShape(id = id.address(), label = scope.name, parent = scope.parent?.address()) }.toList()
    val nodes = ArrayList<NodeShape>()
    val wires = ArrayList<WireShape>()
    for ((id, element) in elements()) {
        if (element is Scope) continue
        if (element is TransitionEdge) {
            val triggerLabel = element.trigger?.let { (get(it) as? Subject)?.name } ?: "transition"
            for (source in element.pre) {
                for (target in element.post) {
                    wires += WireShape(
                        consumer = source.address(),
                        consumerPort = triggerLabel,
                        provider = target.address(),
                        providerPort = "self",
                        type = Family.TRANSITION.name,
                    )
                }
            }
            continue
        }
        val roles = element.roles().filter { (_, end) -> get(end).let { it != null && it !is Scope } }
        nodes += NodeShape(
            id = id.address(),
            scope = (if (get(element.scope) is Scope) element.scope else ROOT).address(),
            label = label(id, element),
            type = element::class.simpleName ?: "Element",
            kind = nodeKind(element),
            ports = listOf(PortShape("self", typeName(element), provides = true, wiring = PortWiring.Connected, connections = incident(id).size)) +
                roles.map { (role, _) -> PortShape(role, "WorkId", provides = false, wiring = PortWiring.Connected, connections = 1) },
            attributes = attributes(id, element),
        )
        for ((role, end) in roles) {
            wires += WireShape(consumer = id.address(), consumerPort = role, provider = end.address(), providerPort = "self", type = element.family?.name ?: "END")
        }
    }
    return GraphShape(scopes, nodes, wires, routes = emptyList(), definitionDigest = "work-graph@$revision")
}

private fun typeName(element: Element): String = element.kind?.name ?: element.family?.name ?: "ELEMENT"

private fun nodeKind(element: Element): NodeKind = when (element) {
    is Actor -> NodeKind.Actor
    is Commits -> NodeKind.Workflow
    is Subject -> NodeKind.External
    else -> NodeKind.Node
}

private fun label(id: WorkId, element: Element): String = when (element) {
    is Actor -> element.name
    is Proposition -> element.statement
    is Resource -> element.name
    is Subject -> element.name
    is Record -> element.content.take(80)
    else -> "${element.family?.name?.lowercase() ?: "element"} $id"
}

private fun Snapshot.attributes(id: WorkId, element: Element): Map<String, String> {
    val common = buildMap {
        put("work.kind", typeName(element))
        createdAt(id)?.let { put("work.created", it.toString()) }
        put("work.written", lastWrite(id.predicate).toString())
    }
    val own: Map<String, String> = when (element) {
        is Commits -> buildMap {
            put("state", element.state.name)
            element.debtor?.let { put("debtor", it.address()) }
            put("creditor", element.creditor.address())
            if (element.terms.deadline != NEVER) put("deadline", element.terms.deadline.toString())
            if (element.atRisk) put("atRisk", "true")
            if (element.inReview) put("inReview", "true")
            if (element.terms.category.isNotEmpty()) put("category", element.terms.category)
            element.terms.estimatedMillis?.let { put("estimatedMillis", it.toString()) }
            element.escalation?.let { put("escalation", it.witness) }
        }
        is Attests -> mapOf("verdict" to element.verdict.name, "independence" to element.independence.name)
        is Decides -> mapOf("stance" to element.stance.name)
        is Grants -> mapOf("rights" to element.rights.joinToString(",") { it.name }, "revoked" to element.revoked.toString())
        is Uses -> mapOf("amount" to element.amount.toString(), "from" to element.from.toString(), "until" to element.until.toString())
        is Resource -> mapOf("capacity" to element.capacity.toString())
        is Actor -> buildMap {
            put("role", element.role.name)
            element.avatar?.let { put("avatar", it) }
            if (element.checker) put("checker", "true")
        }
        is Subject -> buildMap {
            put("level", element.level)
            put("vocabulary", element.vocabulary.name)
            put("modality", element.modality.name)
            element.extent?.let { put("extent", it.toString().take(200)) }
        }
        is Proposition -> mapOf("weight" to element.weight.toString())
        else -> emptyMap()
    }
    return common + own
}
