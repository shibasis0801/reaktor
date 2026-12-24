package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.conductor.Entitlement
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.Rosters
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.defaultRuntime
import dev.shibasis.reaktor.conductor.entitlements
import dev.shibasis.reaktor.conductor.local.EndpointConfig
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RuntimeModelCatalogTest {
    @Test
    fun catalogLifecycleStateMachineIsValidWithTimedProbeExit() {
        val exploration = CatalogLifecycle.assertValid()
        assertEquals(
            listOf(CatalogLifecycle.loadCache),
            exploration.shortestPath(CatalogPhase.Fresh)?.map { it.move },
        )
        assertEquals(
            listOf(CatalogLifecycle.beginProbe, CatalogLifecycle.probeFailed),
            exploration.shortestPath(CatalogPhase.Degraded)?.map { it.move },
        )
    }

    @Test
    fun catalogProbesCachesAndRefreshesOnlyAfterTtlExpires() = runTest {
        var now = 1_000L
        var probeCalls = 0
        val store = InMemoryCatalogStore()
        val catalog = RuntimeModelCatalog(
            store = store,
            probe = { runtime ->
                probeCalls++
                CatalogSnapshot(
                    runtime = runtime,
                    endpoint = "http://127.0.0.1:11434",
                    endpointKind = EndpointKind.Ollama,
                    models = listOf(
                        ProbedModel(
                            id = "qwen3-coder:32b-v$probeCalls",
                            displayName = "Qwen3 Coder v$probeCalls",
                            runtime = runtime,
                            contextWindow = 65_536,
                            endpointKind = EndpointKind.Ollama,
                            origin = ModelOrigin.Probed,
                        ),
                    ),
                    defaultModelId = "qwen3-coder:32b-v$probeCalls",
                    probedAtMillis = now,
                    origin = ModelOrigin.Probed,
                )
            },
            ttlMillis = 60_000L,
            clock = { now },
        )

        val first = catalog.snapshot(RuntimeKind.Local)
        assertEquals(1, probeCalls)
        assertEquals(ModelOrigin.Probed, first.origin)
        assertEquals("qwen3-coder:32b-v1", first.resolvedDefaultModelId)
        assertEquals(CatalogPhase.Fresh, catalog.phaseOf(RuntimeKind.Local))

        now += 30_000L
        val second = catalog.snapshot(RuntimeKind.Local)
        assertEquals(1, probeCalls)
        assertEquals(ModelOrigin.Cached, second.origin)
        assertEquals("qwen3-coder:32b-v1", second.resolvedDefaultModelId)

        now += 40_000L
        val refreshed = catalog.snapshot(RuntimeKind.Local)
        assertEquals(2, probeCalls)
        assertEquals(ModelOrigin.Probed, refreshed.origin)
        assertEquals("qwen3-coder:32b-v2", refreshed.resolvedDefaultModelId)

        val forced = catalog.snapshot(RuntimeKind.Local, forceRefresh = true)
        assertEquals(3, probeCalls)
        assertEquals("qwen3-coder:32b-v3", forced.resolvedDefaultModelId)
    }

    @Test
    fun catalogDegradesToStaleCacheAndFallbackDefaultsWhenProbeFails() = runTest {
        var now = 1_000L
        var shouldFail = true
        val store = InMemoryCatalogStore()
        val catalog = RuntimeModelCatalog(
            store = store,
            probe = { runtime ->
                if (shouldFail) error("Connection refused")
                CatalogSnapshot(
                    runtime = runtime,
                    endpoint = "http://127.0.0.1:8080",
                    endpointKind = EndpointKind.LlamaCpp,
                    models = listOf(ProbedModel("llama-3.3-70b", "Llama 3.3 70B", runtime)),
                    defaultModelId = "llama-3.3-70b",
                    probedAtMillis = now,
                    origin = ModelOrigin.Probed,
                )
            },
            ttlMillis = 10_000L,
            clock = { now },
        )

        val coldFallback = catalog.snapshot(RuntimeKind.Local)
        assertEquals(ModelOrigin.Fallback, coldFallback.origin)
        assertEquals("qwen4-35b-a3b", coldFallback.resolvedDefaultModelId)
        assertEquals(CatalogPhase.Degraded, catalog.phaseOf(RuntimeKind.Local))

        shouldFail = false
        val probed = catalog.snapshot(RuntimeKind.Local)
        assertEquals(ModelOrigin.Probed, probed.origin)
        assertEquals("llama-3.3-70b", probed.resolvedDefaultModelId)

        now += 20_000L
        shouldFail = true
        val staleDegraded = catalog.snapshot(RuntimeKind.Local)
        assertEquals(ModelOrigin.Cached, staleDegraded.origin)
        assertEquals("llama-3.3-70b", staleDegraded.resolvedDefaultModelId)
        assertEquals(CatalogPhase.Degraded, catalog.phaseOf(RuntimeKind.Local))
        assertTrue(staleDegraded.notes.any { "Connection refused" in it })

        val override = catalog.resolveModel(RuntimeKind.Local, requestedModel = "custom-mlx:7b")
        assertIs<ModelResolution.ExplicitOverride>(override)
        assertEquals("custom-mlx:7b", override.modelId)
    }

    @Test
    fun endpointConfigNormalizesLocalServersAndEnvironmentOverrides() {
        val explicit = EndpointConfig.fromEnvironment(
            mapOf(
                EndpointConfig.URL_ENV to "http://127.0.0.1:1234/v1/",
                EndpointConfig.KEY_ENV to " token-1 ",
                EndpointConfig.MODEL_ENV to "dev-model",
            ),
        )
        assertEquals("http://127.0.0.1:1234", explicit.baseUrl)
        assertEquals("http://127.0.0.1:1234/v1/chat/completions", explicit.resolvePath("/v1/chat/completions"))
        assertEquals("token-1", explicit.apiKey)
        assertEquals("dev-model", explicit.defaultModel)
        assertTrue(explicit.isLoopback)
        assertFalse(explicit.isExposedPlaintext)

        val ollamaWildcard = EndpointConfig.fromEnvironment(mapOf(EndpointConfig.OLLAMA_HOST_ENV to "0.0.0.0:9999"))
        assertEquals("http://127.0.0.1:9999", ollamaWildcard.baseUrl)
        assertEquals(EndpointKind.Ollama, ollamaWildcard.kindHint)

        val llama = EndpointConfig.fromEnvironment(mapOf(EndpointConfig.LLAMA_URL_ENV to "127.0.0.1:8088"))
        assertEquals("http://127.0.0.1:8088", llama.baseUrl)
        assertEquals(EndpointKind.LlamaCpp, llama.kindHint)

        val mlx = EndpointConfig.fromEnvironment(mapOf(EndpointConfig.MLX_URL_ENV to "studio.local:8000"))
        assertEquals("http://studio.local:8000", mlx.baseUrl)
        assertEquals(EndpointKind.Mlx, mlx.kindHint)
        assertTrue(mlx.isExposedPlaintext)
    }

    @Test
    fun rostersAgentModelAndEntitlementsUseProbedCatalogSnapshots() {
        val localSnapshot = CatalogSnapshot(
            runtime = RuntimeKind.Local,
            endpoint = "http://127.0.0.1:8000",
            endpointKind = EndpointKind.Mlx,
            models = listOf(
                ProbedModel(
                    id = "mlx-community/Qwen3-Coder-30B-4bit",
                    displayName = "Qwen3 Coder 30B MLX",
                    runtime = RuntimeKind.Local,
                    contextWindow = 131_072,
                    endpointKind = EndpointKind.Mlx,
                    origin = ModelOrigin.Probed,
                ),
            ),
            defaultModelId = "mlx-community/Qwen3-Coder-30B-4bit",
            probedAtMillis = 5_000L,
            origin = ModelOrigin.Probed,
        )

        val scout = Rosters.localScout()
        val bound = Rosters.bindCatalog(listOf(scout) + Rosters.default, mapOf(RuntimeKind.Local to localSnapshot))
        val boundScout = bound.first { it.id == scout.id }
        assertEquals("mlx-community/Qwen3-Coder-30B-4bit", boundScout.model)
        assertNotNull(boundScout.resolveCatalogModel(localSnapshot))

        val explicitScout = Rosters.localScout(model = "pinned-model", effort = NativeEffort("low"))
        val kept = explicitScout.withCatalogDefault(localSnapshot)
        assertEquals("pinned-model", kept.model)
        assertEquals(NativeEffort("low"), kept.effort)

        val entitlements = RuntimeKind.Local.entitlements(localSnapshot)
        assertEquals(1, entitlements.size)
        assertEquals(Entitlement.LocalModel, entitlements.single().entitlement)
        assertTrue("MLX" in entitlements.single().transport)
        assertTrue("http://127.0.0.1:8000" in entitlements.single().provenance)
        assertEquals(RuntimeKind.Local, Entitlement.LocalModel.defaultRuntime())

        val capability = localSnapshot.toCapability()
        assertEquals("mlx-community/Qwen3-Coder-30B-4bit", capability.defaultModel)
        assertEquals(true, capability.controls["streaming"]?.usable)
        assertEquals(true, capability.controls["tools"]?.usable)
    }
}
