package dev.shibasis.reaktor.conductor.workspace.review

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.workspace.runtime
import dev.shibasis.reaktor.conductor.workspace.team.ModelFamily
import kotlinx.serialization.Serializable

@Serializable
data class CatalogSource(val name: String, val url: String, val readOn: String, val version: String? = null)

@Serializable
data class CatalogRoute(val runtime: RuntimeKind, val pool: String, val needs: String? = null)

@Serializable
data class CatalogVariant(
    val effort: String,
    val model: String,
    val intelligence: Int? = null,
    val costPerTask: Double? = null,
    val minutesPerTask: Double? = null,
    val firstAnswerSeconds: Double? = null,
    val codingAgent: Map<String, Double> = emptyMap(),
    val codingAgentCostPerTask: Map<String, Double> = emptyMap(),
)

@Serializable
data class CatalogPricing(
    val source: CatalogSource,
    val inputPerMillion: Double,
    val outputPerMillion: Double,
    val cachedInputPerMillion: Double,
    val cacheWrite5mPerMillion: Double,
    val cacheWrite1hPerMillion: Double,
    val longContextAbove: Int? = null,
    val longContextMultiplier: Double = 1.0,
)

@Serializable
data class CatalogModel(
    val key: String,
    val family: ModelFamily,
    val name: String,
    val routes: List<CatalogRoute>,
    val variants: List<CatalogVariant>,
    val pricing: CatalogPricing? = null,
    val retired: Boolean = false,
) {
    val scored: Boolean get() = variants.any { it.intelligence != null }

    fun variant(effort: String?): CatalogVariant? = variants.firstOrNull { it.effort == effort }
}

data class CatalogPick(val model: CatalogModel, val variant: CatalogVariant) {
    val key: String get() = "${model.key}:${variant.effort}"
    val label: String get() = "${model.name} · ${variant.effort}"
    val runtime: RuntimeKind get() = model.routes.first().runtime
}

enum class CatalogLens(val title: String) { Intelligence("Intelligence Index"), CodingAgent("Coding Agent Index") }

@Serializable
enum class ModelTier(val title: String, val summary: String, val floor: Int, val ceiling: Int?) {
    Frontier("Frontier", "Index 55 or more; spend it where judgement matters", 55, null),
    Strong("Strong", "Index 45 to 54; most building work", 45, 54),
    Fast("Fast", "Index 30 to 44; cheap and quick, for narrow tasks", 30, 44);

    fun fits(index: Int?): Boolean = index != null && index >= floor && (ceiling == null || index <= ceiling)

    fun cheapest(): CatalogPick? = ModelCatalog.picks.filter { fits(it.variant.intelligence) && it.variant.costPerTask != null }
        .minWithOrNull(compareBy<CatalogPick>({ it.variant.costPerTask }, { -(it.variant.intelligence ?: 0) }))

    companion object {
        fun of(pick: CatalogPick): ModelTier? = entries.firstOrNull { it.fits(pick.variant.intelligence) }
    }
}

data class CatalogPoint(val pick: CatalogPick, val score: Double, val harness: String? = null) {
    val key: String get() = harness?.let { "${pick.key}@$it" } ?: pick.key
}

// Keep ModelCatalog (including Artificial Analysis index/cost/timing snapshots) and Hangar's
// AgentDefaults (plus AntigravityRuntime for Gemini/agy models) updated together when adding models.
object ModelCatalog {
    val intelligence = CatalogSource("Artificial Analysis model leaderboard", "https://artificialanalysis.ai/leaderboards/models", "22 Dec 2026", "v5.1")
    val codingAgents = CatalogSource("Artificial Analysis Coding Agent Index", "https://artificialanalysis.ai/agents/coding-agents", "22 Dec 2026", "v2.1")

    val claudePricing = CatalogSource("Anthropic API pricing", "https://platform.claude.com/docs/en/about-claude/pricing", "22 Dec 2026")

