package dev.shibasis.reaktor.cloud.act

import dev.shibasis.reaktor.cloud.api.WritePlans
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.operation.OperationCall
import kotlinx.serialization.json.Json
import java.security.MessageDigest

object ActProofs {
    const val ProductFreeTenant: String = "workspace"
    private val Tenant = Regex("""^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$""")

    fun tenant(requested: String?): String {
        val tenant = requested?.trim() ?: return ProductFreeTenant
        require(Tenant.matches(tenant)) { "Tenant must match ${Tenant.pattern}: '$requested'" }
        return tenant
    }

    internal fun digest(proof: ActProof): String = MessageDigest.getInstance("SHA-256")
        .digest(WritePlans.canonical(Json.encodeToJsonElement(ActProof.serializer(), proof)).toByteArray())
        .joinToString("") { "%02x".format(it) }
}

/** Binds this call's verified caller to one act on [target] under the plan whose digest is [planDigest]. */
fun OperationCall.prove(
    target: String,
    planDigest: String,
    scope: ActScope,
    nowMillis: Long = System.currentTimeMillis(),
): ActProof {
    require(ActProofs.tenant(scope.tenant) == scope.tenant) { "Tenant '${scope.tenant}' is not canonical" }
    val (origin, binding, attested) = verifiedProof.parts()
    val unsigned = ActProof(
        operation = invocation.operation.value,
        target = target,
        planDigest = planDigest,
        scope = scope,
        callerPrincipal = invocation.caller.principal?.takeIf(String::isNotBlank) ?: attested,
        callerSeat = invocation.caller.seat,
        proofOrigin = origin,
        proofBindingDigest = binding,
        requestId = invocation.requestId,
    )
    return unsigned.copy(operationDigest = ActProofs.digest(unsigned), recordedAtMillis = nowMillis)
}

private fun CallerProof.parts(): Triple<String, String?, String?> = when (this) {
    CallerProof.UnsignedAgent -> Triple("UnsignedAgent", null, null)
    is CallerProof.LocalUserClick -> Triple("LocalUserClick", bindingDigest, principalId)
    is CallerProof.DesktopTouchId -> Triple("DesktopTouchId", attestation.bindingDigest, attestation.principalId)
    is CallerProof.MobileBiometric -> Triple("MobileBiometric", attestation.bindingDigest, attestation.principalId)
}
