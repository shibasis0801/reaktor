package dev.shibasis.reaktor.cloud.kubernetes

import dev.shibasis.reaktor.cloud.api.PlannedRequest
import dev.shibasis.reaktor.cloud.api.Revision
import dev.shibasis.reaktor.cloud.api.RollbackPlan
import dev.shibasis.reaktor.cloud.api.WritePlans
import dev.shibasis.reaktor.cloud.api.WriteReceipt
import dev.shibasis.reaktor.cloud.http.flag
import dev.shibasis.reaktor.cloud.http.long
import dev.shibasis.reaktor.cloud.http.obj
import dev.shibasis.reaktor.cloud.http.objects
import dev.shibasis.reaktor.cloud.http.text
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URLEncoder

/** A workload kind and the objects that record its revisions. */
@Serializable
enum class WorkloadKind(internal val resource: String, internal val history: String) {
    Deployment("deployments", "replicasets"),
    StatefulSet("statefulsets", "controllerrevisions"),
    DaemonSet("daemonsets", "controllerrevisions"),
}

private val NamespaceName = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val ObjectName = Regex("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?")

@Serializable
data class Workload(val kind: WorkloadKind, val namespace: String, val name: String) {
    init {
        require(namespace.matches(NamespaceName)) { "Namespace '$namespace' is not a Kubernetes namespace name" }
        require(name.matches(ObjectName)) { "'$name' is not a Kubernetes object name" }
    }

    val target: String get() = "k8s:$namespace/$kind/$name"
    internal val path: String get() = "/apis/apps/v1/namespaces/$namespace/${kind.resource}/$name"
    internal val historyPath: String get() = "/apis/apps/v1/namespaces/$namespace/${kind.history}"
}

/**
 * Restores one workload's pod template from an earlier revision, the way `kubectl rollout undo` does.
 *
 * The patch opens with a JSON Patch `test` of the planned `resourceVersion`, so the server itself refuses it once the
 * workload has changed since the plan; [apply] additionally refuses any request but the approved one.
 */
class WorkloadRollback(private val cluster: KubernetesJvmClient) {
    private class Recorded(val revision: Revision, val template: JsonObject, val annotations: JsonObject)

    fun plan(workload: Workload, revision: Long? = null): RollbackPlan {
        val target = workload.target
        val live = read(workload.path) ?: throw KubernetesApplyFailure(404, "$target does not exist")
        check(live.obj("spec").flag("paused") != true) { "$target is paused; resume it before rolling back" }
        val history = history(workload, live)
        val current = checkNotNull(history.maxByOrNull { it.revision.number }) { "$target has no recorded revisions" }
        val restore = restoring(target, history, current, revision)
        check(restore.template != live.obj("spec").obj("template")) {
            "$target already runs the template of revision ${restore.revision.number}"
        }
        val version = checkNotNull(live.obj("metadata").text("resourceVersion")) { "$target has no resourceVersion" }
        val patch = patch(workload.kind, live, restore, version)
        val (_, dryRun) = send(workload.path + "?dryRun=All", patch, target)
        val request = PlannedRequest("PATCH", cluster.server + workload.path, patch)
        val write = WritePlans.plan(target, request, live, dryRun, KubernetesApply.Bookkeeping, version)
        return RollbackPlan(write, current.revision, restore.revision)
    }

    fun apply(plan: RollbackPlan, approved: String): WriteReceipt {
        val write = plan.write
        WritePlans.confirm(write, approved)
        check(write.request.url.startsWith(cluster.server + "/")) {
            "${write.target} was planned against another cluster"
        }
        val patch = checkNotNull(write.request.body as? JsonArray) { "${write.target} was not planned as a JSON Patch" }
        val (status, applied) = send(write.request.url.removePrefix(cluster.server), patch, write.target)
        return WriteReceipt(write.target, approved, status, applied.obj("metadata").text("resourceVersion"))
    }

    private fun restoring(target: String, history: List<Recorded>, current: Recorded, revision: Long?): Recorded {
        val restored = if (revision != null) {
            history.firstOrNull { it.revision.number == revision }
        } else {
            history.filter { it.revision.number < current.revision.number }.maxByOrNull { it.revision.number }
        }
        return checkNotNull(restored) {
            if (revision != null) "$target has no revision $revision"
            else "$target has no earlier revision to roll back to"
        }
    }

