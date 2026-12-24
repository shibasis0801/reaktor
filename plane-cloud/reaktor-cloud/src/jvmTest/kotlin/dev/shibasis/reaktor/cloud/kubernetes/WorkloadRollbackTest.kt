package dev.shibasis.reaktor.cloud.kubernetes

import dev.shibasis.dependeasy.files.deleteTreeSafely
import dev.shibasis.reaktor.cloud.InfrastructureSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkloadRollbackTest {
    private class Cluster {
        @Volatile var version = "100"
        @Volatile var paused = false
        val patches = mutableListOf<String>()
    }

    private val api = Workload(WorkloadKind.Deployment, "dev", "api")

    private fun deployment(cluster: Cluster, image: String = "api:3") = """
        {"kind":"Deployment","metadata":{"name":"api","namespace":"dev","uid":"d1","resourceVersion":"${cluster.version}",
          "annotations":{"deployment.kubernetes.io/revision":"3","kubernetes.io/change-cause":"three"}},
         "spec":{"paused":${cluster.paused},"selector":{"matchLabels":{"app":"api"}},
          "template":{"metadata":{"labels":{"app":"api"}},"spec":{"containers":[{"name":"api","image":"$image"}]}}}}
    """.trimIndent()

    private fun replicaSet(name: String, revision: Int, owner: String = "d1") = """
        {"metadata":{"name":"$name","uid":"$name-uid","annotations":{"deployment.kubernetes.io/revision":"$revision",
          "kubernetes.io/change-cause":"change $revision"},"ownerReferences":[{"uid":"$owner","controller":true}]},
         "spec":{"template":{"metadata":{"labels":{"app":"api","pod-template-hash":"h$revision"}},
          "spec":{"containers":[{"name":"api","image":"api:$revision"}]}}}}
    """.trimIndent()

    private val statefulSet = """
        {"kind":"StatefulSet","metadata":{"name":"db","namespace":"dev","uid":"s1","resourceVersion":"7"},
         "spec":{"selector":{"matchLabels":{"app":"db"}},
          "template":{"metadata":{"labels":{"app":"db"}},"spec":{"containers":[{"name":"db","image":"db:2"}]}}}}
    """.trimIndent()

    private fun controllerRevision(revision: Int) = """
        {"metadata":{"name":"db-$revision","uid":"cr$revision","ownerReferences":[{"uid":"s1","controller":true}]},"revision":$revision,
         "data":{"spec":{"template":{"${'$'}patch":"replace","metadata":{"labels":{"app":"db"}},
          "spec":{"containers":[{"name":"db","image":"db:$revision"}]}}}}}
    """.trimIndent()

    private fun dispatch(cluster: Cluster, request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty()
        val body = when {
            request.getHeader("Authorization") != "Bearer fixture-token" -> return MockResponse().setResponseCode(401)
            request.method == "PATCH" -> return patched(cluster, request, path)
            path == "/apis/apps/v1/namespaces/dev/deployments/api" -> deployment(cluster)
            path == "/apis/apps/v1/namespaces/dev/replicasets?labelSelector=app%3Dapi" ->
                """{"items":[${replicaSet("api-1", 1)},${replicaSet("api-2", 2)},${replicaSet("api-3", 3)},${replicaSet("other", 9, "x")}]}"""
            path == "/apis/apps/v1/namespaces/dev/statefulsets/db" -> statefulSet
            path == "/apis/apps/v1/namespaces/dev/controllerrevisions?labelSelector=app%3Ddb" ->
                """{"items":[${controllerRevision(1)},${controllerRevision(2)}]}"""
            else -> return MockResponse().setResponseCode(404).setBody("""{"message":"not found"}""")
        }
        return MockResponse().setBody(body)
    }

    private fun patched(cluster: Cluster, request: RecordedRequest, path: String): MockResponse {
        val patch = Json.parseToJsonElement(request.body.readUtf8()).jsonArray
        synchronized(cluster.patches) { cluster.patches += "$path ${request.getHeader("Content-Type")}" }
        val stateful = "/statefulsets/" in path
        if (patch.first().jsonObject.getValue("value").jsonPrimitive.content != if (stateful) "7" else cluster.version) {
            return MockResponse().setResponseCode(422).setBody("""{"message":"testing value /metadata/resourceVersion failed"}""")
        }
        if (stateful) return MockResponse().setBody(statefulSet.replace("db:2", "db:1"))
        val image = patch[1].jsonObject.getValue("value").jsonObject.getValue("spec").jsonObject.getValue("containers")
            .jsonArray.single().jsonObject.getValue("image").jsonPrimitive.content
        if ("dryRun" !in path) cluster.version = "101"
        return MockResponse().setBody(deployment(cluster, image))
    }

    private fun rollback(check: (WorkloadRollback, Cluster) -> Unit) {
        val folder = Files.createTempDirectory("workload-rollback").toFile()
        val cluster = Cluster()
        try {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = dispatch(cluster, request)
                }
                server.start()
                val kubeconfig = File(folder, "kubeconfig").apply { writeText("""
                    apiVersion: v1
                    kind: Config
                    clusters: [{name: fixture, cluster: {server: "${server.url("/").toString().trimEnd('/')}"}}]
                    users: [{name: fixture, user: {token: fixture-token}}]
                    contexts: [{name: fixture, context: {cluster: fixture, user: fixture}}]
                    current-context: fixture
                """.trimIndent()) }
                InfrastructureSession().use { session -> check(WorkloadRollback(KubernetesJvmClient(kubeconfig, session)), cluster) }
            }
        } finally {
            folder.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun plansThePreviousRevisionOfItsOwnReplicaSetsWithAServerDryRun() = rollback { rollback, cluster ->
        val plan = rollback.plan(api)
        assertEquals(3L, plan.from.number)
        assertEquals("api-2", plan.to.source)
        assertEquals(2L, plan.to.number)
        assertEquals("100", plan.write.liveVersion)
        assertEquals(listOf("spec.template.spec.containers[0].image"), plan.write.changes.map { it.path })
        assertEquals(JsonPrimitive("api:2"), plan.write.changes.single().after)
        val patch = plan.write.request.body as JsonArray
        assertEquals(listOf("test", "replace", "add"), patch.map { it.jsonObject.getValue("op").jsonPrimitive.content })
        val template = patch[1].jsonObject.getValue("value").jsonObject
        assertFalse("pod-template-hash" in template.getValue("metadata").jsonObject.getValue("labels").jsonObject)
        val annotations = patch[2].jsonObject.getValue("value").jsonObject
        assertEquals(JsonPrimitive("3"), annotations["deployment.kubernetes.io/revision"], "the revision counter is the controller's")
        assertEquals(JsonPrimitive("change 2"), annotations["kubernetes.io/change-cause"])
        assertEquals(listOf("/apis/apps/v1/namespaces/dev/deployments/api?dryRun=All ${WorkloadRollback.JsonPatch}"), cluster.patches)
    }

    @Test fun appliesOnlyTheApprovedPlanAndNamesTheNewVersion() = rollback { rollback, cluster ->
        val plan = rollback.plan(api)
        assertFailsWith<IllegalStateException> { rollback.apply(plan, "0".repeat(64)) }
        val receipt = rollback.apply(plan, plan.write.digest)
        assertEquals("101", receipt.remoteVersion)
        assertEquals(plan.write.digest, receipt.digest)
        assertEquals(1, cluster.patches.count { "dryRun" !in it })
    }

    @Test fun aWorkloadThatChangedSincePlanningGetsAnotherDigestAndTheServerRefusesTheOldPatch() = rollback { rollback, cluster ->
        val plan = rollback.plan(api)
        cluster.version = "105"
        assertNotEquals(plan.write.digest, rollback.plan(api).write.digest)
        val refused = assertFailsWith<KubernetesApplyFailure> { rollback.apply(plan, plan.write.digest) }
        assertEquals(422, refused.status)
        assertTrue("resourceVersion" in refused.message.orEmpty())
    }

    @Test fun refusesARollbackThatChangesNothingOrCannotBeFound() = rollback { rollback, cluster ->
        assertTrue("already runs" in assertFailsWith<IllegalStateException> { rollback.plan(api, revision = 3) }.message.orEmpty())
        assertTrue("no revision 9" in assertFailsWith<IllegalStateException> { rollback.plan(api, revision = 9) }.message.orEmpty())
        assertFailsWith<KubernetesApplyFailure> { rollback.plan(Workload(WorkloadKind.Deployment, "dev", "missing")) }
        cluster.paused = true
        assertTrue("paused" in assertFailsWith<IllegalStateException> { rollback.plan(api) }.message.orEmpty())
        assertTrue(cluster.patches.isEmpty())
    }

    @Test fun aStatefulSetRestoresItsControllerRevisionTemplate() = rollback { rollback, _ ->
        val plan = rollback.plan(Workload(WorkloadKind.StatefulSet, "dev", "db"))
        assertEquals(1L, plan.to.number)
        assertEquals("cr1", plan.to.uid)
        val patch = plan.write.request.body as JsonArray
        assertEquals(2, patch.size, "only a Deployment carries its annotations back")
        val template = patch[1].jsonObject.getValue("value") as JsonObject
        assertFalse("\$patch" in template)
    }

    @Test fun workloadNamesCannotEscapeTheirPath() {
        assertFailsWith<IllegalArgumentException> { Workload(WorkloadKind.Deployment, "dev/../kube-system", "api") }
        assertFailsWith<IllegalArgumentException> { Workload(WorkloadKind.Deployment, "dev", "api?dryRun=None") }
        assertEquals("k8s:dev/DaemonSet/agent", Workload(WorkloadKind.DaemonSet, "dev", "agent").target)
    }
}
