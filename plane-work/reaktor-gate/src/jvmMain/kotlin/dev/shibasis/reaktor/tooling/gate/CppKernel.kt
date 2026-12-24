package dev.shibasis.reaktor.tooling.gate

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent
import dev.shibasis.reaktor.tooling.mcp.door.CallerProofKind
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.operation.Access
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Path

internal class CppKernel(symbols: SymbolLookup) : GateKernel {
    override val backend = GateKernelBackend.NativeCpp

    private val abiVersion = symbols.bind("rgate_abi_version", JAVA_INT)
    private val specFingerprint = symbols.bind("rgate_spec_fingerprint", JAVA_LONG)
    private val covering = symbols.bind("rgate_covers", JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)
    private val decision =
        symbols.bind("rgate_decide", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)
    private val step = symbols.bind("rgate_approval_step", JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)

    init {
        require(abiVersion.invokeExact() as Int == GateSpec.ABI_VERSION) { "rgate ABI version mismatch" }
        require(specFingerprint.invokeExact() as Long == GateSpec.fingerprint) {
            "rgate policy spec mismatch"
        }
    }

    override fun covers(higher: SafetyClass, lower: SafetyClass): Boolean = result { _, output ->
        covering.invokeExact(higher.rank, lower.rank, output) as Int
    } == 1

    override fun decide(
        policy: OperationSeatPolicy,
        effect: SafetyClass,
        action: ProductionAction,
        proof: CallerProofKind,
        verification: ProofVerification,
    ): Access {
        val code = result { arena, output ->
            val seat = arena.allocate(JAVA_INT, 4)
            seat.setAtIndex(JAVA_INT, 0, policy.mode.ordinal)
            seat.setAtIndex(JAVA_INT, 1, policy.allow.rank)
            seat.setAtIndex(JAVA_INT, 2, policy.ask.rank)
            seat.setAtIndex(JAVA_INT, 3, policy.prohibited.fold(0) { mask, denied -> mask or (1 shl denied.rank) })
            decision.invokeExact(seat, effect.rank, action.ordinal, proof.ordinal, verification.ordinal, output) as Int
        }
        return Access.entries[requireNotNull(code)]
    }

    override fun approvalStep(state: State, event: ApprovalEvent): State? = result { _, output ->
        step.invokeExact(state.ordinal, event.ordinal, output) as Int
    }?.let(State.entries::get)

    private inline fun result(call: (Arena, MemorySegment) -> Int): Int? = Arena.ofConfined().use { arena ->
        val output = arena.allocate(JAVA_INT)
        when (val status = call(arena, output)) {
            GateSpec.OK -> output.get(JAVA_INT, 0)
            GateSpec.NO_TRANSITION -> null
            else -> error("rgate rejected a typed request (status $status)")
        }
    }

    companion object {
        /** Loads only the explicitly configured, trusted library; with none configured the caller stays pure Kotlin. */
        fun load(library: Path): GateKernel = CppKernel(SymbolLookup.libraryLookup(library, Arena.global()))

        private fun SymbolLookup.bind(name: String, result: MemoryLayout, vararg parameters: MemoryLayout) =
            Linker.nativeLinker().downcallHandle(find(name).orElseThrow(), FunctionDescriptor.of(result, *parameters))
    }
}
