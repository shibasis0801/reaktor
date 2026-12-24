package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.workspace.ResolvedTaskSeat
import dev.shibasis.reaktor.conductor.workspace.TaskGraphDraft
import dev.shibasis.reaktor.conductor.workspace.TaskSeat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.BenchTrack")
enum class BenchTrack(val title: String, val summary: String) {
    AtlasInvestigation(
        "Atlas & Context",
        "Read-only symbol navigation, blast-radius analysis, and contract verification without context bloat.",
    ),
    BlindReview(
        "Blind Defect Review",
        "Cross-vendor defect detection on planted issues with zero file or line hints.",
    ),
    ScopedBuild(
        "Scoped KMP Build",
        "Multiplatform Kotlin implementation, focused unit check, and independent cross-vendor review.",
    ),
    TieredEscalation(
        "Tiered Escalation",
        "Fast worker seat escalating to a frontier model only on check failure or review repair.",
    ),
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.BenchQuotaTier")
enum class BenchQuotaTier(val title: String, val targetTokens: Long, val summary: String) {
    Micro(
        "Micro",
        90_000L,
        "Low-cost smoke and read-only review (~50k–120k tokens). Safe for frequent model checks.",
    ),
    Standard(
        "Standard",
        220_000L,
        "Scoped write, narrow unit check, and cross-vendor review (~140k–260k tokens).",
    ),
    Extended(
        "Extended",
        480_000L,
        "Tiered escalation and multi-round repair trials (~250k–600k tokens).",
    ),
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentBenchDefect")
data class AgentBenchDefect(val id: String, val kind: String, val path: String, val from: Int, val through: Int = from)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentBenchConfiguration")
data class AgentBenchConfiguration(
    val id: String,
    val slots: Map<String, TaskSeat>,
    val estimatedTokens: Long? = null,
    val label: String = "",
    val description: String = "",
) {
    val displayLabel: String get() = label.ifBlank { id }
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentBenchScenario")
data class AgentBenchScenario(
    val id: String,
    val title: String,
    val revisions: Map<String, String>,
    val draft: TaskGraphDraft,
    val defects: List<AgentBenchDefect> = emptyList(),
    val version: Int = 1,
    val suite: String = "reaktor-plus",
    val track: BenchTrack = BenchTrack.ScopedBuild,
    val quotaTier: BenchQuotaTier = BenchQuotaTier.Standard,
    val summary: String = "",
    val whyItMatters: String = "",
    val presets: List<AgentBenchConfiguration> = emptyList(),
    val tags: List<String> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.board.AgentBenchBinding")
data class AgentBenchBinding(
    val scenario: AgentBenchScenario,
    val scenarioRevision: String,
    val configuration: String,
    val seats: Map<String, ResolvedTaskSeat>,
    val repeat: Int,
    val repeats: Int,
    val ownerBuild: String,
    val estimatedTokens: Long?,
    val definition: String = "",
)
