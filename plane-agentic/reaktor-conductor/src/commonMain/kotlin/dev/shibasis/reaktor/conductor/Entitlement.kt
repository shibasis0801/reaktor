package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.conductor.local.catalog.CatalogSnapshot
import dev.shibasis.reaktor.conductor.local.catalog.ModelOrigin
import kotlinx.serialization.Serializable

@Serializable
enum class Entitlement {
    ChatGptChat,
    Codex,
    ClaudeSubscription,
    GoogleAgent,
    GeminiCli,
    GeminiApp,
    OpenAiApi,
    AnthropicApi,
    GoogleApi,
    CloudflareAi,
    LocalModel,
}

@Serializable
data class EntitlementAdmission(
    val entitlement: Entitlement,
    val paused: Boolean = false,
    val reason: String = "",
    val revision: Long = 0,
    val updatedAt: Long? = null,
    val provenance: String = "Operator scheduling policy; remaining quota is unknown",
)

@Serializable
data class AgentEntitlement(
    val entitlement: Entitlement,
    val role: String,
    val transport: String,
    val provenance: String,
    val remainingPercent: Double? = null,
    val resetsAt: Long? = null,
)

fun Entitlement.defaultRuntime(): RuntimeKind = when (this) {
    Entitlement.Codex -> RuntimeKind.Codex
    Entitlement.ClaudeSubscription -> RuntimeKind.ClaudeCode
    Entitlement.GoogleAgent, Entitlement.GeminiCli, Entitlement.GeminiApp -> RuntimeKind.Gemini
    Entitlement.ChatGptChat -> RuntimeKind.ChatGptGemini
    Entitlement.CloudflareAi, Entitlement.OpenAiApi, Entitlement.AnthropicApi, Entitlement.GoogleApi ->
        RuntimeKind.Gateway
    Entitlement.LocalModel -> RuntimeKind.Local
}

fun RuntimeKind.entitlements(): List<AgentEntitlement> = entitlements(snapshot = null)

/**
 * Returns the compute entitlements for this runtime, enriched with live endpoint transport and
 * provenance when a runtime-probed [CatalogSnapshot] is available.
 */
fun RuntimeKind.entitlements(snapshot: CatalogSnapshot?): List<AgentEntitlement> = when (this) {
    RuntimeKind.Codex -> listOf(
        AgentEntitlement(
            Entitlement.Codex,
            "Agent",
            "Native CLI",
            "Requested subscription; native authentication determines billing. Remaining quota unknown.",
        ),
    )
    RuntimeKind.ClaudeCode -> listOf(
        AgentEntitlement(
            Entitlement.ClaudeSubscription,
            "Agent",
            "Native CLI",
            "Requested subscription; native authentication determines billing. Remaining quota unknown.",
        ),
    )
    RuntimeKind.Gemini -> listOf(
        AgentEntitlement(
            Entitlement.GoogleAgent,
            "Agent",
            "Antigravity · Gemini",
            "Saved Google account; runs as conversations in the Antigravity app when it is installed. " +
                "Native credit policies apply. No API fallback configured by Reaktor. Remaining quota unknown.",
        ),
    )
    RuntimeKind.ChatGptGemini -> listOf(
        AgentEntitlement(
            Entitlement.ChatGptChat,
            "Planner and reviewer",
            "Human handoff",
            "Operator-supplied ChatGPT response; entitlement and usage cannot be verified.",
        ),
    ) + RuntimeKind.Gemini.entitlements(snapshot)
    RuntimeKind.Gateway -> listOf(
        AgentEntitlement(
            Entitlement.CloudflareAi,
            "Agent",
            "Cloudflare AI REST",
            "The workspace's Cloudflare account. Workers AI models bill per neuron; " +
                "third-party models need AI Gateway credits.",
        ),
    )
    RuntimeKind.Local -> listOf(localEntitlement(snapshot))
    RuntimeKind.Echo -> emptyList()
}

private fun localEntitlement(snapshot: CatalogSnapshot?): AgentEntitlement {
    val kindLabel = snapshot?.endpointKind?.label ?: "OpenAI-compatible"
    val transport = if (snapshot?.endpointKind != null) {
        "$kindLabel · OpenAI-compatible streaming API"
    } else {
        "OpenAI-compatible chat API"
    }
    val detail = when {
        snapshot?.endpoint != null && snapshot.origin != ModelOrigin.Fallback ->
            "Model server at ${snapshot.endpoint} (${snapshot.origin.name.lowercase()}). " +
                "It spends no subscription or account; its cost is this machine's memory and time."
        else ->
            "A model server on this machine. It spends no subscription or account; " +
                "its cost is this machine's memory and time."
    }
    return AgentEntitlement(Entitlement.LocalModel, "Agent", transport, detail)
}
