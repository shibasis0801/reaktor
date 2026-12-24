package dev.shibasis.dependeasy.model

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StandaloneWorkerPlanTest {
    @Test fun sealsAndVerifiesAStandaloneEntryWithoutRunningDeploy() = withWorker { root, spec ->
        val invocations = mutableListOf<String>()
        val execute: (ProcessExecution) -> String = {
            invocations += it.arguments.first()
            readProvider(it)
        }
        val plan = WorkerDeployKernel.plan(spec, root.resolve("bundle"), "revision", "host", execute)
        assertEquals(root.resolve("worker.js").readText(), File(requireNotNull(plan.entry)).readText())
        assertEquals(version, plan.previousVersion)
        assertEquals(listOf("assets", "routes"), plan.unobservedSettings)
        assertEquals(emptyList(), plan.differences)
        val receipts = mutableListOf<DeployReceipt>()
        assertEquals(version, WorkerDeployKernel.verify(plan, "verify-run", execute, receipts::add).remoteVersion)
        assertEquals(listOf("deployments", "versions", "deployments"), invocations)

        val asset = root.resolve("assets/app.js.br")
        asset.appendText("changed")
        assertEquals("Bundle or assets changed after planning", assertFailsWith<IllegalArgumentException> {
            WorkerDeployKernel.verify(plan, "changed-assets", execute, receipts::add)
        }.message)
        asset.writeText("compressed")
        File(requireNotNull(plan.entry)).appendText("changed")
        assertEquals("Bundle or assets changed after planning", assertFailsWith<IllegalArgumentException> {
            WorkerDeployKernel.verify(plan, "changed-entry", execute, receipts::add)
        }.message)
        File(requireNotNull(plan.entry)).writeText(root.resolve("worker.js").readText())
        val config = root.resolve(spec.configuration)
        val originalConfig = config.readText()
        config.appendText("\n")
        assertEquals("Configuration changed after planning", assertFailsWith<IllegalArgumentException> {
            WorkerDeployKernel.verify(plan, "changed-config", execute, receipts::add)
        }.message)
        assertEquals(listOf("deployments", "versions", "deployments"), invocations)
        config.writeText(originalConfig)

        val changedVersion: (ProcessExecution) -> String = { readProvider(it).replace(version, secondVersion) }
        assertEquals("Live version changed after planning", assertFailsWith<IllegalArgumentException> {
            WorkerDeployKernel.verify(plan, "changed-version", changedVersion, receipts::add)
        }.message)
    }

    @Test fun refusesAdditionalModulesAndEscapingEntries() = withWorker { root, spec ->
        val config = root.resolve(spec.configuration)
        val original = config.readText()
        config.writeText(original.replace("\"no_bundle\":true", "\"no_bundle\":true,\"find_additional_modules\":true"))
        assertEquals("A standalone entry requires no_bundle and no additional modules or build",
            assertFailsWith<IllegalArgumentException> {
                WorkerDeployKernel.plan(spec, root.resolve("bundle"), "revision", "host", ::readProvider)
            }.message)
        config.writeText(original.replace("\"worker.js\"", "\"../worker.js\""))
        assertEquals("A standalone entry must be a relative JavaScript file inside the Worker directory",
            assertFailsWith<IllegalArgumentException> {
                WorkerDeployKernel.plan(spec, root.resolve("bundle"), "revision", "host", ::readProvider)
            }.message)
    }

    private fun readProvider(execution: ProcessExecution): String = when (execution.arguments.first()) {
        "deployments" -> """[{"versions":[{"version_id":"$version","percentage":100}]}]"""
        "versions" -> """{"id":"$version","resources":{"script_runtime":{},"bindings":[]}}"""
        else -> error("Unexpected provider command")
    }

    private fun withWorker(run: (File, WorkerDeploySpec) -> Unit) {
        val directory = createTempDirectory("standalone-worker").toFile().canonicalFile
        try {
            directory.resolve("worker.js").writeText("export default { fetch: () => new Response() }")
            directory.resolve("assets").mkdir()
            directory.resolve("assets/app.js.br").writeText("compressed")
            directory.resolve("wrangler.json").writeText(
                """{"name":"site","main":"worker.js","no_bundle":true,"assets":{"directory":"assets"},"routes":[]}""",
            )
            val execution = ProcessExecution(directory.path, Wrangler.Command, emptyList(), emptyList(),
                ToolRef("wrangler", "test"), emptyList(), emptyList())
            run(directory, WorkerDeploySpec(NodeId("site", ":workers", "deploySite"), Environment("prod"),
                ServiceRef("site"), execution, "wrangler.json", standaloneEntry = true))
        } finally {
            directory.deleteRecursively()
        }
    }

    private val version = "00000000-0000-0000-0000-000000000001"
    private val secondVersion = "00000000-0000-0000-0000-000000000002"
}