    private fun history(workload: Workload, live: JsonObject): List<Recorded> {
        val owner = live.obj("metadata").text("uid") ?: return emptyList()
        val labels = live.obj("spec").obj("selector").obj("matchLabels").entries
            .joinToString(",") { (key, value) -> "$key=${(value as? JsonPrimitive)?.content.orEmpty()}" }
        val query = if (labels.isEmpty()) "" else "?labelSelector=" + URLEncoder.encode(labels, Charsets.UTF_8)
        return read(workload.historyPath + query).objects("items")
            .filter { item -> item.controller() == owner }
            .mapNotNull { recorded(workload.kind, it) }
    }

    private fun recorded(kind: WorkloadKind, item: JsonObject): Recorded? {
        val metadata = item.obj("metadata")
        val number = when (kind) {
            WorkloadKind.Deployment -> metadata.obj("annotations").text(RevisionAnnotation)?.toLongOrNull()
            WorkloadKind.StatefulSet, WorkloadKind.DaemonSet -> item.long("revision")
        } ?: return null
        val template = when (kind) {
            WorkloadKind.Deployment -> item.obj("spec").obj("template").withoutLabel(TemplateHashLabel)
            WorkloadKind.StatefulSet, WorkloadKind.DaemonSet ->
                item.obj("data").obj("spec").obj("template").without(Replace)
        }
        val source = Revision(number, metadata.text("name").orEmpty(), metadata.text("uid"))
        return Recorded(source, template, metadata.obj("annotations"))
    }

    private fun patch(kind: WorkloadKind, live: JsonObject, restore: Recorded, version: String) = JsonArray(
        listOfNotNull(
            operation("test", "/metadata/resourceVersion", JsonPrimitive(version)),
            operation("replace", "/spec/template", restore.template),
            annotations(live, restore).takeIf { kind == WorkloadKind.Deployment }
                ?.let { operation("add", "/metadata/annotations", it) },
        ),
    )

    /** Deployment annotations as `kubectl rollout undo` leaves them: bookkeeping kept, the rest from the revision. */
    private fun annotations(live: JsonObject, restore: Recorded) = JsonObject(
        live.obj("metadata").obj("annotations").filterKeys { it in KeptAnnotations } +
            restore.annotations.filterKeys { it !in KeptAnnotations },
    )

    private fun operation(op: String, path: String, value: JsonElement) = buildJsonObject {
        put("op", op)
        put("path", path)
        put("value", value)
    }

    private fun read(path: String): JsonObject? {
        val (status, text) = cluster.request("GET", path)
        if (status == 404) return null
        if (status !in 200..299) {
            throw KubernetesApplyFailure(status, failure("GET", path.substringBefore('?'), status, text))
        }
        return Json.parseToJsonElement(text) as? JsonObject
    }

    private fun send(path: String, patch: JsonArray, target: String): Pair<Int, JsonObject> {
        val (status, text) = cluster.request("PATCH", path, patch.toString(), JsonPatch)
        if (status !in 200..299) throw KubernetesApplyFailure(status, failure("PATCH", target, status, text))
        return status to (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap()))
    }

    private fun failure(method: String, what: String, status: Int, text: String): String {
        val reason = runCatching { Json.parseToJsonElement(text).text("message") }.getOrNull().orEmpty()
        return "Kubernetes answered HTTP $status for $method $what: $reason".trim()
    }

    private fun JsonObject.controller(): String? =
        obj("metadata").objects("ownerReferences").firstOrNull { it.flag("controller") == true }?.text("uid")

    private fun JsonObject.without(key: String) = JsonObject(this - key)

    private fun JsonObject.withoutLabel(label: String): JsonObject {
        val metadata = obj("metadata")
        val labels = metadata.obj("labels")
        if (label !in labels) return this
        return JsonObject(this + ("metadata" to JsonObject(metadata + ("labels" to labels.without(label)))))
    }

    companion object {
        const val JsonPatch = "application/json-patch+json"
        private const val Replace = "\$patch"
        const val RevisionAnnotation = "deployment.kubernetes.io/revision"
        const val TemplateHashLabel = "pod-template-hash"
        val KeptAnnotations = setOf(
            "kubectl.kubernetes.io/last-applied-configuration",
            RevisionAnnotation,
            "deployment.kubernetes.io/revision-history",
            "deployment.kubernetes.io/desired-replicas",
            "deployment.kubernetes.io/max-replicas",
            "deprecated.deployment.rollback.to",
        )
    }
}
