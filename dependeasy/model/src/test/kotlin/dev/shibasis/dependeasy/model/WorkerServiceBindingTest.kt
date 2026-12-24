package dev.shibasis.dependeasy.model

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkerServiceBindingTest {
    @Test fun serviceBindingsDefaultToTheProductionEnvironment() {
        assertEquals(emptyList(), differences(local = """{"binding":"API","service":"site-api"}""",
            remote = """{"name":"API","type":"service","service":"site-api","environment":"production"}"""))
        assertEquals(emptyList(), differences(local = """{"binding":"API","service":"site-api","environment":"production"}""",
            remote = """{"name":"API","type":"service","service":"site-api"}"""))
        assertEquals(emptyList(), differences(local = """{"binding":"API","service":"site-api"}""",
            remote = """{"name":"API","type":"service","service":"site-api"}"""))
    }

    @Test fun differentServiceEnvironmentsRemainDifferences() {
        assertEquals(listOf("binding:API"), differences(local = """{"binding":"API","service":"site-api"}""",
            remote = """{"name":"API","type":"service","service":"site-api","environment":"staging"}"""))
        assertEquals(listOf("binding:API"), differences(local = """{"binding":"API","service":"site-api","environment":"staging"}""",
            remote = """{"name":"API","type":"service","service":"site-api","environment":"production"}"""))
        assertEquals(listOf("binding:API"), differences(local = """{"binding":"API","service":"site-api"}""",
            remote = """{"name":"API","type":"service","service":"other-api","environment":"production"}"""))
    }

    private fun differences(local: String, remote: String): List<String> {
        val directory = createTempDirectory("worker-service-binding").toFile().canonicalFile
        try {
            directory.resolve("worker.js").writeText("export default { fetch: () => new Response() }")
            directory.resolve("wrangler.json").writeText("""{"name":"site","main":"worker.js","no_bundle":true,"services":[$local]}""")
            val execution = ProcessExecution(directory.path, Wrangler.Command, emptyList(), emptyList(),
                ToolRef("wrangler", "test"), emptyList(), emptyList())
            val spec = WorkerDeploySpec(NodeId("site", ":workers", "deploySite"), Environment("prod"),
                ServiceRef("site"), execution, "wrangler.json", standaloneEntry = true)
            val provider: (ProcessExecution) -> String = { command ->
                when (command.arguments.first()) {
                    "deployments" -> """[{"versions":[{"version_id":"$version","percentage":100}]}]"""
                    "versions" -> """{"id":"$version","resources":{"script_runtime":{},"bindings":[$remote]}}"""
                    else -> error("Unexpected provider command")
                }
            }
            return WorkerDeployKernel.plan(spec, directory.resolve("bundle"), "revision", "host", provider).differences.map { it.setting }
        } finally {
            directory.deleteRecursively()
        }
    }

    private val version = "00000000-0000-0000-0000-000000000001"
}