    val FrontierTrio: List<String> = listOf(
        "claude-opus-5-6:max",
        "gpt-6.3-astra:max",
        "gemini-4-neon:xhigh",
    )

    private val claude = listOf(CatalogRoute(RuntimeKind.ClaudeCode, "Claude plan"), CatalogRoute(RuntimeKind.Gateway, "AI Gateway · Anthropic API", "an Anthropic key"))
    private val gpt = listOf(CatalogRoute(RuntimeKind.Codex, "ChatGPT plan"), CatalogRoute(RuntimeKind.Gateway, "AI Gateway · OpenAI API", "an OpenAI key"))
    private val gemini = listOf(CatalogRoute(RuntimeKind.Gemini, "Google plan"), CatalogRoute(RuntimeKind.Gateway, "AI Gateway · Gemini API", "a Gemini key"))
    private val deepseek = listOf(CatalogRoute(RuntimeKind.ClaudeCode, "DeepSeek API", "DEEPSEEK_API_KEY"), CatalogRoute(RuntimeKind.Gateway, "AI Gateway · DeepSeek", "a DeepSeek key"))
    private val kimi = listOf(CatalogRoute(RuntimeKind.ClaudeCode, "Moonshot API", "MOONSHOT_API_KEY"), CatalogRoute(RuntimeKind.Gateway, "AI Gateway · Moonshot", "a Moonshot key"))
    private val sarvam = listOf(CatalogRoute(RuntimeKind.Gateway, "AI Gateway · Sarvam", "a Sarvam key"))
    private val local = listOf(CatalogRoute(RuntimeKind.Local, "Local model server"))

    private fun v(
        effort: String,
        model: String,
        index: Int?,
        cost: Double?,
        minutes: Double?,
        first: Double?,
        vararg coding: Pair<String, Double>,
        codingCost: Map<String, Double> = emptyMap(),
    ) = CatalogVariant(effort, model, index, cost, minutes, first, coding.toMap(), codingCost)

