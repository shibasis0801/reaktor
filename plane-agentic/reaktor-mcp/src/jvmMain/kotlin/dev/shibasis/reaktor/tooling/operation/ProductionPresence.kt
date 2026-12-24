package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.code.planFingerprint
import dev.shibasis.reaktor.tooling.mcp.door.DoorAuthority
import dev.shibasis.reaktor.tooling.mcp.door.GateRequest
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.ProductionTargets

/**
 * A trusted red-list classification always stands. The shared floor can also raise a generic call
 * using its registered operation, effect, target locality and production binding.
 */
internal object ProductionPresence {
    fun enforce(call: BoundCall): BoundCall {
        if (call.action != ProductionAction.Ordinary) return call
        return call.copy(action = classify(call))
    }

    private fun classify(call: BoundCall): ProductionAction = ProductionTargets.action(
        call.effect, call.invocation.arguments, call.locality, call.invocation.operation.value,
    )

    fun binding(call: BoundCall, catalog: CatalogEntry): GateRequest {
        val invocation = call.invocation
        val caller = invocation.caller
        val arguments = DoorAuthority.fingerprint(caller.seat, catalog.provider, catalog.id.value, invocation.arguments)
        val digest = planFingerprint(
            listOf(
                "production-presence-v1", arguments, caller.principal.orEmpty(), caller.runId.orEmpty(),
                call.effect.name, call.action.name, call.review.phrase.orEmpty(),
            ),
        )
        return GateRequest(call.effect, digest, call.action)
    }
}
