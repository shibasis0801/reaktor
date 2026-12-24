package dev.shibasis.reaktor.conductor.placement

import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ToolPolicy
import kotlinx.serialization.Serializable

@Serializable
enum class ExecutionTarget {
    Auto,
    Managed,
    Desktop,
    ;

    companion object {
        const val Attribute = "executionTarget"

        fun of(attributes: Map<String, String>): ExecutionTarget =
            attributes[Attribute]?.let { name -> entries.firstOrNull { it.name == name } } ?: Auto
    }
}

@Serializable
enum class PlacementSurface { Managed, Desktop }

@Serializable
data class ExecutionPlacement(
    val target: ExecutionTarget,
    val surface: PlacementSurface,
    val runtime: String,
    val attended: Boolean = false,
)

data class PlacementDemand(
    val resume: ProviderSession? = null,
    val structuredOutput: Boolean = false,
    val tools: ToolPolicy = ToolPolicy(),
    val promptBytes: Int = 0,
) {
    companion object {
        fun of(request: AgentRequest): PlacementDemand = PlacementDemand(
            resume = request.resume,
            structuredOutput = request.outputSchema != null,
            tools = request.agent.tools,
            promptBytes = request.prompt.encodeToByteArray().size,
        )
    }
}

data class PlacementContext(
    val workingDirectory: String? = null,
    val managedContinuation: Boolean = false,
) {
    companion object {
        val Empty = PlacementContext()

        fun of(request: AgentRequest): PlacementContext = PlacementContext(
            workingDirectory = request.workingDirectory.takeIf(String::isNotBlank),
            managedContinuation = request.managedContinuation,
        )
    }
}

sealed interface Placement {
    data class Placed(val placement: ExecutionPlacement) : Placement

    data class Refused(
        val target: ExecutionTarget,
        val reason: String,
        val alternatives: List<ExecutionTarget>,
    ) : Placement {
        val message: String
            get() = if (alternatives.isEmpty()) reason
            else "${reason.trimEnd('.')}. Choose ${alternatives.joinToString(" or ")} instead."
    }
}

interface PlacedAgentRuntime : AgentRuntime {
    fun place(target: ExecutionTarget, demand: PlacementDemand): Placement

    fun place(target: ExecutionTarget, demand: PlacementDemand, context: PlacementContext): Placement =
        place(target, demand)
}

fun AgentRuntime.place(
    target: ExecutionTarget,
    demand: PlacementDemand,
    context: PlacementContext = PlacementContext.Empty,
): Placement =
    (this as? PlacedAgentRuntime)?.place(target, demand, context) ?: if (target == ExecutionTarget.Desktop) {
        target.refused("${kind.displayName} has no desktop app in this workspace", ManagedAlternatives)
    } else {
        target.on(PlacementSurface.Managed, "${kind.displayName} harness")
    }

object PlacementControls {
    fun supported(
        provider: RuntimeKind,
        surface: PlacementSurface,
        resuming: Boolean = false,
    ): Set<String> = when (provider) {
        RuntimeKind.Codex -> when {
            surface == PlacementSurface.Desktop && resuming -> setOf("start", "steer")
            else -> setOf(
                "start",
                "steer",
                "interrupt",
                "commandApproval",
                "fileApproval",
                "questions",
                "permissions",
                "elicitation",
            )
        }
        RuntimeKind.ClaudeCode -> when (surface) {
            PlacementSurface.Managed -> setOf("start", "steer", "interrupt", "questions", "permissions")
            PlacementSurface.Desktop -> setOf("start")
        }
        RuntimeKind.Gemini -> when (surface) {
            PlacementSurface.Desktop -> setOf("start", "steer", "interrupt")
            PlacementSurface.Managed -> setOf("start", "interrupt")
        }
        else -> setOf("start")
    }
}

fun ExecutionTarget.on(surface: PlacementSurface, runtime: String, attended: Boolean = false): Placement =
    Placement.Placed(ExecutionPlacement(this, surface, runtime, attended))

fun ExecutionTarget.refused(reason: String, alternatives: List<ExecutionTarget> = emptyList()): Placement =
    Placement.Refused(this, reason, alternatives)

fun Placement.placed(): ExecutionPlacement = when (this) {
    is Placement.Placed -> placement
    is Placement.Refused -> error(message)
}

val AgentSpec.executionTarget: ExecutionTarget get() = ExecutionTarget.of(attributes)

val ManagedAlternatives: List<ExecutionTarget> = listOf(ExecutionTarget.Managed, ExecutionTarget.Auto)

val DesktopAlternatives: List<ExecutionTarget> = listOf(ExecutionTarget.Desktop, ExecutionTarget.Auto)

private val RuntimeKind.displayName: String get() = when (this) {
    RuntimeKind.ClaudeCode -> "Claude Code"
    RuntimeKind.Gemini -> "Antigravity"
    else -> name
}