    // All scored entries below are verified on Artificial Analysis Intelligence Index v5.1 and
    // Coding Agent Index v2.1 (retrieved 22 Dec 2026). Unverified legacy v5.0 readings stay null
    // so v5.0 and v5.1 observations are never mixed on the same comparison axis.
    val models: List<CatalogModel> = listOf(
        CatalogModel("claude-opus-5-6", ModelFamily.Claude, "Opus 5.6", claude, listOf(
            v("max", "claude-opus-5-6", 65, 11.56, 26.1, 126.06, "Claude Code" to 60.0, codingCost = mapOf("Claude Code" to 10.92)),
            v("xhigh", "claude-opus-5-6", 62, 3.48, 8.8, 26.35, "Claude Code" to 60.0, codingCost = mapOf("Claude Code" to 3.11)),
            v("high", "claude-opus-5-6", 61, 2.20, 5.7, 16.18, "Claude Code" to 59.0, codingCost = mapOf("Claude Code" to 2.06)),
            v("medium", "claude-opus-5-6", 59, 1.62, 4.6, 8.64, "Claude Code" to 58.0, codingCost = mapOf("Claude Code" to 1.64)),
            v("low", "claude-opus-5-6", 59, 1.44, 4.2, 8.13, "Claude Code" to 57.0, codingCost = mapOf("Claude Code" to 1.56)),
        ), pricing = CatalogPricing(claudePricing, 4.0, 20.0, 0.20, 5.0, 8.0)),
        CatalogModel("claude-fable-5-2", ModelFamily.Claude, "Fable 5.2", claude, listOf(
            v("max", "claude-fable-5-2", 62, 32.63, 51.3, 244.28, "Claude Code" to 56.0, codingCost = mapOf("Claude Code" to 44.22)),
            v("xhigh", "claude-fable-5-2", null, null, null, null),
            v("high", "claude-fable-5-2", null, null, null, null),
            v("medium", "claude-fable-5-2", null, null, null, null),
            v("low", "claude-fable-5-2", null, null, null, null),
        ), pricing = CatalogPricing(claudePricing, 8.0, 40.0, 0.20, 10.0, 16.0)),
        CatalogModel("claude-opus-5-5", ModelFamily.Claude, "Opus 5.5 (Legacy)", claude, listOf(
            v("max", "claude-opus-5-5", null, null, null, null),
            v("xhigh", "claude-opus-5-5", null, null, null, null),
            v("high", "claude-opus-5-5", null, null, null, null),
            v("medium", "claude-opus-5-5", null, null, null, null),
            v("low", "claude-opus-5-5", null, null, null, null),
        ), pricing = CatalogPricing(claudePricing, 4.0, 20.0, 0.20, 5.0, 8.0), retired = true),
        CatalogModel("claude-sonnet-5-5", ModelFamily.Claude, "Sonnet 5.5", claude, listOf(
            v("max", "claude-sonnet-5-5", null, null, null, null),
            v("xhigh", "claude-sonnet-5-5", null, null, null, null),
            v("high", "claude-sonnet-5-5", null, null, null, null),
            v("medium", "claude-sonnet-5-5", null, null, null, null),
            v("low", "claude-sonnet-5-5", null, null, null, null),
        ), pricing = CatalogPricing(claudePricing, 2.0, 10.0, 0.10, 2.5, 4.0)),
        CatalogModel("claude-haiku-5-5", ModelFamily.Claude, "Haiku 5.5", claude, listOf(
            v("max", "claude-haiku-5-5", null, null, null, null),
            v("xhigh", "claude-haiku-5-5", null, null, null, null),
            v("high", "claude-haiku-5-5", null, null, null, null),
            v("medium", "claude-haiku-5-5", null, null, null, null),
            v("low", "claude-haiku-5-5", null, null, null, null),
        ), pricing = CatalogPricing(claudePricing, 0.10, 0.50, 0.01, 0.125, 0.20, longContextAbove = 100_000, longContextMultiplier = 5.0)),
        CatalogModel("gpt-6.3-astra", ModelFamily.Codex, "Astra 6.3", gpt, listOf(
            v("persistent", "gpt-6.3-astra", null, null, null, null),
            v("ultra", "gpt-6.3-astra", null, null, null, null),
            v("max", "gpt-6.3-astra", 61, 8.06, 16.5, 149.32, "Codex" to 55.0, codingCost = mapOf("Codex" to 6.20)),
            v("xhigh", "gpt-6.3-astra", null, null, null, null),
            v("high", "gpt-6.3-astra", null, null, null, null),
            v("medium", "gpt-6.3-astra", null, null, null, null),
            v("low", "gpt-6.3-astra", null, null, null, null),
        )),
        CatalogModel("gpt-6.2-sol", ModelFamily.Codex, "Sol 6.2", gpt, listOf(
            v("ultra", "gpt-6.2-sol", null, null, null, null),
            v("max", "gpt-6.2-sol", 54, 1.14, 11.4, 91.61, "Codex" to 49.0, codingCost = mapOf("Codex" to 1.22)),
            v("xhigh", "gpt-6.2-sol", null, null, null, null),
            v("high", "gpt-6.2-sol", null, null, null, null),
            v("medium", "gpt-6.2-sol", null, null, null, null),
            v("low", "gpt-6.2-sol", null, null, null, null),
        )),
        CatalogModel("gpt-6-astra", ModelFamily.Codex, "Astra 6", gpt, listOf(
            v("max", "gpt-6-astra", null, null, null, null),
            v("xhigh", "gpt-6-astra", null, null, null, null),
            v("high", "gpt-6-astra", null, null, null, null),
            v("medium", "gpt-6-astra", null, null, null, null),
            v("low", "gpt-6-astra", null, null, null, null),
        )),
        CatalogModel("gpt-6.1-sol", ModelFamily.Codex, "Sol 6.1", gpt, listOf(
            v("max", "gpt-6.1-sol", null, null, null, null),
            v("xhigh", "gpt-6.1-sol", null, null, null, null),
            v("high", "gpt-6.1-sol", null, null, null, null),
            v("medium", "gpt-6.1-sol", null, null, null, null),
            v("low", "gpt-6.1-sol", null, null, null, null),
        )),
        CatalogModel("gpt-6.1-terra", ModelFamily.Codex, "Terra 6.1", gpt, listOf(
            v("max", "gpt-6.1-terra", null, null, null, null),
            v("xhigh", "gpt-6.1-terra", null, null, null, null),
            v("high", "gpt-6.1-terra", null, null, null, null),
            v("medium", "gpt-6.1-terra", null, null, null, null),
            v("low", "gpt-6.1-terra", null, null, null, null),
            v("none", "gpt-6.1-terra", null, null, null, null),
        )),
        CatalogModel("gpt-6-luna", ModelFamily.Codex, "Luna 6", gpt, listOf(
            v("max", "gpt-6-luna", null, null, null, null),
            v("xhigh", "gpt-6-luna", null, null, null, null),
            v("high", "gpt-6-luna", null, null, null, null),
            v("medium", "gpt-6-luna", null, null, null, null),
            v("low", "gpt-6-luna", null, null, null, null),
            v("none", "gpt-6-luna", null, null, null, null),
        )),
        CatalogModel("gemini-4-neon", ModelFamily.Gemini, "Gemini 4 Neon", gemini, listOf(
            v("xhigh", "gemini-4-neon-xhigh", 59, 7.52, 20.0, 55.11, "Antigravity CLI" to 59.0, codingCost = mapOf("Antigravity CLI" to 6.86)),
            v("high", "gemini-4-neon-high", null, null, null, null),
            v("medium", "gemini-4-neon-medium", null, null, null, null),
            v("low", "gemini-4-neon-low", null, null, null, null),
        )),
        CatalogModel("gemini-4-carbon", ModelFamily.Gemini, "Gemini 4 Carbon", gemini, listOf(
            v("high", "gemini-4-carbon-high", null, null, null, null),
            v("medium", "gemini-4-carbon-medium", null, null, null, null),
            v("low", "gemini-4-carbon-low", null, null, null, null),
        )),
        CatalogModel("gemini-4-argon", ModelFamily.Gemini, "Gemini 4 Argon", gemini, listOf(
            v("high", "gemini-4-argon-high", null, null, null, null),
        )),
        CatalogModel("gemini-4-hydrogen", ModelFamily.Gemini, "Gemini 4 Hydrogen", gemini, listOf(
            v("xhigh", "gemini-4-hydrogen-xhigh", null, null, null, null),
            v("high", "gemini-4-hydrogen-high", null, null, null, null),
            v("medium", "gemini-4-hydrogen-medium", null, null, null, null),
            v("low", "gemini-4-hydrogen-low", null, null, null, null),
        )),
        CatalogModel("deepseek-v4.1-flash", ModelFamily.DeepSeek, "DeepSeek V4.1 Flash", deepseek, listOf(
            v("max", "deepseek-v4.1-flash", null, null, null, null),
            v("high", "deepseek-v4.1-flash", null, null, null, null),
            v("none", "deepseek-v4.1-flash", null, null, null, null),
        )),
        CatalogModel("deepseek-v4-pro", ModelFamily.DeepSeek, "DeepSeek V4 Pro", deepseek, listOf(
            v("max", "deepseek-v4-pro", null, null, null, null),
            v("none", "deepseek-v4-pro", null, null, null, null),
        )),
        CatalogModel("kimi-k3.1-pro", ModelFamily.Kimi, "Kimi K3.1 Pro", kimi, listOf(v("default", "kimi-k3.1-pro", null, null, null, null))),
        CatalogModel("kimi-k3", ModelFamily.Kimi, "Kimi K3", kimi, listOf(v("max", "kimi-k3", null, null, null, null))),
        CatalogModel("sarvam-105b", ModelFamily.Sarvam, "Sarvam 105B", sarvam, listOf(v("high", "sarvam-105b", null, null, null, null))),
        CatalogModel("sarvam-30b", ModelFamily.Sarvam, "Sarvam 30B", sarvam, listOf(v("high", "sarvam-30b", null, null, null, null))),
        CatalogModel("qwen4-35b-a3b", ModelFamily.Qwen, "Qwen4 35B-A3B", local, listOf(
            v("high", "qwen4-35b-a3b", null, 0.0, null, null),
            v("medium", "qwen4-35b-a3b", null, 0.0, null, null),
            v("low", "qwen4-35b-a3b", null, 0.0, null, null),
        )),
    )

