package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.conductor.EffortSupport
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Single canonical fallback model table used when a runtime has not been probed yet or its live
 * endpoint is unreachable. Live probes and cached snapshots always supersede these defaults.
 */
object FallbackModels {
    private val STANDARD_EFFORTS = listOf("low", "medium", "high").map(::NativeEffort)
    private val EXTENDED_EFFORTS = listOf("low", "medium", "high", "xhigh", "max").map(::NativeEffort)

    fun forRuntime(runtime: RuntimeKind): CatalogSnapshot = when (runtime) {
        RuntimeKind.Codex -> codexSnapshot()
        RuntimeKind.ClaudeCode -> claudeSnapshot()
        RuntimeKind.Gemini -> geminiSnapshot(RuntimeKind.Gemini)
        RuntimeKind.ChatGptGemini -> geminiSnapshot(RuntimeKind.ChatGptGemini)
        RuntimeKind.Gateway -> gatewaySnapshot()
        RuntimeKind.Local -> localSnapshot()
        RuntimeKind.Echo -> echoSnapshot()
    }

    fun all(): Map<RuntimeKind, CatalogSnapshot> = RuntimeKind.entries.associateWith(::forRuntime)

    private fun codexSnapshot(): CatalogSnapshot {
        val efforts = EffortSupport(EXTENDED_EFFORTS, default = NativeEffort("max"), source = "fallback")
        val models = listOf(
            fallbackModel("gpt-6.3-astra", "GPT-6.3 Astra", RuntimeKind.Codex, efforts, reasoning = true),
            fallbackModel("gpt-6.2-sol", "GPT-6.2 Sol", RuntimeKind.Codex, efforts, reasoning = true),
            fallbackModel("gpt-6.1-sol", "GPT-6.1 Sol", RuntimeKind.Codex, efforts, reasoning = true),
            fallbackModel("gpt-6.1-terra", "GPT-6.1 Terra", RuntimeKind.Codex, efforts, reasoning = true),
        )
        return CatalogSnapshot(
            runtime = RuntimeKind.Codex,
            models = models,
            defaultModelId = "gpt-6.1-sol",
            origin = ModelOrigin.Fallback,
            notes = listOf("Fallback Codex model defaults; live CLI probe supersedes this list."),
        )
    }

    private fun claudeSnapshot(): CatalogSnapshot {
        val efforts = EffortSupport(EXTENDED_EFFORTS, default = NativeEffort("max"), source = "fallback")
        val models = listOf(
            fallbackModel("claude-fable-5-2", "Claude Fable 5.2", RuntimeKind.ClaudeCode, efforts, reasoning = true),
            fallbackModel("claude-opus-5-6", "Claude Opus 5.6", RuntimeKind.ClaudeCode, efforts, reasoning = true),
            fallbackModel("claude-sonnet-5-5", "Claude Sonnet 5.5", RuntimeKind.ClaudeCode, efforts, reasoning = true),
            fallbackModel("claude-haiku-5-5", "Claude Haiku 5.5", RuntimeKind.ClaudeCode, efforts, reasoning = true),
        )
        return CatalogSnapshot(
            runtime = RuntimeKind.ClaudeCode,
            models = models,
            defaultModelId = "claude-opus-5-6",
            origin = ModelOrigin.Fallback,
            notes = listOf("Fallback Claude model defaults; live CLI probe supersedes this list."),
        )
    }

    private fun geminiSnapshot(runtime: RuntimeKind): CatalogSnapshot {
        val models = listOf(
            geminiModel("gemini-4-neon-high", "Gemini 4 Neon", runtime, "high"),
            geminiModel("gemini-4-carbon-high", "Gemini 4 Carbon", runtime, "high"),
            geminiModel("gemini-4-argon-high", "Gemini 4 Argon", runtime, "high"),
            geminiModel("gemini-4-hydrogen-high", "Gemini 4 Hydrogen", runtime, "high"),
        )
        return CatalogSnapshot(
            runtime = runtime,
            models = models,
            defaultModelId = "gemini-4-argon-high",
            origin = ModelOrigin.Fallback,
            notes = listOf("Fallback Gemini model defaults; live harness probe supersedes this list."),
        )
    }

    private fun gatewaySnapshot(): CatalogSnapshot {
        val efforts = EffortSupport(STANDARD_EFFORTS, default = NativeEffort("high"), source = "fallback")
        val models = listOf(
            fallbackModel("@cf/moonshotai/kimi-k2.7-code", "Kimi K2.7 Code", RuntimeKind.Gateway, efforts, true),
        )
        return CatalogSnapshot(
            runtime = RuntimeKind.Gateway,
            models = models,
            defaultModelId = "@cf/moonshotai/kimi-k2.7-code",
            origin = ModelOrigin.Fallback,
            notes = listOf("Fallback Gateway model default."),
        )
    }

