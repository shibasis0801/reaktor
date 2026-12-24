package dev.shibasis.reaktor.work.definition

import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.StepNode
import okio.ByteString.Companion.encodeUtf8

internal fun policyDigest(workflow: Durable<*, *>, nodes: List<Output<*>>): String = buildList {
    add("reaktor-work-policy-v1")
    add(json.encodeToString(workflow.policyVersion))
    add(workflow.requirement.canonical())
    add(workflow.operatorRetry?.canonical().orEmpty())
    for (node in nodes) {
        add(json.encodeToString(node.details.toSortedPolicy()))
        if (node is SignalNode<*>) add(node.sender?.canonical().orEmpty())
        if (node is StepNode<*>) add(json.encodeToString(listOf(node.undo != null, node.reconcile != null)))
    }
}.joinToString("\n").encodeUtf8().sha256().hex()

private fun Map<String, String>.toSortedPolicy(): Map<String, String> = entries.sortedBy { it.key }
    .associate { it.key to it.value }

private fun AuthRequirement.canonical(): String = json.encodeToString(AuthRequirement.serializer(), normalized())

private fun AuthRequirement.normalized(): AuthRequirement = copy(
    anyOf = anyOf.map { it.normalized() }.sortedBy { json.encodeToString(AuthRequirement.serializer(), it) },
    allOf = allOf.map { it.normalized() }.sortedBy { json.encodeToString(AuthRequirement.serializer(), it) },
    scopes = scopes.sortedBy { json.encodeToString(it) }.toSet(),
    permissions = permissions.sortedBy { json.encodeToString(it) }.toSet(),
    roles = roles.sortedBy { json.encodeToString(it) }.toSet(),
    principalKinds = principalKinds.sortedBy { it.name }.toSet(),
)
