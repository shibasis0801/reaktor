package dev.shibasis.reaktor.cloudflare.ai

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GovernanceTest {
    private val auth = AuthContext(
        principal = PrincipalRef("subject", PrincipalKind.USER),
        appId = "client",
        tenantId = "tenant-a",
        audience = "edge",
        method = AuthMethod.ACCESS_TOKEN,
        permissions = setOf(PermissionRef(name = "ai:invoke")),
    )
    private val request = AiChatRequest(listOf(AiChatMessage("user", "private")), maxTokens = 10)
    private val primary = AiModelRoute("first", "provider", "model", 0.1, 1.0)
    private val telemetry = mutableListOf<GenAiTelemetryEvent>()
    private val calls = mutableListOf<String>()
    private val started = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Unit>()

    private fun client(context: AuthContext = auth) = AiGatewayClient(
        gatewayId = "edge",
        primary = primary,
        fallbacks = listOf(primary.copy(id = "next")),
        spendCap = AiSpendCap(0.02, 0.02),
        auth = context,
        telemetryHook = { telemetry += it },
        invoker = object : AiModelInvoker {
            override suspend fun complete(route: AiModelRoute, request: AiChatRequest): AiInvocationOutput {
                calls += route.id
                assertEquals("tenant-a", request.tenantId)
                started.complete(Unit)
                release.await()
                return AiInvocationOutput("reply", 10, 2, finishReasons = listOf("private"))
            }

            override fun stream(route: AiModelRoute, request: AiChatRequest): Flow<AiStreamChunk> = flow {
                calls += route.id
                emit(AiStreamChunk("piece", inputTokens = 10, outputTokens = 2))
                emit(AiStreamChunk("overrun", done = true, outputTokens = 11))
            }
        },
    )

    @Test
    fun callerCannotChooseTenantOrTelemetryLabels() = runTest {
        assertFailsWith<IllegalArgumentException> { client().complete(request.copy(tenantId = "other")) }
        assertFailsWith<IllegalArgumentException> { client().stream(request.copy(operation = "private")).first() }
        assertFailsWith<IllegalArgumentException> { client(auth.copy(permissions = emptySet())).complete(request) }
        assertFailsWith<IllegalArgumentException> { client(auth.copy(method = AuthMethod.ANONYMOUS)).complete(request) }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun reservationsPreventConcurrentOverspendAndSettleAtActualCost() = runTest {
        val gateway = client()
        val first = async { gateway.complete(request) }
        started.await()
        assertFailsWith<AiSpendCapExceededException> { gateway.complete(request) }
        release.complete(Unit)
        assertEquals("reply", first.await().text)
        assertEquals(0.003, gateway.totalSpentUsd, 1e-9)
        assertEquals(0.017, gateway.remainingBudgetUsd, 1e-9)
        assertEquals(listOf("first"), calls)
        assertFalse(telemetry.toString().contains("private"))
        assertFalse(telemetry.toString().contains("tenant-a"))
    }

    @Test
    fun partialStreamsSettleEvenWhenCancelledAndNeverReplay() = runTest {
        val gateway = client()
        assertEquals("piece", gateway.stream(request).first().delta)
        assertEquals(0.003, gateway.totalSpentUsd, 1e-9)
        val chunks = mutableListOf<AiStreamChunk>()
        assertFailsWith<AiSpendCapExceededException> { gateway.stream(request).toList(chunks) }
        assertEquals(listOf("piece"), chunks.map { it.delta })
        assertEquals(listOf("first", "first"), calls)
        assertEquals(0.015, gateway.totalSpentUsd, 1e-9)
        assertFalse(telemetry.last().succeeded)
    }
}
