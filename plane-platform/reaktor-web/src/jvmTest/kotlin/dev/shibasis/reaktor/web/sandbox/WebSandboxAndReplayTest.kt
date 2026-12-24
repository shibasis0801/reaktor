package dev.shibasis.reaktor.web.sandbox

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.service.Environment
import dev.shibasis.reaktor.service.OperationDescriptor
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.schemaRef
import dev.shibasis.reaktor.web.CredentialCeiling
import dev.shibasis.reaktor.web.ReplayVerdict
import dev.shibasis.reaktor.web.ReplayWindow
import dev.shibasis.reaktor.web.SandboxDecision
import dev.shibasis.reaktor.web.SandboxGuard
import dev.shibasis.reaktor.web.WebApp
import dev.shibasis.reaktor.web.WebAsset
import dev.shibasis.reaktor.web.WebAssets
import dev.shibasis.reaktor.web.WebBridge
import dev.shibasis.reaktor.web.WebContent
import dev.shibasis.reaktor.web.WebFeature
import dev.shibasis.reaktor.web.WebGrant
import dev.shibasis.reaktor.web.WebHostContext
import dev.shibasis.reaktor.web.WebMessageEnvelope
import dev.shibasis.reaktor.web.WebRuntime
import dev.shibasis.reaktor.web.WebViewController
import dev.shibasis.reaktor.web.WebViewHost
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private class SandboxPingRequest(val value: Int) : Request()

@Serializable
private class SandboxPingResponse(val value: Int) : Response()

private open class SandboxPluginApi : Service("web.sandbox") {
    open val readTool by post<SandboxPingRequest, SandboxPingResponse>("/read", name = "tool.read")
    open val writeTool by post<SandboxPingRequest, SandboxPingResponse>("/write", name = "tool.write")
}

class WebSandboxAndReplayTest {
    private class PluginBackend : SandboxPluginApi() {
        override val readTool = super.readTool.handle { SandboxPingResponse(it.value) }
        override val writeTool = super.writeTool.handle { SandboxPingResponse(it.value * 2) }
    }

    private class FakeHost : WebViewHost, WebViewController {
        lateinit var context: WebHostContext
        var configuration: JsonObject? = null
        val outbound = Channel<String>(64)

        override val features: Set<WebFeature> = WebFeature.entries.toSet()
        override fun create(): WebViewController = this
        override fun configure(context: WebHostContext) {
            this.context = context
        }
        override fun load(content: WebContent) = Unit
        override fun executeJavaScript(script: String) = Unit
        override fun configureBridge(configuration: JsonObject) {
            this.configuration = configuration
        }
        override suspend fun postMessage(body: String) {
            outbound.send(body)
        }
        override fun close() = Unit
    }

    @Test
    fun replayWindowAcceptsOver2500MessagesAndRejectsReplaysAndDowngrades() {
        val window = ReplayWindow(windowSize = 1024)
        for (seq in 1L..2_600L) {
            assertEquals(ReplayVerdict.Accepted, window.admit("msg_$seq", sequence = seq))
        }
        assertEquals(2_600L, window.highestSequence)
        assertEquals(2_600L, window.acceptedCount)

        assertEquals(ReplayVerdict.Duplicate, window.admit("msg_2600", sequence = 2_600L))
        assertEquals(ReplayVerdict.Duplicate, window.admit("fresh_id_for_dup_seq", sequence = 2_599L))
        assertEquals(ReplayVerdict.Stale, window.admit("msg_1", sequence = 1L))
        assertEquals(ReplayVerdict.Stale, window.admit("fresh_id_for_stale", sequence = 1_576L))
        assertEquals(ReplayVerdict.InvalidSequence, window.admit("zero", sequence = 0L))
        assertEquals(ReplayVerdict.MissingSequence, window.admit("downgrade", sequence = null))

        assertEquals(ReplayVerdict.Accepted, window.admit("msg_2610", sequence = 2_610L))
        assertEquals(ReplayVerdict.Accepted, window.admit("msg_2605", sequence = 2_605L))
        assertEquals(ReplayVerdict.Duplicate, window.admit("msg_2605_again", sequence = 2_605L))
    }

