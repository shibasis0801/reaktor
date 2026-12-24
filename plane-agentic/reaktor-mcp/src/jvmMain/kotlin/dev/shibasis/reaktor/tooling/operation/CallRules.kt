package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.DoorAuthority
import dev.shibasis.reaktor.tooling.mcp.door.DoorDecision
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.ProductionTargets
import dev.shibasis.reaktor.tooling.mcp.door.SeatMode
import dev.shibasis.reaktor.tooling.mcp.door.SeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.TargetLocality
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class CallRules(
    val effect: (JsonObject, CallCaller) -> SafetyClass,
    val ownPlan: suspend (JsonObject, CallCaller) -> Boolean = { _, _ -> false },
    val confirmationPhrase: (JsonObject, CallCaller) -> String? = { _, _ -> null },
    val person: (JsonObject, CallCaller) -> Boolean = { _, _ -> false },
    val productionAction: (JsonObject, CallCaller) -> ProductionAction = { _, _ -> ProductionAction.Ordinary },
    /** Typed and contract operations declare remote effects; only an in-process tool's hint is local. */
    val locality: TargetLocality = TargetLocality.Remote,
    val bindsAuthPlan: Boolean = false,
    val hasDeclaredEffect: Boolean = true,
) {
    fun classify(invocation: Invocation, declared: SafetyClass): BoundCall {
        val args = invocation.arguments
        val caller = invocation.caller
        val classified = effect(args, caller)
        val action = productionAction(args, caller)
        val review = review(args, caller)
        val localAuthPlan = bindsAuthPlan && (args["environment"] as? JsonPrimitive) in LocalAuthEnvironments
        // The stored-plan classifier must confirm the local or dev effect before narrowing the declaration.
        val boundDeclaration = if (
            localAuthPlan && classified == SafetyClass.NonProductionWrite && !review.person &&
            action == ProductionAction.Ordinary && !ProductionTargets.boundToProduction(args)
        ) {
            SafetyClass.NonProductionWrite
        } else {
            declared
        }
        return BoundCall(invocation, boundDeclaration.raisedBy(classified), action, review, locality, hasDeclaredEffect)
    }

    fun review(args: JsonObject, caller: CallCaller) = Review(person(args, caller), confirmationPhrase(args, caller))

    private companion object {
        val LocalAuthEnvironments = setOf(JsonPrimitive("local"), JsonPrimitive("dev"))
    }
}

internal data class Review(val person: Boolean, val phrase: String?) {
    fun needsApproval(seat: SeatPolicy): Boolean =
        person || (phrase != null && seat.mode != SeatMode.FullAccess && !seat.superadmin)
}

internal data class BoundCall(
    val invocation: Invocation,
    val effect: SafetyClass,
    val action: ProductionAction,
    val review: Review,
    val locality: TargetLocality = TargetLocality.Remote,
    val hasDeclaredEffect: Boolean = true,
) {
    fun decide(seat: SeatPolicy, ownPlan: Boolean): DoorDecision {
        val baseline = DoorAuthority.decide(effect, seat, ownPlan)
        val allowed = baseline == DoorDecision.Allowed ||
            (baseline is DoorDecision.Ask && canPrepareLocally(seat))
        if (!allowed) return baseline
        return if (review.needsApproval(seat)) DoorDecision.Ask(effect) else DoorDecision.Allowed
    }

    fun canPrepareLocally(seat: SeatPolicy): Boolean = hasDeclaredEffect && seat.allowsLocalPreparation(effect)
}

/** Keep workspace-local preparation usable under the legacy live-read and guarded plan policies. */
private fun SeatPolicy.allowsLocalPreparation(effect: SafetyClass): Boolean {
    val legacyPlanEffects = allow == SafetyClass.UnknownRemoteEffect || allow == SafetyClass.LiveRead
    val legacyPlanSeat = mode == SeatMode.Guarded && plans && legacyPlanEffects
    return when {
        legacyPlanSeat -> effect == SafetyClass.LocalEphemeral || effect == SafetyClass.LocalArtifactWrite
        mode == null && allow == SafetyClass.LiveRead -> effect == SafetyClass.LocalEphemeral
        else -> false
    }
}
