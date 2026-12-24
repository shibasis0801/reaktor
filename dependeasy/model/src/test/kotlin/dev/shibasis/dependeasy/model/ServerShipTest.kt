package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.deploy.ServerOtelFields
import dev.shibasis.dependeasy.model.deploy.ServerPodTemplate
import dev.shibasis.dependeasy.model.deploy.ServerRolloutKernel
import dev.shibasis.dependeasy.model.deploy.ServerRolloutSpec
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class ServerShipTest {
    @Test fun `verify reads readiness and image without patching`() = fixture {
        val plan = plan("verify")
        assertEquals(previous, plan.image)
        val receipt = ServerRolloutKernel.verify(plan, "verify-run", receipts::add)
        assertEquals("verify", receipt.action)
        assertEquals(ReceiptStatus.Succeeded, receipt.result)
        assertEquals(previous, receipt.remoteVersion)
        assertEquals(0, patches())
    }

    @Test fun `changed resource version denies apply before patch`() = fixture {
        val plan = plan(otelOnly = true)
        mark("stale")
        assertFailsWith<IllegalArgumentException> { ServerRolloutKernel.apply(plan, "stale-run", receipts::add) }
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
        assertEquals(0, patches())
    }

    @Test fun `same image rollout preserves unrelated fields and rolls back owned fields`() = fixture {
        val plan = plan(otelOnly = true)
        assertEquals(previous, plan.image)
        assertEquals("old", plan.before.environment.getValue("OTEL_SERVICE_NAME")!!.getValue("value").jsonPrimitive.content)
        assertEquals("new", plan.after.environment.getValue("OTEL_SERVICE_NAME")!!.getValue("value").jsonPrimitive.content)
        val applied = ServerRolloutKernel.apply(plan, "apply-run", receipts::add)
        assertEquals(previous, applied.rollbackTarget)
        assertEquals(1, patches())
        val rollback = plan("rollback", predecessor = applied)
        assertEquals(plan.before, rollback.after)
        val restored = ServerRolloutKernel.rollback(rollback, applied, "rollback-run", receipts::add)
        assertEquals(ReceiptStatus.Succeeded, restored.result)
        assertEquals(2, patches())
        assertEquals("old", plan("verify").before.environment.getValue("OTEL_SERVICE_NAME")!!.getValue("value").jsonPrimitive.content)
        assertContains(root.resolve("deployment.json").readText(), "unmanaged")
    }

    @Test fun `embedded agent and startup probe move with the server image and roll back together`() = fixture(embeddedAgent = true) {
        assertFailsWith<IllegalArgumentException> { plan(otelOnly = true) }
        assertEquals(0, patches())
        val change = plan()
        assertNotNull(change.before.initContainer)
        assertNotNull(change.before.volume)
        assertNotNull(change.before.mount)
        assertNull(change.before.startupProbe)
        assertNull(change.after.initContainer)
        assertNull(change.after.volume)
        assertNull(change.after.mount)
        assertNotNull(change.after.startupProbe)

        val applied = ServerRolloutKernel.apply(change, "apply-embedded", receipts::add)
        assertEquals(change.image, applied.remoteVersion)
        assertEquals(change.after, plan("verify").before)
        val telemetry = plan(otelOnly = true)
        assertEquals(change.after, telemetry.after)

        val rollback = plan("rollback", predecessor = applied)
        ServerRolloutKernel.rollback(rollback, applied, "rollback-embedded", receipts::add)
        val restored = plan("verify")
        assertEquals(previous, restored.image)
        assertEquals(change.before, restored.before)
    }

    @Test fun `failed readiness restores the attested prior digest and fields`() = fixture {
        val plan = plan()
        mark("fail-once")
        val error = assertFailsWith<IllegalStateException> { ServerRolloutKernel.apply(plan, "failed-run", receipts::add) }
        assertContains(error.message.orEmpty(), "prior digest and owned fields restored")
        assertEquals(2, patches())
        assertEquals(previous, plan("verify").image)
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
    }

    @Test fun `failed readiness after a superseding change withholds restore`() = fixture {
        val plan = plan()
        mark("superseded")
        val error = assertFailsWith<IllegalArgumentException> { ServerRolloutKernel.apply(plan, "failed-run", receipts::add) }
        assertContains(error.message.orEmpty(), "superseded")
        assertEquals(1, patches())
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
    }

    @Test fun `rollback refuses a superseded receipt and verify plan cannot apply`() = fixture {
        val plan = plan()
        val receipt = ServerRolloutKernel.apply(plan, "apply-run", receipts::add)
        val rollback = plan("rollback", predecessor = receipt)
        assertFailsWith<IllegalArgumentException> {
            ServerRolloutKernel.rollback(rollback, receipt.copy(run = "other-run"), "rollback-run", receipts::add)
        }
        assertFailsWith<IllegalArgumentException> { ServerRolloutKernel.apply(plan("verify"), "wrong-run", receipts::add) }
        assertEquals(1, patches())
    }

    @Test fun `owned fields cannot seal referenced env or duplicate names`() = fixture {
        val live = root.resolve("deployment.json")
        val original = live.readText()
        live.writeText(original.replace(""""value": "old"""", """"valueFrom": {"secretKeyRef":{"name":"ref","key":"key"}}"""))
        assertFailsWith<IllegalArgumentException> { plan(otelOnly = true) }
        live.writeText(original.replace(""""name": "unmanaged"""", """"name": "OTEL_SERVICE_NAME""""))
        assertFailsWith<IllegalArgumentException> { plan(otelOnly = true) }
        assertEquals(0, patches())
    }

    @Test fun `agent environment stays out of evidence and partial patches`() {
        val state = BuildModelReader.json.parseToJsonElement("""{
            "spec": {"containers": [{"name":"server"}], "initContainers": [{
                "name":"agent", "image":"registry/agent:1", "env":[{"name":"FIXTURE_ONLY","value":"keep"}],
                "envFrom":[{"secretRef":{"name":"unowned"}}]
            }]}
        }""").jsonObject
        val fields = ServerOtelFields(agent = "agent")
        val pod = ServerPodTemplate(state, 0)
        val before = pod.state(fields)
        val agent = assertNotNull(before.initContainer)
        assertTrue("env" !in agent && "envFrom" !in agent)
        assertFailsWith<IllegalArgumentException> { pod.state(fields, declared = true) }
        val after = before.copy(initContainer = JsonObject(agent + ("image" to JsonPrimitive("registry/agent:2"))))
        val patch = pod.patch(after, fields, "same", "same", "uid", "version")
        assertEquals("/spec/template/spec/initContainers/0/image", patch.last().jsonObject.getValue("path").jsonPrimitive.content)
        assertFalse(patch.toString().contains("FIXTURE_ONLY") || patch.toString().contains("unowned"))
        assertFailsWith<IllegalArgumentException> {
            pod.patch(before.copy(initContainer = null), fields, "same", "same", "uid", "version")
        }
    }

    private fun fixture(embeddedAgent: Boolean = false, block: Fixture.() -> Unit) {
        val root = Files.createTempDirectory("server-ship").toFile()
        try { Fixture(root, embeddedAgent).block() } finally { root.deleteRecursively() }
    }

    private class Fixture(val root: File, embeddedAgent: Boolean) {
        val previous = "registry/fixture@sha256:" + "a".repeat(64)
        private val next = "registry/fixture@sha256:" + "b".repeat(64)
        val receipts = mutableListOf<DeployReceipt>()
        private val spec: ServerRolloutSpec

        init {
            val agentOptions = if (embeddedAgent) """,{"name":"JAVA_TOOL_OPTIONS","value":"-XX:ActiveProcessorCount=2 -javaagent:/volume/agent.jar"}""" else ""
            val agentMount = if (embeddedAgent) ""","volumeMounts":[{"name":"agent","mountPath":"/volume"}]""" else ""
            val agentPodFields = if (embeddedAgent) ""","initContainers":[{"name":"agent","image":"registry/agent:1"}],"volumes":[{"name":"agent","emptyDir":{}}]""" else ""
            val deployment = """
                {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"server","namespace":"fixture","uid":"uid",
                  "resourceVersion":"1","generation":1},"spec":{"replicas":1,"strategy":{"type":"RollingUpdate",
                  "rollingUpdate":{"maxSurge":0,"maxUnavailable":1}},"selector":{"matchLabels":{"app":"server"}},
                  "template":{"metadata":{"annotations":{"fixture/version":"1","unrelated":"retained"}},"spec":{"containers":[
                    {"name":"server","image":"$previous","env":[{"name": "OTEL_SERVICE_NAME","value": "old"},
                      {"name": "unmanaged","value":"retained"}$agentOptions]$agentMount}]$agentPodFields}}},
                  "status":{"observedGeneration":1,"updatedReplicas":1,"readyReplicas":1,"availableReplicas":1}}
            """.trimIndent()
            root.resolve("deployment.json").writeText(deployment)
            root.resolve("kubeconfig").writeText("test access")
            val kube = root.resolve("kubectl").apply { writeText(FakeKubectl); setExecutable(true) }
            var declared = deployment.replace("\"old\"", "\"new\"").replace("""{"name":"server","image":""",
                """{"name":"helper","image":"busybox:1"},{"name":"server","image":""")
            var ownership = ServerOtelFields(setOf("fixture/version"), setOf("OTEL_SERVICE_NAME"))
            if (embeddedAgent) {
                declared = declared.replace(agentPodFields, "").replace("/volume/agent.jar", "/workspace/agent.jar")
                    .replace(agentMount, ""","startupProbe":{"httpGet":{"path":"/status","port":"http"},"failureThreshold":30}""")
                ownership = ownership.copy(environment = ownership.environment + "JAVA_TOOL_OPTIONS", agent = "agent", startupProbe = true)
            }
            spec = ServerRolloutSpec(NodeId("fixture", ":", "server"), Environment("fixture"), ServiceRef("server"),
                ProcessExecution(root.absolutePath, kube.absolutePath, emptyList(), emptyList(), ToolRef("kubectl", "test"), emptyList(), emptyList()),
                "kubeconfig", "fixture", "server", "server", "registry/fixture",
                BuildModelReader.json.parseToJsonElement(declared).jsonObject,
                ownership)
        }

        fun plan(action: String = "apply", otelOnly: Boolean = false, predecessor: DeployReceipt? = null) =
            ServerRolloutKernel.plan(spec, next, "git", "runner", action, otelOnly, predecessor)

        fun patches() = root.resolve("calls").readLines().count { it == "patch" }
        fun mark(name: String) { root.resolve(name).writeText("") }
    }

    companion object {
        private val FakeKubectl = """
            #!/usr/bin/env python3
            import json, pathlib, sys
            command, resource, *rest = sys.argv[6:]
            path = pathlib.Path("deployment.json")
            deployment = json.loads(path.read_text())
            metadata = deployment["metadata"]
            container = deployment["spec"]["template"]["spec"]["containers"][0]
            with open("calls", "a") as calls:
                calls.write(command + "\n")
            if command == "get" and resource == "deployment":
                if pathlib.Path("stale").exists():
                    metadata["resourceVersion"] = "stale"
                print(json.dumps(deployment))
            elif command == "get" and resource == "pods":
                print(json.dumps({"items": [{"metadata": {"namespace": "fixture"}, "status": {
                    "containerStatuses": [{"name": "server", "ready": True, "imageID": container["image"]}]}}]}))
            elif command == "patch":
                for step in json.load(sys.stdin):
                    keys = [key.replace("~1", "/").replace("~0", "~") for key in step["path"].split("/")[1:]]
                    value = deployment
                    for key in keys[:-1]:
                        value = value[int(key)] if isinstance(value, list) else value[key]
                    key = int(keys[-1]) if isinstance(value, list) and keys[-1] != "-" else keys[-1]
                    if step["op"] == "test":
                        assert value[key] == step["value"]
                    elif step["op"] == "remove":
                        del value[key]
                    elif isinstance(value, list) and key == "-":
                        value.append(step["value"])
                    else:
                        value[key] = step["value"]
                if "startupProbe" in container:
                    probe = container["startupProbe"]
                    probe.setdefault("successThreshold", 1)
                    probe.setdefault("initialDelaySeconds", 0)
                    probe["httpGet"].setdefault("scheme", "HTTP")
                metadata["resourceVersion"] = str(int(metadata["resourceVersion"]) + 1)
                path.write_text(json.dumps(deployment))
            elif command == "rollout":
                if pathlib.Path("superseded").exists():
                    metadata["uid"] = "other-uid"
                    path.write_text(json.dumps(deployment))
                    sys.exit(1)
                if pathlib.Path("fail-once").exists():
                    pathlib.Path("fail-once").unlink()
                    sys.exit(1)
            else:
                sys.exit(2)
        """.trimIndent()
    }
}
