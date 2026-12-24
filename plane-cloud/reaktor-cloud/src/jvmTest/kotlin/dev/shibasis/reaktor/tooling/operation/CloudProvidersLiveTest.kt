package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.cloud.InfrastructureSession
import dev.shibasis.reaktor.cloud.api.CloudApis
import dev.shibasis.reaktor.cloud.google.PubSubJvmClient
import dev.shibasis.reaktor.cloud.google.PubSubQuery
import dev.shibasis.reaktor.cloud.google.PubSubReadAction
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CloudProvidersLiveTest {
    @Test
    fun existingSignInsReadCloudflareGoogleCloudAndPubSub() = runBlocking {
        val root = System.getenv("REAKTOR_CLOUD_LIVE_ROOT")
            ?.let(::File)
            ?.takeIf(File::isDirectory)
            ?: return@runBlocking
        val apis = CloudApis(root)
        val keys = listOf(
            "cloudflare:worker-script-list-workers",
            "gcp:compute.v1:compute.instances.aggregatedList",
        )
        for (key in keys) {
            val response = apis.call(key, JsonObject(emptyMap()))
            println("$key: HTTP ${response.status}")
            assertTrue(response.ok, "$key: HTTP ${response.status}; ${apis.refusal(key, response)}")
        }
        InfrastructureSession().use { session ->
            val project = requireNotNull(apis.googleProject())
            val connection = DatabaseConnection.GoogleProject(
                project = project,
                credentialFile = File(root, "config/absent-live-test-credential.json").path,
            )
            val receipt = PubSubJvmClient(session).read(
                connection = connection,
                query = PubSubQuery(action = PubSubReadAction.Topics),
                limit = 1,
            )
            assertEquals("PubSub", receipt.provider)
            println("Pub/Sub: authenticated catalog read succeeded")
        }
    }
}
