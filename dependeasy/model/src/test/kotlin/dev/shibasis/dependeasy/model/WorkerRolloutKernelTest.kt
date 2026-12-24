package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.web.WorkerDeployable
import dev.shibasis.dependeasy.model.web.WorkerFleetContract
import dev.shibasis.dependeasy.model.workers.WorkerDeployment
import dev.shibasis.dependeasy.model.workers.WorkerTopologyKernel
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class WorkerRolloutKernelTest {
    @Test fun `worker deploy kernel plans and applies gradual traffic splits and halts to zero`() {
        val dir = Files.createTempDirectory("worker-split").toFile().canonicalFile
        try {
            dir.resolve("worker.js").writeText("export default { fetch: () => new Response('ok') }")
            dir.resolve("wrangler.json").writeText("""{"name":"api","main":"worker.js","no_bundle":true}""")
            val spec = WorkerDeploySpec(
                NodeId("app", ":workers", "deployApi"), Environment("prod"), ServiceRef("api"),
                ProcessExecution(dir.path, Wrangler.Command, emptyList(), emptyList(), ToolRef("wrangler", "test"), emptyList(), emptyList()),
                "wrangler.json", standaloneEntry = true,
            )
            val v1 = "00000000-0000-0000-0000-000000000001"
            val v2 = "00000000-0000-0000-0000-000000000002"
            var activeJson = """[{"versions":[{"version_id":"$v1","percentage":100}]}]"""
            val commands = mutableListOf<List<String>>()
            val execute: (ProcessExecution) -> String = { exec ->
                commands += exec.arguments
                when (exec.arguments.take(2)) {
                    listOf("deployments", "list") -> activeJson
                    listOf("versions", "upload") -> "Uploaded version ID: $v2"
                    listOf("versions", "deploy") -> {
                        val allocations = exec.arguments.drop(2).takeWhile { !it.startsWith("--") }.map { token ->
                            val (id, pct) = token.split("@")
                            """{"version_id":"$id","percentage":${pct.removeSuffix("%")}}"""
                        }
                        activeJson = """[{"versions":[${allocations.joinToString(",")}]}]"""
                        "ok"
                    }
                    else -> """{"id":"$v1","resources":{"script_runtime":{},"bindings":[]}}"""
                }
            }
            val receipts = mutableListOf<DeployReceipt>()
            val basePlan = WorkerDeployKernel.plan(spec, dir.resolve("bundle"), "abcdef1", "host", execute)
            val uploadReceipt = WorkerDeployKernel.uploadVersion(basePlan, "upload-run-1", execute, receipts::add)
            assertEquals(v2, uploadReceipt.remoteVersion)

            val split25 = WorkerDeployKernel.planSplit(spec, v2, 25, "abcdef1", "host", basePlan.artifactDigest, execute)
            val splitReceipt = WorkerDeployKernel.deploySplit(split25, "split-run-25", execute, receipts::add)
            assertEquals(ReceiptStatus.Succeeded, splitReceipt.result)
            assertEquals(setOf(VersionAllocation(v1, 75.0), VersionAllocation(v2, 25.0)), WorkerDeployKernel.activeSplit(spec, execute).allocations.toSet())

            val haltPlan = WorkerDeployKernel.planSplit(spec, v2, 0, "abcdef1", "host", basePlan.artifactDigest, execute)
            val haltReceipt = WorkerDeployKernel.deploySplit(haltPlan, "halt-run-00", execute, receipts::add)
            assertEquals("halt-split", haltReceipt.action)
            assertEquals(v1, WorkerDeployKernel.activeSplit(spec, execute).singleFullVersion)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `worker topology kernel classifies atomic rollouts and resolves producer-first fleet order`() {
        val prod = Environment("prod")
        val fleet = WorkerFleetContract(
            schema = 1,
            workers = listOf(
                WorkerDeployable(
                    name = "consumer",
                    node = NodeId("app", ":workers", "deployConsumer"),
                    directory = "services/consumer",
                    configurations = emptyMap(),
                    services = emptyMap(),
                    deployments = listOf(WorkerDeployment(prod, ServiceRef("consumer"))),
                    settings = mapOf("prod" to BuildModelReader.json.parseToJsonElement("""{"services":[{"binding":"CFG","service":"config"}]}""").jsonObject),
                ),
                WorkerDeployable(
                    name = "config",
                    node = NodeId("app", ":workers", "deployConfig"),
                    directory = "services/config",
                    configurations = emptyMap(),
                    services = emptyMap(),
                    deployments = listOf(WorkerDeployment(prod, ServiceRef("config"))),
                    settings = mapOf("prod" to JsonObject(emptyMap())),
                ),
                WorkerDeployable(
                    name = "cronWorker",
                    node = NodeId("app", ":workers", "deployCron"),
                    directory = "services/cron",
                    configurations = emptyMap(),
                    services = emptyMap(),
                    deployments = listOf(WorkerDeployment(prod, ServiceRef("cronWorker"))),
                    settings = mapOf("prod" to BuildModelReader.json.parseToJsonElement("""{"triggers":{"crons":["*/5 * * * *"]},"migrations":[{"tag":"v1"}]}""").jsonObject),
                ),
            ),
        )
        assertIs<RolloutStrategy.Gradual>(WorkerTopologyKernel.classifyRollout(fleet, "config", prod))
        val workflowChange = WorkerTopologyKernel.classifyRollout(fleet, "config", prod, workflowDigestChanged = true)
        assertIs<RolloutStrategy.Atomic>(workflowChange)
        assertContains(workflowChange.reason, "workflow")
        val cronDo = WorkerTopologyKernel.classifyRollout(fleet, "cronWorker", prod)
        assertIs<RolloutStrategy.Atomic>(cronDo)
        assertContains(cronDo.reason, "Durable Object migrations")
        assertContains(cronDo.reason, "cron triggers")

        val order = WorkerTopologyKernel.fleetOrder(fleet, prod)
        assertTrue(order.indexOf("config") < order.indexOf("consumer"))
    }
}