    private fun localSnapshot(): CatalogSnapshot {
        val efforts = EffortSupport(STANDARD_EFFORTS, default = NativeEffort("high"), source = "fallback")
        val models = listOf(
            ProbedModel(
                id = "qwen4-35b-a3b",
                displayName = "Qwen4 35B-A3B",
                runtime = RuntimeKind.Local,
                efforts = efforts,
                capabilities = ModelCapabilities(tools = true, streaming = true, reasoning = true),
                endpointKind = EndpointKind.OpenAiCompatible,
                origin = ModelOrigin.Fallback,
            ),
        )
        return CatalogSnapshot(
            runtime = RuntimeKind.Local,
            endpointKind = EndpointKind.OpenAiCompatible,
            models = models,
            defaultModelId = "qwen4-35b-a3b",
            origin = ModelOrigin.Fallback,
            notes = listOf("Fallback local model default; start Ollama, llama.cpp, or MLX to probe live models."),
        )
    }

    private fun echoSnapshot(): CatalogSnapshot = CatalogSnapshot(
        runtime = RuntimeKind.Echo,
        models = listOf(
            ProbedModel(
                id = "echo",
                displayName = "Echo",
                runtime = RuntimeKind.Echo,
                capabilities = ModelCapabilities(tools = false, streaming = false, reasoning = false),
                origin = ModelOrigin.Fallback,
            ),
        ),
        defaultModelId = "echo",
        origin = ModelOrigin.Fallback,
    )

    private fun fallbackModel(
        id: String,
        displayName: String,
        runtime: RuntimeKind,
        efforts: EffortSupport,
        reasoning: Boolean,
    ): ProbedModel = ProbedModel(
        id = id,
        displayName = displayName,
        runtime = runtime,
        efforts = efforts,
        capabilities = ModelCapabilities(tools = true, streaming = true, reasoning = reasoning),
        origin = ModelOrigin.Fallback,
    )

    private fun geminiModel(
        id: String,
        displayName: String,
        runtime: RuntimeKind,
        effortToken: String,
    ): ProbedModel {
        val level = NativeEffort(effortToken)
        return ProbedModel(
            id = id,
            displayName = displayName,
            runtime = runtime,
            efforts = EffortSupport(listOf(level), default = level, source = "fallback"),
            capabilities = ModelCapabilities(tools = true, streaming = true, reasoning = true),
            origin = ModelOrigin.Fallback,
        )
    }
}

/** Live discovery hook that inspects a runtime or endpoint and returns its observed models. */
fun interface CatalogProbe {
    suspend fun probe(runtime: RuntimeKind): CatalogSnapshot?
}

/** Persistence abstraction for cached [CatalogSnapshot]s (implemented by `DbCatalogStore` on `reaktor-db`). */
interface CatalogCacheStore {
    suspend fun read(key: String): CatalogSnapshot?

    suspend fun write(key: String, snapshot: CatalogSnapshot)

    suspend fun readAll(): List<CatalogSnapshot>

    suspend fun delete(key: String)

    suspend fun clear()
}

/** Pure in-memory [CatalogCacheStore] for common tests and ephemeral runtimes. */
class InMemoryCatalogStore : CatalogCacheStore {
    private val gate = Mutex()
    private val entries = LinkedHashMap<String, CatalogSnapshot>()

    override suspend fun read(key: String): CatalogSnapshot? = gate.withLock { entries[key] }

    override suspend fun write(key: String, snapshot: CatalogSnapshot) {
        gate.withLock { entries[key] = snapshot }
    }

    override suspend fun readAll(): List<CatalogSnapshot> = gate.withLock { entries.values.toList() }

    override suspend fun delete(key: String) {
        gate.withLock { entries.remove(key) }
    }

    override suspend fun clear() {
        gate.withLock { entries.clear() }
    }
}

/**
 * Dynamic, cache-backed model catalog governed by [CatalogLifecycle].
 *
 * Reads fresh snapshots from [store] (`reaktor-db`), runs [probe] when cold, expired, or explicitly
 * refreshed, and degrades cleanly to stale cache or [FallbackModels] when live probing fails.
 */