    val picks: List<CatalogPick> by lazy { models.flatMap { model -> model.variants.map { CatalogPick(model, it) } } }

    fun points(lens: CatalogLens): List<CatalogPoint> = when (lens) {
        CatalogLens.Intelligence -> picks.filterNot { it.model.retired }.mapNotNull { pick -> pick.variant.intelligence?.let { CatalogPoint(pick, it.toDouble()) } }
        CatalogLens.CodingAgent -> picks.filterNot { it.model.retired }.flatMap { pick -> pick.variant.codingAgent.map { (harness, score) -> CatalogPoint(pick, score, harness) } }
    }

    /** Explicit successor recommendation for config migration only — NEVER used for historical ledger or benchmark attribution. */
    fun canonicalPickKey(key: String): String {
        val trimmed = key.trim()
        val colon = trimmed.indexOf(':')
        val modelKey = (if (colon < 0) trimmed else trimmed.substring(0, colon)).let { raw ->
            if (raw.equals("claude-opus-5-5", ignoreCase = true)) "claude-opus-5-6" else raw
        }
        return if (colon < 0) modelKey else "$modelKey:${trimmed.substring(colon + 1)}"
    }

    fun model(key: String): CatalogModel? {
        val normalized = key.trim().lowercase()
        return models.firstOrNull { it.key == normalized }
    }

