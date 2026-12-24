package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeSymbols
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * [ServiceKernel] answered by `libreaktor_service` through critical Panama FFM downcalls: the native core
 * reads the UTF-8 bytes and writes each answer in place on the Java heap, so a query allocates nothing
 * off-heap. Kotlin enums cross the C11 ABI as their ordinals, which follow the spec's codes.
 */
internal class CppServiceKernel(symbols: NativeSymbols) : ServiceKernel {
    override val backend: KernelBackend = KernelBackend.NativeCpp

    private val opId = symbols.function("rservice_op_id", OP_ID, critical = true)
    private val classify = symbols.function("rservice_classify", CLASSIFY, critical = true)
    private val mayRetry = symbols.function("rservice_may_retry", MAY_RETRY, critical = true)
    private val visibility = symbols.function("rservice_mcp_visibility", MCP_VISIBILITY, critical = true)

    override fun opId(utf8: ByteArray): UInt {
        val id = IntArray(1)
        val code = opId.invokeExact(MemorySegment.ofArray(utf8), utf8.size, MemorySegment.ofArray(id)) as Int
        require(code == OK) { "An operation id hashes well-formed UTF-8 only" }
        return id[0].toUInt()
    }

    override fun classify(status: Int): CallOutcome =
        CallOutcome.entries[answer { classify.invokeExact(status, it) as Int }]

    override fun mayRetry(kind: FailureKind, status: Int, notExecuted: Boolean, retriable: Boolean): Boolean =
        answer { mayRetry.invokeExact(kind.ordinal, status, notExecuted.bit(), retriable.bit(), it) as Int } == 1

    override fun mcpVisibility(exposure: McpExposure, effect: Effect): McpVisibility =
        McpVisibility.entries[answer { visibility.invokeExact(exposure.ordinal, effect.ordinal, it) as Int }]
}

private const val OK = 0

private val OP_ID = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)
private val CLASSIFY = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS)
private val MAY_RETRY = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)
private val MCP_VISIBILITY = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)

/** Runs a C11 entry point that writes one answer through the address [call] receives, and returns it. */
private inline fun answer(call: (MemorySegment) -> Int): Int {
    val answer = IntArray(1)
    val code = call(MemorySegment.ofArray(answer))
    check(code == OK) { "libreaktor_service refused arguments every Kotlin value admits (status $code)" }
    return answer[0]
}

private fun Boolean.bit(): Int = if (this) 1 else 0