class RuntimeModelCatalog(
    private val store: CatalogCacheStore,
    private val probe: CatalogProbe,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = { 0L },
    private val fallbacks: (RuntimeKind) -> CatalogSnapshot = FallbackModels::forRuntime,
) {
    private val gate = Mutex()
    private val phases = HashMap<RuntimeKind, CatalogPhase>()

    suspend fun phaseOf(runtime: RuntimeKind): CatalogPhase = gate.withLock {
        phases[runtime] ?: CatalogPhase.Cold
    }

    suspend fun snapshot(runtime: RuntimeKind, forceRefresh: Boolean = false): CatalogSnapshot {
        val key = cacheKey(runtime)
        val cached = runCatchingCancellable { store.read(key) }.getOrNull()
        val now = clock()
        if (!forceRefresh && cached != null && cached.isFresh(now, ttlMillis)) {
            markCacheHit(runtime)
            return cached.copy(origin = ModelOrigin.Cached)
        }
        return probeAndPersist(runtime, key, cached)
    }

    suspend fun resolveModel(
        runtime: RuntimeKind,
        requestedModel: String? = null,
        forceRefresh: Boolean = false,
    ): ModelResolution {
        val current = snapshot(runtime, forceRefresh)
        val wanted = requestedModel?.trim()?.takeIf(String::isNotEmpty)
        if (wanted != null) {
            val matched = current.findModel(wanted)
            return if (matched != null) {
                ModelResolution.Resolved(matched, current)
            } else {
                ModelResolution.ExplicitOverride(wanted, current)
            }
        }
        val primary = current.findModel(current.resolvedDefaultModelId) ?: current.models.firstOrNull()
        return if (primary != null) {
            ModelResolution.Resolved(primary, current)
        } else {
            ModelResolution.Unavailable(runtime, "No models available for ${runtime.name}")
        }
    }

    suspend fun capability(runtime: RuntimeKind, forceRefresh: Boolean = false): ProviderCapability =
        snapshot(runtime, forceRefresh).toCapability()

    suspend fun refreshAll(
        runtimes: Iterable<RuntimeKind> = RuntimeKind.entries,
        forceRefresh: Boolean = true,
    ): Map<RuntimeKind, CatalogSnapshot> = runtimes.associateWith { runtime ->
        snapshot(runtime, forceRefresh = forceRefresh)
    }

    suspend fun invalidate(runtime: RuntimeKind) {
        store.delete(cacheKey(runtime))
        gate.withLock {
            val current = phases[runtime] ?: CatalogPhase.Cold
            if (current in RESETTABLE_PHASES) {
                phases[runtime] = CatalogLifecycle.step(current, CatalogLifecycle.reset)
            }
        }
    }

    private suspend fun probeAndPersist(
        runtime: RuntimeKind,
        key: String,
        cached: CatalogSnapshot?,
    ): CatalogSnapshot {
        markProbeStarted(runtime, hadStaleCache = cached != null)
        val attempt = runCatchingCancellable { probe.probe(runtime) }
        val probed = attempt.getOrNull()?.takeIf { it.models.isNotEmpty() }
        if (probed != null) {
            val stamped = stampProbed(probed)
            store.write(key, stamped)
            markProbeSucceeded(runtime)
            return stamped
        }
        markProbeFailed(runtime)
        val reason = attempt.exceptionOrNull()?.message
        return degradedSnapshot(runtime, cached, reason)
    }

    private fun stampProbed(probed: CatalogSnapshot): CatalogSnapshot {
        val now = clock()
        return probed.copy(
            probedAtMillis = if (probed.probedAtMillis > 0L) probed.probedAtMillis else now,
            origin = ModelOrigin.Probed,
            models = probed.models.map { it.copy(origin = ModelOrigin.Probed) },
        )
    }

    private fun degradedSnapshot(
        runtime: RuntimeKind,
        cached: CatalogSnapshot?,
        failureReason: String?,
    ): CatalogSnapshot {
        val notice = failureReason?.let { "Live model probe failed ($it); using cached/fallback catalog." }
            ?: "Live model probe returned no models; using cached/fallback catalog."
        if (cached != null && cached.models.isNotEmpty()) {
            return cached.copy(
                origin = ModelOrigin.Cached,
                notes = (cached.notes + notice).distinct(),
            )
        }
        val fallback = fallbacks(runtime)
        return fallback.copy(
            origin = ModelOrigin.Fallback,
            notes = (fallback.notes + notice).distinct(),
        )
    }

    private suspend fun markCacheHit(runtime: RuntimeKind) = gate.withLock {
        val current = phases[runtime] ?: CatalogPhase.Cold
        if (current == CatalogPhase.Cold) {
            phases[runtime] = CatalogLifecycle.step(current, CatalogLifecycle.loadCache)
        }
    }

    private suspend fun markProbeStarted(runtime: RuntimeKind, hadStaleCache: Boolean) = gate.withLock {
        var current = phases[runtime] ?: CatalogPhase.Cold
        if (current == CatalogPhase.Cold && hadStaleCache) {
            current = CatalogLifecycle.step(current, CatalogLifecycle.loadStaleCache)
        }
        if (current != CatalogPhase.Probing) {
            phases[runtime] = CatalogLifecycle.step(current, CatalogLifecycle.beginProbe)
        }
    }

    private suspend fun markProbeSucceeded(runtime: RuntimeKind) = gate.withLock {
        val current = phases[runtime] ?: CatalogPhase.Probing
        if (current == CatalogPhase.Probing) {
            phases[runtime] = CatalogLifecycle.step(current, CatalogLifecycle.probeSucceeded)
        }
    }

    private suspend fun markProbeFailed(runtime: RuntimeKind) = gate.withLock {
        val current = phases[runtime] ?: CatalogPhase.Probing
        if (current == CatalogPhase.Probing) {
            phases[runtime] = CatalogLifecycle.step(current, CatalogLifecycle.probeFailed)
        }
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 5L * 60L * 1_000L
        private val RESETTABLE_PHASES = setOf(CatalogPhase.Fresh, CatalogPhase.Stale, CatalogPhase.Degraded)

        fun cacheKey(runtime: RuntimeKind): String = "runtime:${runtime.name.lowercase()}"
    }
}