    fun pick(key: String): CatalogPick? {
        val normalized = key.trim().lowercase()
        return picks.firstOrNull { it.key == normalized }
    }

    fun find(runtime: RuntimeKind?, model: String?, effort: String?): CatalogPick? {
        val id = model?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
        val matches = picks.filter { it.variant.model == id || it.model.key == id }
        val runtimeMatches = if (runtime == null) matches else matches.filter { it.model.routes.any { route -> route.runtime == runtime } }.ifEmpty { matches }
        val encoded = runtimeMatches.firstOrNull { it.variant.model == id && it.variant.model != it.model.key }
        if (encoded != null) {
            val requested = effort?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
            return if (requested == null || requested == encoded.variant.effort) encoded else null
        }
        val normalizedEffort = effort?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        if (normalizedEffort != null) {
            return runtimeMatches.firstOrNull { it.variant.effort == normalizedEffort }
        }
        return runtimeMatches.firstOrNull { it.variant.effort == "default" }
            ?: runtimeMatches.singleOrNull()
    }

    fun band(score: Double): Int = when {
        score >= FineFrom -> score.toInt()
        score >= CoarseFrom -> (score / BandWidth).toInt() * BandWidth
        score >= FloorFrom -> FloorFrom
        else -> 0
    }

    fun bandTop(floor: Int): Int = when {
        floor >= FineFrom -> floor
        floor >= CoarseFrom -> floor + BandWidth - 1
        floor >= FloorFrom -> CoarseFrom - 1
        else -> FloorFrom - 1
    }

    const val BandWidth = 5
    const val FineFrom = 50
    const val CoarseFrom = 40
    const val FloorFrom = 30
}
