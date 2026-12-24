package dev.shibasis.reaktor.conductor.placement

import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.serialization.Serializable

@Serializable
enum class PreflightVerdict { Pass, Warn, Refuse }

@Serializable
data class PreflightCheck(
    val capability: String,
    val verdict: PreflightVerdict,
    val detail: String,
    val alternatives: List<ExecutionTarget> = emptyList(),
) {
    companion object {
        fun of(capability: String, refusal: String?, passed: String = "Ready"): PreflightCheck =
            if (refusal == null) PreflightCheck(capability, PreflightVerdict.Pass, passed)
            else PreflightCheck(capability, PreflightVerdict.Refuse, refusal)
    }
}

@Serializable
data class ExecutionPreflight(
    val provider: RuntimeKind,
    val target: ExecutionTarget,
    val placement: ExecutionPlacement?,
    val checks: List<PreflightCheck>,
) {
    val admitted: Boolean get() = checks.none { it.verdict == PreflightVerdict.Refuse }

    val refusal: PreflightCheck? get() = checks.firstOrNull { it.verdict == PreflightVerdict.Refuse }
}

@Serializable
data class ProviderTargets(
    val runtime: RuntimeKind,
    val placements: Map<ExecutionTarget, ExecutionPlacement> = emptyMap(),
    val refusals: Map<ExecutionTarget, String> = emptyMap(),
) {
    companion object {
        fun of(runtime: RuntimeKind, decisions: Map<ExecutionTarget, Placement>): ProviderTargets {
            val placed = decisions.filterValues { it is Placement.Placed }
                .mapValues { (it.value as Placement.Placed).placement }
            val refused = decisions.filterValues { it is Placement.Refused }
                .mapValues { (it.value as Placement.Refused).message }
            return ProviderTargets(runtime, placed, refused)
        }
    }
}
