package dev.shibasis.reaktor.cloud.cloudflare

import dev.shibasis.reaktor.cloud.http.ConfigInputException
import dev.shibasis.reaktor.cloud.withConfigCheckout
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CloudflareLoginTest {
    @Test fun prefersSharedFileWhenEnvMissing() = withConfigCheckout { checkout ->
        val root = checkout.workspace
        val legacy = checkout.put(root, "config/cloudflare.token", "synthetic-old")
        val shared = checkout.put(checkout.root, CloudflareLogin.SharedTokenFile, "synthetic-new")
        fun assertLogin(source: String, token: String, environment: (String) -> String? = { null }) = runBlocking {
            val login = CloudflareLogin.forWorkspace(root, environment)
            assertEquals(source, login.source)
            assertEquals(token, login.token())
        }
        assertLogin(shared.path, "synthetic-new")
        assertLogin("CLOUDFLARE_API_TOKEN", "synthetic-env") { "synthetic-env" }
        assertTrue(legacy.delete())
        assertLogin(shared.path, "synthetic-new")
        checkout.put(root, "config/cloudflare.token", "synthetic-old")
        shared.writeText("# synthetic-without-a-token")
        assertEquals(shared.toPath(), assertFailsWith<ConfigInputException> { CloudflareLogin.forWorkspace(root) { null } }.path)
        assertTrue(shared.delete())
        assertEquals("Wrangler sign-in", CloudflareLogin.forWorkspace(root) { null }.source)
        val scoped = checkout.put(root, "config/mcp/cloudflare.token", "synthetic-scoped")
        assertLogin(scoped.path, "synthetic-scoped")
    }

    @Test fun emptyMcpTokenFallsThroughToWrangler() = withConfigCheckout { checkout ->
        val scoped = checkout.put(checkout.workspace, "config/mcp/cloudflare.token", "synthetic-scoped")
        assertEquals(scoped.path, CloudflareLogin.forWorkspace(checkout.workspace) { null }.source)
        scoped.writeText("# synthetic comment\n")
        assertEquals("Wrangler sign-in", CloudflareLogin.forWorkspace(checkout.workspace) { null }.source)
    }

    @Test fun invalidSavedTokenRecoversThroughExistingSignInOnce() = runBlocking {
        var refreshes = 0
        val login = CloudflareLogin(CloudflareLogin.SharedTokenFile, CloudflareApiToken("invalid"), CloudflareCredentials { refreshes++; "signed-in" })
        val attempts = mutableListOf<String>()
        repeat(2) {
            assertEquals(200, login.authenticated({ token -> attempts += token; if (token == "invalid") 401 else 200 }, { it == 401 }))
        }
        assertEquals(listOf("invalid", "signed-in", "signed-in"), attempts)
        assertEquals(1, refreshes)
        assertEquals("Wrangler sign-in", login.source)
    }

    @Test fun permissionRefusalsKeepTheSelectedCredential() = runBlocking {
        val login = CloudflareLogin("saved", CloudflareApiToken("limited"), CloudflareCredentials { error("Must not replace a permission refusal") })
        assertEquals(403, login.authenticated({ 403 }, { it == 401 }))
        assertEquals("saved", login.source)
    }
}
