package dev.shibasis.reaktor.tooling.gate

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ApprovalEvent
import dev.shibasis.reaktor.tooling.mcp.door.CallerProofKind
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval.State
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.SeatMode
import java.io.File

fun main(args: Array<String>) {
    require(args.size == 2)
    val kotlin = GateKernel.select(GateKernelBackend.PureKotlin)
    val native = GateKernel.select(GateKernelBackend.NativeCpp)
    check(GateKernel.select() === native)
    File(args[1]).outputStream().buffered().use { output ->
        File(args[0]).useLines { lines ->
            lines.forEach { line ->
                val (command, numbers) = line.split(" ", limit = 2)
                val codes = numbers.split(' ').map(String::toInt)
                val result = evaluate(kotlin, command, codes)
                check(evaluate(native, command, codes) == result) { "JVM FFM disagrees on $line" }
                output.write(result)
            }
        }
    }
}

private fun evaluate(kernel: GateKernel, command: String, codes: List<Int>): Int = when (command) {
    "c" -> if (kernel.covers(SafetyClass.entries[codes[0]], SafetyClass.entries[codes[1]])) 1 else 0

    "a" -> kernel.approvalStep(State.entries[codes[0]], ApprovalEvent.entries[codes[1]])?.ordinal ?: 255

    "d" -> kernel.decide(
        OperationSeatPolicy(
            SeatMode.entries[codes[0]], SafetyClass.entries[codes[5]], SafetyClass.entries[codes[6]],
            SafetyClass.entries.filterTo(mutableSetOf()) { (codes[7] and (1 shl it.rank)) != 0 },
        ),
        SafetyClass.entries[codes[1]],
        ProductionAction.entries[codes[2]],
        CallerProofKind.entries[codes[3]],
        ProofVerification.entries[codes[4]],
    ).ordinal

    else -> error("Unknown parity operation $command")
}