    @Test
    fun sequencesAtTheTopOfTheLongRangeAdvanceWithoutOverflowingTheCursor() {
        val window = ReplayWindow(windowSize = 64)
        assertEquals(ReplayVerdict.Accepted, window.admit("near_top", sequence = Long.MAX_VALUE - 1L))
        assertEquals(ReplayVerdict.Accepted, window.admit("top", sequence = Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, window.highestSequence)
        assertEquals(ReplayVerdict.Duplicate, window.admit("top_again", sequence = Long.MAX_VALUE))
        assertEquals(ReplayVerdict.Duplicate, window.admit("near_top_again", sequence = Long.MAX_VALUE - 1L))
        assertEquals(ReplayVerdict.Accepted, window.admit("late", sequence = Long.MAX_VALUE - 2L))
        assertEquals(ReplayVerdict.Stale, window.admit("stale", sequence = Long.MAX_VALUE - 64L))
        val jump = ReplayWindow(windowSize = 64)
        assertEquals(ReplayVerdict.Accepted, jump.admit("start", sequence = Long.MAX_VALUE - 10L))
        assertEquals(ReplayVerdict.Accepted, jump.admit("end", sequence = Long.MAX_VALUE))
        assertEquals(ReplayVerdict.Accepted, jump.admit("between", sequence = Long.MAX_VALUE - 5L))
        assertEquals(ReplayVerdict.Duplicate, jump.admit("start_again", sequence = Long.MAX_VALUE - 10L))
    }

    @Test
    fun webBridgeSustainsOver2500SequencedMessagesWithoutCutoff() = runBlocking {
        val app = sandboxApp(networkOrigins = setOf("https://api.example.com"))
        val grant = sandboxGrant(
            allowedOrigins = setOf("https://api.example.com"),
            allowedTools = setOf("tool.read"),
            ceiling = CredentialCeiling.ReadOnly,
        )
        withBridge(app, grant) { host, _ ->
            for (seq in 1L..2_550L) {
                val reply = invokeAndAwait(host, "tool.read", value = seq.toInt(), id = "m_$seq", seq = seq)
                assertNull(reply.error)
                assertEquals(seq.toInt(), reply.payload.jsonObject.getValue("value").jsonPrimitive.content.toInt())
            }
            val staleReply = invokeAndAwait(host, "tool.read", value = 1, id = "replay_old", seq = 1L)
            assertEquals("stale_request", staleReply.error)

            val dupReply = invokeAndAwait(host, "tool.read", value = 2_550, id = "m_2550", seq = 2_550L)
            assertEquals("duplicate_request", dupReply.error)

            val nextReply = invokeAndAwait(host, "tool.read", value = 2_551, id = "m_2551", seq = 2_551L)
            assertNull(nextReply.error)
            assertEquals(2_551, nextReply.payload.jsonObject.getValue("value").jsonPrimitive.content.toInt())
        }
    }

    @Test
    fun tier2PluginSandboxEnforcesOriginAndCspContainment() {
        val app = sandboxApp(
            networkOrigins = setOf("https://api.example.com", "https://metrics.example.com"),
            requestedCeiling = CredentialCeiling.ReadOnly,
        )
        val narrowGrant = sandboxGrant(
            allowedOrigins = setOf("https://api.example.com"),
            allowedTools = setOf("tool.read", "tool.write"),
            ceiling = CredentialCeiling.ReadOnly,
        )
        assertTrue(SandboxGuard.allowsNetworkOrigin(app, narrowGrant, "https://api.example.com/v1"))
        assertFalse(SandboxGuard.allowsNetworkOrigin(app, narrowGrant, "https://metrics.example.com/v1"))
        val csp = app.effectiveContentSecurityPolicy(narrowGrant)
        assertTrue("https://api.example.com" in csp)
        assertFalse("https://metrics.example.com" in csp)
        assertTrue("frame-ancestors 'none'" in csp)

        val originDenied = SandboxGuard.evaluateOperation(app, narrowGrant, "tool.read")
        assertIs<SandboxDecision.Denied>(originDenied)
        assertEquals("origin_denied", originDenied.code)
    }

    @Test
    fun tier2PluginSandboxEnforcesToolsCeilingAndExpiry() = runBlocking {
        val singleOriginApp = sandboxApp(
            networkOrigins = setOf("https://api.example.com"),
            requestedCeiling = CredentialCeiling.ReadOnly,
        )
        val readOnlyGrant = sandboxGrant(
            allowedOrigins = setOf("https://api.example.com"),
            allowedTools = setOf("tool.read", "tool.write"),
            ceiling = CredentialCeiling.ReadOnly,
        )
        val writeCeilingDenied = SandboxGuard.evaluateOperation(
            app = singleOriginApp,
            grant = readOnlyGrant,
            operation = "tool.write",
            requiredCeiling = CredentialCeiling.ScopedWrite,
        )
        assertIs<SandboxDecision.Denied>(writeCeilingDenied)
        assertEquals("credential_ceiling_exceeded", writeCeilingDenied.code)

        var now = 1_000L
        val scopedGrant = readOnlyGrant.copy(
            allowedTools = setOf("tool.read"),
            credentialCeiling = CredentialCeiling.ScopedWrite,
            expiresAtEpochMillis = 2_000L,
        )
        withBridge(
            app = singleOriginApp,
            initialGrant = scopedGrant,
            requiredCeiling = { op ->
                if (op.operation == "tool.write") CredentialCeiling.ScopedWrite else CredentialCeiling.ReadOnly
            },
            nowEpochMillis = { now },
        ) { host, grants ->
            val ok = invokeAndAwait(host, "tool.read", value = 7, id = "ok_1", seq = 1L)
            assertNull(ok.error)
            val toolDenied = invokeAndAwait(host, "tool.write", value = 7, id = "bad_tool", seq = 2L)
            assertEquals("tool_denied", toolDenied.error)
            now = 3_000L
            val expired = invokeAndAwait(host, "tool.read", value = 7, id = "expired_1", seq = 3L)
            assertEquals("grant_expired", expired.error)
            grants.value = null
        }
    }

    private fun sandboxApp(
        networkOrigins: Set<String>,
        requestedCeiling: CredentialCeiling = CredentialCeiling.ReadOnly,
    ): WebApp = WebApp(
        id = "plugin-alpha",
        revision = "r1",
        assets = WebAssets(mapOf("/index.html" to WebAsset("<p>plugin</p>".encodeToByteArray(), "text/html"))),
        networkOrigins = networkOrigins,
        requiredFeatures = setOf(WebFeature.Bundles, WebFeature.Bridge),
        declaredTools = setOf("tool.read", "tool.write"),
        requestedCeiling = requestedCeiling,
        sandboxed = true,
    )

    private fun sandboxGrant(
        allowedOrigins: Set<String>,
        allowedTools: Set<String>,
        ceiling: CredentialCeiling,
    ): WebGrant = WebGrant(
        appId = "plugin-alpha",
        revision = "r1",
        principal = "operator:alice",
        workspace = "ws-primary",
        environment = Environment.STAGE,
        operations = setOf("tool.read", "tool.write"),
        allowedOrigins = allowedOrigins,
        allowedTools = allowedTools,
        credentialCeiling = ceiling,
    )

    private suspend fun withBridge(
        app: WebApp,
        initialGrant: WebGrant,
        requiredCeiling: (OperationDescriptor) -> CredentialCeiling = { CredentialCeiling.None },
        nowEpochMillis: () -> Long = { 1_000L },
        block: suspend (FakeHost, MutableStateFlow<WebGrant?>) -> Unit,
    ) {
        val koin = koinApplication {}
        val graph = Graph(dependencyAdapter = KoinDependencyAdapter(koin))
        val service = PluginBackend()
        val grants = MutableStateFlow<WebGrant?>(initialGrant)
        val bridge = graph.Node {
            WebBridge(
                graph = it,
                served = Served(service),
                grants = grants,
                authorize = { grant, _ -> grant.principal == "operator:alice" },
                requiredCeiling = requiredCeiling,
                nowEpochMillis = nowEpochMillis,
            )
        }
        val runtime = graph.Node { WebRuntime(it) }
        val host = FakeHost()
        val session = runtime.open(host, bridge = bridge)
        try {
            session.load(WebContent.Bundle(app))
            val url = "${app.origin}/${app.revision}/index.html"
            host.context.navigationStarted(url)
            host.context.navigationCommitted(url, "Plugin", back = false, forward = false)
            block(host, grants)
        } finally {
            runtime.close()
            bridge.close()
            graph.close()
            koin.close()
        }
    }

    private suspend fun invokeAndAwait(
        host: FakeHost,
        operation: String,
        value: Int,
        id: String,
        seq: Long,
    ): WebMessageEnvelope {
        val config = requireNotNull(host.configuration)
        val api = SandboxPluginApi()
        val call = if (operation == "tool.read") api.readTool else api.writeTool
        val envelope = WebMessageEnvelope(
            id = id,
            kind = "invoke",
            session = config.getValue("session").jsonPrimitive.content,
            epoch = config.getValue("epoch").jsonPrimitive.long,
            operation = operation,
            contract = api.id,
            schema = call.request.schemaRef().fingerprint,
            payload = buildJsonObject { put("value", value) },
            sequence = seq,
        )
        val url = "https://plugin-alpha.reaktor.invalid/r1/index.html"
        host.context.message(Json.encodeToString(envelope), url, mainFrame = true)
        return withTimeout(5_000) {
            Json.decodeFromString(host.outbound.receive())
        }
    }
}
