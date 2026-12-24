package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.cloudflare.ai.AiChatMessage
import dev.shibasis.reaktor.cloudflare.ai.AiChatRequest
import dev.shibasis.reaktor.cloudflare.ai.AiModelRoute
import dev.shibasis.reaktor.cloudflare.ai.AiSpendCap
import dev.shibasis.reaktor.cloudflare.runtime.RawWorkersAI
import dev.shibasis.reaktor.cloudflare.runtime.WorkersAI
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkersAITest {
    private class Recorded(reply: String) {
        val models = mutableListOf<String>()
        val inputs = mutableListOf<dynamic>()
        val options = mutableListOf<dynamic>()
        val ai: WorkersAI

        init {
            val raw: dynamic = js("({})")
            raw.run = { model: String, input: dynamic, settings: dynamic ->
                options.add(settings)
                models += model
                inputs.add(input)
                val result: dynamic = js("({})")
                result.response = reply
                Promise.resolve<dynamic>(result)
            }
            ai = WorkersAI(raw.unsafeCast<RawWorkersAI>())
        }
    }

    @Test fun guardScreensAskForSixteenTokens() = runTest {
        val safe = Recorded(" safe ")
        val unsafe = Recorded("unsafe\nS1,S10\n")
        assertTrue(safe.ai.isSafe("See you at seven"))
        assertFalse(unsafe.ai.isSafe("See you at seven"))
        assertEquals("unsafe\nS1,S10", unsafe.ai.llamaGuardClassify("See you at seven"))
        assertEquals(listOf("@cf/meta/llama-guard-3-8b"), (safe.models + unsafe.models).distinct())
        assertEquals(3, safe.inputs.size + unsafe.inputs.size)
        for (call in safe.inputs + unsafe.inputs) {
            assertEquals(16, call.max_tokens as Int)
            val messages = call.messages.unsafeCast<Array<dynamic>>()
            assertEquals(listOf("user"), messages.map { it.role as String })
            assertEquals("See you at seven", messages.single().content as String)
        }
    }

    @Test fun textGenerationAlwaysCapsTokensAndDisablesLoggingAndCaching() = runTest {
        val recorded = Recorded("Sure, Thursday works.")
        val answer = recorded.ai.textGeneration("@cf/test/model", "Be brief.", "Thursday?", 0.3, 320)
        assertEquals("Sure, Thursday works.", answer)
        assertEquals("Sure, Thursday works.", recorded.ai.textGeneration("@cf/test/model", "Be brief.", "Thursday?"))
        val (capped, open) = recorded.inputs
        assertEquals(320, capped.max_tokens as Int)
        assertEquals(0.3, capped.temperature as Double)
        assertEquals(512, open.max_tokens as Int)
        for (option in recorded.options) {
            assertEquals("reaktor", option.gateway.id as String)
            assertEquals(false, option.gateway.collectLog as Boolean)
            assertEquals(true, option.gateway.skipCache as Boolean)
        }
        assertEquals(0.7, open.temperature as Double)
        assertEquals(listOf("system", "user"), capped.messages.unsafeCast<Array<dynamic>>().map { it.role as String })
    }

    @Test
    fun streamsWorkersEventsAcrossTransportBoundaries() = runTest {
        val raw = js("({})")
        val reader = js("({})")
        val stream = js("({})")
        val encoder = js("new TextEncoder()")
        val pieces = listOf(
            "data: {\"response\":\"one\"}\r\n\r\nda",
            "ta: {\"response\":\"two\"}\n\ndata: [DONE]\n\n",
        ).iterator()
        var released = false
        reader.read = {
            val part = js("({done:false})")
            part.value = encoder.encode(pieces.next())
            Promise.resolve<dynamic>(part)
        }
        reader.cancel = { Promise.resolve(Unit) }
        reader.releaseLock = { released = true }
        stream.getReader = { reader }
        raw.run = { model: String, inputs: dynamic, options: dynamic ->
            assertEquals("@cf/model", model)
            assertEquals(true, inputs.stream as Boolean)
            assertEquals("edge", options.gateway.id as String)
            Promise.resolve<dynamic>(stream)
        }
        val gateway = WorkersAI(raw.unsafeCast<RawWorkersAI>()).asAiGateway(
            gatewayId = "edge",
            primary = AiModelRoute("first", "workers-ai", "@cf/model", 0.01, 0.02),
            spendCap = AiSpendCap(1.0, 2.0),
            auth = AuthContext(
                principal = PrincipalRef("user", PrincipalKind.USER),
                appId = "app",
                audience = "edge",
                tenantId = "alpha",
                method = AuthMethod.ACCESS_TOKEN,
                permissions = setOf(PermissionRef(name = "ai:invoke")),
            ),
        )
        val chunks = gateway.stream(AiChatRequest(listOf(AiChatMessage("user", "question")))).toList()
        assertEquals(listOf("one", "two", ""), chunks.map { it.delta })
        assertTrue(chunks.last().done)
        assertTrue(released)
    }

    @Test
    fun collectLogDefaultsToFalseAndForwardsTrueWithMetadataWhenConfigured() = runTest {
        val recorded = Recorded("logged answer")
        val auth = AuthContext(
            principal = PrincipalRef("user", PrincipalKind.USER),
            appId = "app",
            audience = "edge",
            tenantId = "alpha",
            method = AuthMethod.ACCESS_TOKEN,
            permissions = setOf(PermissionRef(name = "ai:invoke")),
        )
        val route = AiModelRoute("primary", "workers-ai", "@cf/test/model", 0.01, 0.02)
        val request = AiChatRequest(listOf(AiChatMessage("user", "hello")))

        val defaultGateway = recorded.ai.asAiGateway(
            gatewayId = "edge-default",
            primary = route,
            spendCap = AiSpendCap(1.0, 2.0),
            auth = auth,
        )
        assertEquals("logged answer", defaultGateway.complete(request).text)

        val loggingGateway = recorded.ai.asAiGateway(
            gatewayId = "edge-logged",
            primary = route,
            spendCap = AiSpendCap(1.0, 2.0),
            auth = auth,
            collectLog = true,
            metadata = mapOf("ledgerId" to "ldg-123"),
        )
        assertEquals("logged answer", loggingGateway.complete(request).text)

        val directInvoker = recorded.ai.modelInvoker(
            gatewayId = "edge-direct",
            collectLog = true,
            metadata = mapOf("job" to "chat"),
        )
        assertEquals("logged answer", directInvoker.complete(route, request).text)

        assertEquals(3, recorded.options.size)
        assertEquals(false, recorded.options[0].gateway.collectLog as Boolean)
        assertEquals("edge-default", recorded.options[0].gateway.id as String)
        assertEquals(true, recorded.options[1].gateway.collectLog as Boolean)
        assertEquals("edge-logged", recorded.options[1].gateway.id as String)
        assertEquals("ldg-123", recorded.options[1].gateway.metadata.ledgerId as String)
        assertEquals(true, recorded.options[2].gateway.collectLog as Boolean)
        assertEquals("edge-direct", recorded.options[2].gateway.id as String)
        assertEquals("chat", recorded.options[2].gateway.metadata.job as String)
    }

    @Test
    fun embedReturnsVectorsWithSkipCacheAndCollectLogDisabled() = runTest {
        val models = mutableListOf<String>()
        val capturedInputs = mutableListOf<dynamic>()
        val capturedOptions = mutableListOf<dynamic>()
        val raw: dynamic = js("({})")
        raw.run = { model: String, inputs: dynamic, options: dynamic ->
            models += model
            capturedInputs.add(inputs)
            capturedOptions.add(options)
            val out: dynamic = js("({data: [[0.1, 0.2, 0.3], [0.4, 0.5, 0.6]]})")
            Promise.resolve<dynamic>(out)
        }
        val ai = WorkersAI(raw.unsafeCast<RawWorkersAI>())

        assertEquals(emptyList(), ai.embed("@cf/baai/bge-base-en-v1.5", emptyList()))
        assertEquals(0, models.size)

        val vectors = ai.embed("@cf/baai/bge-base-en-v1.5", listOf("alpha", "beta"))
        assertEquals(listOf(listOf(0.1, 0.2, 0.3), listOf(0.4, 0.5, 0.6)), vectors)
        assertEquals(listOf("@cf/baai/bge-base-en-v1.5"), models)
        val sentTexts = capturedInputs.single().text.unsafeCast<Array<String>>().toList()
        assertEquals(listOf("alpha", "beta"), sentTexts)
        assertEquals(true, capturedOptions.single().gateway.skipCache as Boolean)
        assertEquals(false, capturedOptions.single().gateway.collectLog as Boolean)
    }
}
