package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.specs.Delivery
import dev.shibasis.dependeasy.model.workers.FleetWorker
import dev.shibasis.dependeasy.model.workers.WorkerConfigurationLayout
import dev.shibasis.dependeasy.model.workers.WorkerDeployment
import dev.shibasis.dependeasy.model.workers.WorkerFleetKernel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkerConfigurationLayoutTest {
    private val standard = "wrangler.dependeasy-prod.json"
    private val generated = "${WorkerConfigurationLayout.GeneratedDirectory}/$standard"

    @Test fun prefersTheNestedFileWithEitherContract() = fixture { root ->
        val old = root.resolve(standard).apply { writeText("{}") }
        assertEquals(old, WorkerConfigurationLayout.configuration(root, generated))
        val current = root.resolve(generated).apply { parentFile.mkdirs(); writeText("{}") }
        assertEquals(current, WorkerConfigurationLayout.configuration(root, standard))
        assertEquals(current, WorkerConfigurationLayout.configuration(root, generated))
        assertEquals(root.resolve("custom.json"), WorkerConfigurationLayout.configuration(root, "custom.json"))
    }

    @Test fun keepsContractPathWhenFilesAreMissing() = fixture { root ->
        assertEquals(root.resolve(standard), WorkerConfigurationLayout.configuration(root, standard))
        assertEquals(root.resolve(generated), WorkerConfigurationLayout.configuration(root, generated))
    }

    @Test fun rejectsAnEscapingConfigurationAndSymbolicLinks() = fixture { root ->
        assertFailsWith<IllegalArgumentException> { WorkerConfigurationLayout.configuration(root, "../other.json") }
        val other = root.resolve("custom.json").apply { writeText("{}") }
        Files.createSymbolicLink(root.resolve(standard).toPath(), other.toPath())
        assertFailsWith<IllegalArgumentException> { WorkerConfigurationLayout.configuration(root, standard) }
    }

    @Test fun relocatesWorkerEntryAndAssetsRelativeToGeneratedConfiguration() = fixture { root ->
        val production = Environment("prod")
        val owner = NodeId("fixture", ":worker", "deploy")
        val worker = FleetWorker(WorkerRef("site", "site"), owner,
            listOf(WorkerDeployment(production, ServiceRef("site-web"))),
            configurationDirectory = WorkerConfigurationLayout.GeneratedDirectory,
            builtEntry = "build/site/worker/index.js")
        val delivery = Delivery(listOf(production), production, Delivery.Cloudflare("testing", emptyList(), false))
        val fleet = KernelSpec.WorkerFleet(delivery, listOf(worker), FileSet(listOf("build/fleet.json")))
        val source = """{"name":"site-web","main":"worker/index.ts","vars":{"MODE":"test"},"assets":{"directory":"build/site/client"},
            "durable_objects":{"bindings":[{"name":"SITE","class_name":"Site"}]}}"""
        val folders = ExternalFolders(root)
        val configurations = mapOf("site/wrangler.json" to source)
        val outputs = WorkerFleetKernel.render(fleet, configurations, folders)
        val config = Json.parseToJsonElement(outputs.getValue("site/$generated")).jsonObject
        val directory = root.resolve("site/$generated").parentFile
        assertEquals(root.resolve("site/build/site/worker/index.js"), directory.resolve(config.getValue("main").jsonPrimitive.content).normalize())
        assertEquals(root.resolve("site/build/site/client"), directory.resolve(
            config.getValue("assets").jsonObject.getValue("directory").jsonPrimitive.content).normalize())
        assertEquals(true.toString(), config.getValue("no_bundle").jsonPrimitive.content)
        val moduleRule = config.getValue("rules").jsonArray.single().jsonObject
        assertEquals("ESModule", moduleRule.getValue("type").jsonPrimitive.content)
        assertEquals(listOf("**/*.js", "**/*.mjs"), moduleRule.getValue("globs").jsonArray.map { it.jsonPrimitive.content })
        val typePath = "site/${WorkerConfigurationLayout.typeConfiguration(generated)}"
        assertEquals("site/${WorkerConfigurationLayout.GeneratedDirectory}/types-wrangler.dependeasy-prod.json", typePath)
        assertEquals(listOf("site/$generated", typePath), WorkerFleetKernel.configurationOutputs(fleet, WorkerFleetKernel.plan(fleet, folders)))
        val types = Json.parseToJsonElement(outputs.getValue(typePath)).jsonObject
        assertEquals(root.resolve("site/worker/index.ts"), directory.resolve(types.getValue("main").jsonPrimitive.content).normalize())
        assertEquals(config - setOf("main", "no_bundle", "find_additional_modules", "base_dir", "rules"), types - "main")

        val explicitRules = Json.parseToJsonElement("""[{"type":"ESModule","globs":["assets/*.js"]}]""")
        val sourceWithRules = JsonObject(Json.parseToJsonElement(source).jsonObject + ("rules" to explicitRules))
        val explicitOutputs = WorkerFleetKernel.render(fleet, mapOf("site/wrangler.json" to sourceWithRules.toString()), folders)
        assertEquals(explicitRules, Json.parseToJsonElement(explicitOutputs.getValue("site/$generated")).jsonObject["rules"])

        val legacy = fleet.copy(workers = listOf(worker.copy(configurationDirectory = ".", builtEntry = null)))
        val legacyOutputs = WorkerFleetKernel.render(legacy, configurations, folders)
        assertEquals(listOf("site/$standard"), WorkerFleetKernel.configurationOutputs(legacy, WorkerFleetKernel.plan(legacy, folders)))
        assertEquals(setOf("build/wrangler.json", "site/$standard", "build/fleet.json"), legacyOutputs.keys)
    }

    private fun fixture(exercise: (File) -> Unit) {
        val root = createTempDirectory("worker-configuration").toFile().canonicalFile
        try {
            exercise(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
