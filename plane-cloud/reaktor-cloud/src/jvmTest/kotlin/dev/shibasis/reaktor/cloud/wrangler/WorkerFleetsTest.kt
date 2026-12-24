package dev.shibasis.reaktor.cloud.wrangler

import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.web.WorkerDeployable
import dev.shibasis.reaktor.cloud.inventory.CloudKind
import dev.shibasis.reaktor.cloud.withConfigCheckout
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class WorkerFleetsTest {
    @Test fun aGeneratedFleetCanCrossLayoutsInEitherDirection() = withConfigCheckout { checkout ->
        declare(checkout.root.resolve(".dependeasy-ownership.json"))
        val legacy = "targets/collector"
        val current = "../infra/collector"
        val config = "wrangler.dependeasy-prod.json"
        fun worker(directory: String) = WorkerDeployable("collector", NodeId("operator", ":workers", "deployCollector"), directory,
            mapOf("prod" to "$directory/$config"), mapOf("prod" to "collector"))
        checkout.put(checkout.workspace, "$legacy/wrangler.json", """{"name":"collector"}""")
        val oldFile = checkout.put(checkout.workspace, "$legacy/$config", """{"name":"collector"}""")
        assertEquals(oldFile, WorkerFleets.configuration(checkout.workspace, worker(current), "prod").first)
        val newFile = checkout.put(checkout.root, "infra/collector/$config", """{"name":"collector"}""")
        assertEquals(oldFile, WorkerFleets.configuration(checkout.workspace, worker(current), "prod").first)
        checkout.put(checkout.root, "infra/collector/wrangler.json", """{"name":"collector"}""")
        assertEquals(newFile.parentFile, WorkerFleets.directory(checkout.workspace, worker(legacy)))
        assertEquals(newFile, WorkerFleets.configuration(checkout.workspace, worker(legacy), "prod").first)
        assertEquals(newFile, WorkerFleets.configuration(checkout.workspace, worker(current), "prod").first)
    }

    @Test fun generatedConfigurationCanMoveWithoutChangingTheSourceDirectory() = withConfigCheckout { checkout ->
        val directory = "worker"
        val legacy = "wrangler.dependeasy-prod.json"
        val nested = "build/dependeasy/wrangler/$legacy"
        fun worker(config: String) = WorkerDeployable("worker", NodeId("operator", ":workers", "deployWorker"), directory,
            mapOf("prod" to "$directory/$config"), mapOf("prod" to "worker"))
        val old = checkout.put(checkout.workspace, "$directory/$legacy", """{"name":"worker"}""")
        assertEquals(old, WorkerFleets.configuration(checkout.workspace, worker(nested), "prod").first)
        val current = checkout.put(checkout.workspace, "$directory/$nested", """{"name":"worker"}""")
        assertEquals(current, WorkerFleets.configuration(checkout.workspace, worker(legacy), "prod").first)
        assertEquals(old.parentFile, WorkerFleets.directory(checkout.workspace, worker(nested)))
    }

    @Test fun inventoryShowsOneWorkerFromThePreferredLocation() = withConfigCheckout { checkout ->
        declare(checkout.root.resolve(".dependeasy-ownership.json"))
        checkout.put(checkout.workspace, "targets/collector/wrangler.json", """{"name":"collector"}""")
        fun worker() = runBlocking { WranglerInventoryProvider(checkout.workspace.toPath()).read() }
            .resources.single { it.kind == CloudKind.Worker }
        assertEquals("targets/collector/wrangler.json", worker().evidence.single().detail)
        checkout.put(checkout.root, "infra/collector/wrangler.json", """{"name":"collector"}""")
        assertEquals("../infra/collector/wrangler.json", worker().evidence.single().detail)
    }

    @Test fun anOwnedWorkerStartsItsInventoryAtTheBuildOwner() = withConfigCheckout { checkout ->
        declare(checkout.root.resolve(".dependeasy-ownership.json"))
        checkout.put(checkout.workspace, "settings.gradle.kts", "")
        checkout.put(checkout.workspace, "wrangler.json", "{}")
        checkout.put(checkout.workspace, "targets/collector/wrangler.json", """{"name":"collector"}""")
        val config = checkout.put(checkout.root, "infra/collector/wrangler.json", """{"name":"collector"}""")
        val provider = requireNotNull(WranglerInventoryProvider.locate(config.parentFile.toPath()))
        val worker = runBlocking { provider.read() }.resources.single { it.kind == CloudKind.Worker }
        assertEquals("../infra/collector/wrangler.json", worker.evidence.single().detail)
    }

    private fun declare(file: java.io.File) = file.writeText("""{
        "privateBuilds":["operator"],"locations":{"operator":{"worker/collector":["infra/collector","operator/targets/collector"]}}
    }""")
}
