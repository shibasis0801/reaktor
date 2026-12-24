package dev.shibasis.reaktor.tooling.gate

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent
import dev.shibasis.reaktor.tooling.mcp.door.CallerProofKind
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.operation.Access

enum class GateKernelBackend { Auto, NativeCpp, PureKotlin }

/** Policy arithmetic. The host verifies proof and request binding before passing [ProofVerification.Verified]. */
interface GateKernel {
    val backend: GateKernelBackend

    fun covers(higher: SafetyClass, lower: SafetyClass): Boolean

    fun decide(
        policy: OperationSeatPolicy,
        effect: SafetyClass,
        action: ProductionAction,
        proof: CallerProofKind,
        verification: ProofVerification,
    ): Access

    fun approvalStep(state: State, event: ApprovalEvent): State?

    companion object {
        private val native by lazy(::nativeGateKernel)

        fun select(backend: GateKernelBackend = GateKernelBackend.Auto): GateKernel = when (backend) {
            GateKernelBackend.Auto -> native.getOrNull() ?: PolicyKernel

            GateKernelBackend.NativeCpp -> native.getOrElse { reason ->
                error("A compatible, trusted rgate native library is unavailable: ${reason.message}")
            }

            GateKernelBackend.PureKotlin -> PolicyKernel
        }
    }
}

enum class ProofVerification { Unverified, Verified }

/** Only a library the host configured explicitly and that passed its trust checks; never a library search path. */
internal expect fun nativeGateKernel(): Result<GateKernel>
