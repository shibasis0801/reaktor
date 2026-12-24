package dev.shibasis.reaktor.cloud.inventory

import dev.shibasis.reaktor.cloud.cloudflare.CloudflareLogin
import dev.shibasis.reaktor.cloud.withConfigCheckout
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class CloudInventoryReadsTest {
    @Test fun invalidSharedCredentialsFailIndependently() = withConfigCheckout { checkout ->
        val cf = checkout.root.resolve(CloudflareLogin.SharedTokenFile)
        check(cf.mkdirs())
        val readings = runBlocking { CloudInventoryReads.read(checkout.workspace.path, "synthetic-account", null, null) { null } }
        assertEquals(mapOf(
            "cloudflare" to ProviderHealth("cloudflare", ResourceStatus.Down, "Invalid configuration input at $cf"),
        ), readings.associate { it.provider to it.health })
    }
}
