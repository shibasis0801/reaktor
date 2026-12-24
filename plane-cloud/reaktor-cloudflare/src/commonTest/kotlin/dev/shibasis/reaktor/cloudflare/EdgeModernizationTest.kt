package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.cloudflare.ai.AiChatMessage
import dev.shibasis.reaktor.cloudflare.ai.AiChatRequest
import dev.shibasis.reaktor.cloudflare.ai.AiGateway
import dev.shibasis.reaktor.cloudflare.ai.AiInvocationOutput
import dev.shibasis.reaktor.cloudflare.ai.AiModelInvoker
import dev.shibasis.reaktor.cloudflare.ai.AiModelRoute
import dev.shibasis.reaktor.cloudflare.ai.AiSpendCap
import dev.shibasis.reaktor.cloudflare.ai.AiSpendCapExceededException
import dev.shibasis.reaktor.cloudflare.ai.AiStreamChunk
import dev.shibasis.reaktor.cloudflare.ai.GenAiTelemetryEvent
import dev.shibasis.reaktor.cloudflare.mcp.MCP_PROTOCOL_VERSION_LATEST
import dev.shibasis.reaktor.cloudflare.mcp.McpCallOutcome
import dev.shibasis.reaktor.cloudflare.mcp.McpExposure
import dev.shibasis.reaktor.cloudflare.mcp.McpToolPolicy
import dev.shibasis.reaktor.cloudflare.mcp.McpToolRegistration
import dev.shibasis.reaktor.cloudflare.mcp.WorkerMcpDispatcher
import dev.shibasis.reaktor.cloudflare.security.JwtAudienceGuard
import dev.shibasis.reaktor.cloudflare.security.SyncClockGuard
import dev.shibasis.reaktor.cloudflare.vector.SecuredVectorIndex
import dev.shibasis.reaktor.cloudflare.vector.TenantNamespace
import dev.shibasis.reaktor.cloudflare.vector.VectorEntry
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchHit
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchOptions
import dev.shibasis.reaktor.cloudflare.vector.VectorSearchResult
import dev.shibasis.reaktor.cloudflare.vector.VectorStoreBackend
import dev.shibasis.reaktor.cloudflare.vector.VectorWriteResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EdgeModernizationTest {

    @Test
    fun mcpNegotiates2026ProtocolVersion() = runTest {
        val server = WorkerMcpDispatcher("edge-mcp", "2.0.0")
        val init2026Request =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2026-07-28"}}"""
        val init2026 = Json.parseToJsonElement(server.handleRequest(init2026Request))
            .jsonObject["result"]!!.jsonObject
        assertEquals(MCP_PROTOCOL_VERSION_LATEST, init2026["protocolVersion"]!!.jsonPrimitive.content)

        val unsupportedRequest =
            """{"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"1999-01-01"}}"""
        val initUnsupported = Json.parseToJsonElement(server.handleRequest(unsupportedRequest))
            .jsonObject["result"]!!.jsonObject
        assertEquals("2026-07-28", initUnsupported["protocolVersion"]!!.jsonPrimitive.content)
    }

    @Test
    fun mcpEnforcesExposureAndPropagatesAuthContext() = runTest {
        val server = WorkerMcpDispatcher("edge-mcp", "2.0.0")
        var observedPrincipal: String? = null
        server.register(
            McpToolRegistration(
                name = "health",
                description = "Public health check",
                inputSchema = JsonObject(emptyMap()),
                policy = McpToolPolicy(exposure = McpExposure.PUBLIC),
                handler = { McpCallOutcome.Text("ok") },
            ),
        )
        server.register(
            McpToolRegistration(
                name = "tenant_query",
                description = "Tenant scoped query",
                inputSchema = JsonObject(emptyMap()),
                policy = McpToolPolicy(exposure = McpExposure.TENANT_SCOPED, requiredCapability = "data:read"),
                handler = { inv ->
                    observedPrincipal = "${inv.auth?.principal?.id}@${inv.auth?.tenantId}:${inv.protocolVersion}"
                    McpCallOutcome.Text(observedPrincipal!!)
                },
            ),
        )

        val unauthList = Json.parseToJsonElement(
            server.handleRequest("""{"jsonrpc":"2.0","id":3,"method":"tools/list"}"""),
        ).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(listOf("health"), unauthList.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        val deniedCall = Json.parseToJsonElement(
            server.handleRequest("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"tenant_query"}}"""),
        ).jsonObject["result"]!!.jsonObject
        assertTrue(deniedCall["isError"]!!.jsonPrimitive.boolean)

        val caller = AuthContext(
            principal = PrincipalRef("user-7", PrincipalKind.USER),
            appId = "app-1",
            tenantId = "tenant-alpha",
            audience = "edge-mcp",
            permissions = setOf(PermissionRef(name = "data:read")),
            method = AuthMethod.ACCESS_TOKEN,
        )
        val allowedCall = Json.parseToJsonElement(
            server.handleRequest(
                body = """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"tenant_query"}}""",
                auth = caller,
                headerProtocolVersion = "2026-07-28",
            ),
        ).jsonObject["result"]!!.jsonObject
        assertEquals(null, allowedCall["isError"])
        assertEquals("user-7@tenant-alpha:2026-07-28", observedPrincipal)
    }

    private fun caller(tenant: String) = AuthContext(
        principal = PrincipalRef("user", PrincipalKind.USER),
        appId = "app",
        audience = "edge",
        tenantId = tenant,
        permissions = setOf("ai:invoke", "vector:read", "vector:write").map { PermissionRef(name = it) }.toSet(),
        method = AuthMethod.ACCESS_TOKEN,
    )

    @Test
    fun sameDocumentIdCannotOverwriteOrDeleteAnotherTenant() = runTest {
        val backend = InMemoryVectorBackend()
        val first = SecuredVectorIndex(backend, caller("alpha"))
        val second = SecuredVectorIndex(backend, caller("beta"))
        val document = VectorEntry("same", listOf(1.0))
        assertEquals(listOf("same"), first.insert(listOf(document)).ids)
        second.upsert(listOf(document.copy(values = listOf(2.0))))
        assertEquals(listOf(1.0), first.get(listOf("same")).single().values)
        val hit = second.query(listOf(1.0), returnMetadata = false).matches.single()
        assertEquals(null, hit.values)
        assertEquals(null, hit.metadata)
        assertEquals(listOf("same"), second.delete(listOf("same")).ids)
        assertEquals("same", first.get(listOf("same")).single().id)
        backend.stripMetadata = true
        assertTrue(first.get(listOf("same")).isEmpty())
        assertTrue(first.delete(listOf("same")).ids.isEmpty())
        assertTrue(first.query(listOf(1.0)).matches.isEmpty())
    }

    @Test
    fun vectorOperationsRequireAuthenticatedTenantAndSeparateCapabilities() = runTest {
        val backend = InMemoryVectorBackend()
        val caller = caller("alpha")
        fun withPermission(name: String) = caller.copy(permissions = setOf(PermissionRef(name = name)))
        val readOnly = SecuredVectorIndex(backend, withPermission("vector:read"))
        val writeOnly = SecuredVectorIndex(backend, withPermission("vector:write"))
        val vectors = listOf(VectorEntry("doc", listOf(1.0)))
        assertFailsWith<IllegalArgumentException> { readOnly.insert(vectors) }
        assertFailsWith<IllegalArgumentException> { readOnly.upsert(vectors) }
        assertFailsWith<IllegalArgumentException> { readOnly.delete(listOf("doc")) }
        assertFailsWith<IllegalArgumentException> { writeOnly.get(listOf("doc")) }
        assertFailsWith<IllegalArgumentException> { writeOnly.query(listOf(1.0)) }
        assertFailsWith<IllegalArgumentException> { SecuredVectorIndex(backend, caller.copy(tenantId = null)) }
        assertFailsWith<IllegalArgumentException> {
            SecuredVectorIndex(backend, caller.copy(method = AuthMethod.ANONYMOUS)).query(listOf(1.0))
        }
        assertEquals(null, backend.lastQueryOptions)
        writeOnly.upsert(vectors)
        assertEquals("doc", readOnly.get(listOf("doc")).single().id)
    }

    @Test
    fun securedVectorIndexEnforcesMandatoryTenantIsolationAndPrefilter() = runTest {
        val backend = InMemoryVectorBackend()
        val tenantA = caller("tenant-alpha")
        val tenantB = caller("tenant-beta")
        val indexA = SecuredVectorIndex(backend, tenantA)
        val indexB = SecuredVectorIndex(backend, tenantB)

        assertFailsWith<IllegalArgumentException> { TenantNamespace.of("") }
        assertFailsWith<IllegalArgumentException> { TenantNamespace.of("tenant/*") }

        indexA.upsert(listOf(VectorEntry("doc-1", listOf(1.0, 0.0))))
        indexB.upsert(listOf(VectorEntry("doc-2", listOf(1.0, 0.0))))

        assertFailsWith<IllegalArgumentException> {
            indexA.upsert(listOf(VectorEntry("doc-3", listOf(1.0, 0.0), namespace = "tenant-beta")))
        }
        assertFailsWith<IllegalArgumentException> {
            indexA.upsert(
                listOf(
                    VectorEntry(
                        "doc-3",
                        listOf(1.0, 0.0),
                        metadata = buildJsonObject { put("tenant_id", "tenant-beta") },
                    ),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            indexA.query(
                vector = listOf(1.0, 0.0),
                filter = buildJsonObject { put("tenant_id", "tenant-beta") },
            )
        }

        val resultsA = indexA.query(listOf(1.0, 0.0))
        assertEquals(listOf("doc-1"), resultsA.matches.map(VectorSearchHit::id))
        assertEquals("tenant-alpha", backend.lastQueryOptions?.namespace)
        assertEquals("tenant-alpha", backend.lastQueryOptions?.filter?.get("tenant_id")?.jsonPrimitive?.content)

        assertTrue(indexA.get(listOf("doc-2")).isEmpty(), "tenant A must never read tenant B by ID")
        indexA.delete(listOf("doc-2"))
        assertEquals(
            listOf("doc-2"),
            indexB.get(listOf("doc-2")).map(VectorEntry::id),
            "tenant A must never delete tenant B vectors",
        )
    }

    @Test
    fun aiGatewayRoutesFallbacksEnforcesSpendCapsStreamsAndEmitsGenAiTelemetry() = runTest {
        val primary = AiModelRoute("primary", "cloudflare.workers_ai", "@cf/primary", 0.5, 1.0)
        val fallback = AiModelRoute("fallback", "cloudflare.workers_ai", "@cf/fallback", 0.2, 0.4)
        val telemetry = mutableListOf<GenAiTelemetryEvent>()
        val invoker = object : AiModelInvoker {
            override suspend fun complete(route: AiModelRoute, request: AiChatRequest): AiInvocationOutput {
                if (route.id == "primary") error("primary overloaded")
                return AiInvocationOutput("fallback reply", inputTokens = 500, outputTokens = 250, responseId = "r-1")
            }

            override fun stream(route: AiModelRoute, request: AiChatRequest): Flow<AiStreamChunk> = flow {
                if (route.id == "primary") error("primary stream failed")
                emit(AiStreamChunk("hello ", inputTokens = 100, outputTokens = 10))
                emit(AiStreamChunk("world", done = true, inputTokens = 100, outputTokens = 20, finishReason = "stop"))
            }
        }
        val gateway = AiGateway(
            gatewayId = "gw-edge-1",
            primary = primary,
            fallbacks = listOf(fallback),
            spendCap = AiSpendCap(maxRequestUsd = 0.50, maxSessionUsd = 0.60, maxTokensPerRequest = 400),
            invoker = invoker,
            auth = caller("tenant-alpha"),
            telemetryHook = { telemetry += it },
        )

        val request = AiChatRequest(messages = listOf(AiChatMessage("user", "status?")), maxTokens = 250)
        val response = gateway.complete(request)
        assertEquals("fallback reply", response.text)
        assertTrue(response.fallbackUsed)
        assertEquals(2, telemetry.size)
        val attrs = telemetry.last().toOtelAttributes()
        assertEquals("@cf/primary", attrs["gen_ai.request.model"])
        assertEquals("@cf/fallback", attrs["gen_ai.response.model"])
        assertEquals(true, attrs["gen_ai.fallback.used"])
        assertEquals("gw-edge-1", attrs["gen_ai.gateway.id"])

        val chunks = gateway.stream(AiChatRequest(listOf(AiChatMessage("user", "hi")), maxTokens = 100)).toList()
        assertEquals("hello world", chunks.joinToString("") { it.delta })

        assertFailsWith<AiSpendCapExceededException> {
            gateway.complete(AiChatRequest(listOf(AiChatMessage("user", "too big")), maxTokens = 500))
        }
        val exhaustedGateway = AiGateway(
            gatewayId = "gw-cap",
            primary = AiModelRoute("expensive", "workers_ai", "@cf/big", 10.0, 20.0),
            spendCap = AiSpendCap(maxRequestUsd = 0.01, maxSessionUsd = 0.01, maxTokensPerRequest = 500),
            invoker = invoker,
            auth = caller("tenant-alpha"),
        )
        assertFailsWith<AiSpendCapExceededException> {
            exhaustedGateway.complete(AiChatRequest(listOf(AiChatMessage("user", "hi")), maxTokens = 100))
        }
    }

    @Test
    fun syncClockGuardBoundsDriftAndJwtAudienceGuardRejectsEmptyLists() {
        val guard = SyncClockGuard(maxFutureDriftMillis = 300_000L, maxPastDriftMillis = 86_400_000L)
        val now = 1_700_000_000_000L
        val validHlc = "${(now + 60_000L).toString().padStart(15, '0')}.000001.dev-1"
        assertEquals(now + 60_000L, guard.parseAndValidateHlcWallMillis(validHlc, now))

        val farFutureHlc = "${(now + 600_000L).toString().padStart(15, '0')}.000001.dev-1"
        assertFailsWith<IllegalArgumentException> { guard.parseAndValidateHlcWallMillis(farFutureHlc, now) }

        val farPastHlc = "${(now - 200_000_000L).toString().padStart(15, '0')}.000001.dev-1"
        assertFailsWith<IllegalArgumentException> { guard.parseAndValidateHlcWallMillis(farPastHlc, now) }
        assertFailsWith<IllegalArgumentException> { guard.parseAndValidateHlcWallMillis("not-an-hlc", now) }

        assertFailsWith<IllegalArgumentException> { JwtAudienceGuard.normalizeRequired(emptyList()) }
        assertFailsWith<IllegalArgumentException> { JwtAudienceGuard.normalizeRequired(listOf("", "  ")) }
        assertFalse(JwtAudienceGuard.matches(listOf("api-a"), emptyList()))
        assertFalse(JwtAudienceGuard.matches(listOf("api-a"), listOf("  ")))
        assertTrue(JwtAudienceGuard.matches(listOf("api-a"), listOf("api-a")))
    }

    private class InMemoryVectorBackend : VectorStoreBackend {
        private val entries = linkedMapOf<String, VectorEntry>()
        var stripMetadata = false
        var lastQueryOptions: VectorSearchOptions? = null

        override suspend fun insert(vectors: List<VectorEntry>): VectorWriteResult = upsert(vectors)

        override suspend fun upsert(vectors: List<VectorEntry>): VectorWriteResult {
            vectors.forEach { entries[it.id] = it }
            return VectorWriteResult(vectors.map(VectorEntry::id), vectors.size)
        }

        override suspend fun query(vector: List<Double>, options: VectorSearchOptions): VectorSearchResult {
            lastQueryOptions = options
            val hits = entries.values
                .filter { it.namespace == options.namespace }
                .take(options.topK)
                .map { VectorSearchHit(it.id, 0.99, it.values, if (stripMetadata) null else it.metadata) }
            return VectorSearchResult(hits, hits.size)
        }

        override suspend fun get(ids: Collection<String>): List<VectorEntry> =
            ids.mapNotNull(entries::get).map { if (stripMetadata) it.copy(metadata = null) else it }

        override suspend fun delete(ids: Collection<String>): VectorWriteResult {
            val removed = ids.filter { entries.remove(it) != null }
            return VectorWriteResult(removed, removed.size)
        }
    }
}
