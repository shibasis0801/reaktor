package dev.shibasis.reaktor.graph.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServiceStitchingTest {
    private fun serviceNode(
        id: String,
        scope: String,
        role: String,
        contract: String,
        attrs: Map<String, String> = emptyMap(),
    ): NodeShape = NodeShape(
        id = id,
        scope = scope,
        label = id,
        type = "ContractNode",
        kind = NodeKind.Service,
        attributes = mapOf("role" to role, "contract" to contract) + attrs,
    )

    @Test
    fun stitchesHttpEnvVariantsBindingsDurableObjectsVpcAndServersStrictly() {
        val shape = GraphShape(
            scopes = listOf(
                ScopeShape("system", "System"),
                ScopeShape("code:app", "App", parent = "system"),
                ScopeShape("code:app/remote", "Remote", parent = "code:app"),
                ScopeShape("code:app/mock", "Mock", parent = "code:app"),
                ScopeShape("island:social.source", "social", parent = "system"),
                ScopeShape("island:chat.source", "chat", parent = "system"),
                ScopeShape("island:chat.source/ChatRoom", "ChatRoom", parent = "system"),
                ScopeShape("island:api-server.source", "api-server", parent = "system"),
            ),
            nodes = listOf(
                // App remote client & in-app mock server (same boundary: must NOT cross-stitch!)
                serviceNode("app:social-client", "code:app/remote", "client", "demo.social", mapOf("baseUrl" to "https://social.example.com")),
                serviceNode("app:social-mock", "code:app/mock", "server", "demo.social"),
                // Social worker serves demo.social on dev host variant, calls ChatRoom DO & VPC graph server & Auth server
                serviceNode(
                    "island:social.source/node/srv",
                    "island:social.source",
                    "server",
                    "demo.social",
                    mapOf("islandHost" to "social.source", "sourceRoutes" to "social-dev.example.com"),
                ),
                serviceNode(
                    "island:social.source/node/chat-client",
                    "island:social.source",
                    "client",
                    "demo.chat",
                    mapOf("islandHost" to "social.source", "transport" to "http", "baseUrl" to "https://chat.example.com"),
                ),
                serviceNode(
                    "island:social.source/node/vpc-client",
                    "island:social.source",
                    "client",
                    "demo.graph",
                    mapOf("islandHost" to "social.source", "transport" to "cloudflare-vpc"),
                ),
                serviceNode(
                    "island:social.source/node/auth-client",
                    "island:social.source",
                    "client",
                    "demo.auth",
                    mapOf("islandHost" to "social.source", "transport" to "http", "baseUrl" to "https://api.example.com"),
                ),
                // Nested Durable Object inherits parent worker's dev route
                serviceNode(
                    "island:chat.source/ChatRoom/node/srv",
                    "island:chat.source/ChatRoom",
                    "server",
                    "demo.chat",
                    mapOf("islandHost" to "chat.source/ChatRoom", "sourceRoutes" to "chat-dev.example.com"),
                ),
                // Binding link with .binding suffix
                serviceNode(
                    "island:chat.source/node/social-binding",
                    "island:chat.source",
                    "client",
                    "demo.social",
                    mapOf("islandHost" to "chat.source", "baseUrl" to "https://SOCIAL_SERVICE.binding"),
                ),
                // JVM/Spring server hosts demo.auth & demo.graph
                serviceNode(
                    "island:api-server.source/node/auth",
                    "island:api-server.source",
                    "server",
                    "demo.auth",
                    mapOf("islandHost" to "api-server.source", "sourceRoutes" to "api.example.com"),
                ),
                serviceNode(
                    "island:api-server.source/node/graph",
                    "island:api-server.source",
                    "server",
                    "demo.graph",
                    mapOf("islandHost" to "api-server.source", "sourceRoutes" to "api.example.com"),
                ),
            ),
            wires = emptyList(),
            routes = emptyList(),
        )

        val result = shape.stitchServiceContracts()
        assertEquals(5, result.stitches.size, "Expected all 5 cross-boundary service calls stitched: ${result.stitches}")

        val byClient = result.stitches.associateBy { it.clientId }
        assertEquals("island:social.source/node/srv", byClient.getValue("app:social-client").serverId)
        assertEquals("https", byClient.getValue("app:social-client").transport)

        assertEquals("island:chat.source/ChatRoom/node/srv", byClient.getValue("island:social.source/node/chat-client").serverId)
        assertEquals("https", byClient.getValue("island:social.source/node/chat-client").transport)

        assertEquals("island:api-server.source/node/graph", byClient.getValue("island:social.source/node/vpc-client").serverId)
        assertEquals("vpc", byClient.getValue("island:social.source/node/vpc-client").transport)

        assertEquals("island:api-server.source/node/auth", byClient.getValue("island:social.source/node/auth-client").serverId)
        assertEquals("https", byClient.getValue("island:social.source/node/auth-client").transport)

        assertEquals("island:social.source/node/srv", byClient.getValue("island:chat.source/node/social-binding").serverId)
        assertEquals("binding", byClient.getValue("island:chat.source/node/social-binding").transport)

        // Idempotent: re-stitching produces zero duplicate wires
        val restitched = result.shape.stitchServiceContracts()
        assertTrue(restitched.stitches.isEmpty())
        assertEquals(result.shape.wires.size, restitched.shape.wires.size)
    }

    @Test
    fun rejectsAmbiguousOrMismatchedHostsWithoutInventingEdges() {
        val shape = GraphShape(
            scopes = listOf(
                ScopeShape("system", "System"),
                ScopeShape("app", "App", parent = "system"),
                ScopeShape("island:one.test", "one", parent = "system"),
                ScopeShape("island:two.test", "two", parent = "system"),
            ),
            nodes = listOf(
                serviceNode("c1", "app", "client", "demo.api"),
                serviceNode("c2", "app", "client", "demo.other", mapOf("baseUrl" to "https://wrong.test")),
                serviceNode("s1", "island:one.test", "server", "demo.api", mapOf("islandHost" to "one.test")),
                serviceNode("s2", "island:two.test", "server", "demo.api", mapOf("islandHost" to "two.test")),
                serviceNode("s3", "island:one.test", "server", "demo.other", mapOf("islandHost" to "one.test")),
            ),
            wires = emptyList(),
            routes = emptyList(),
        )
        val result = shape.stitchServiceContracts()
        assertTrue(result.stitches.isEmpty(), "Must never invent ambiguous or mismatched host stitches: ${result.stitches}")
    }
}
