package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.DualStack
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibrary
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure

/**
 * The contract rules of reaktor-service: operation ids, what a status comes to, when a failed call may be
 * repeated, and how an operation appears to agents. A pure Kotlin core and a C++23 core in
 * `libreaktor_service` answer bit for bit alike; `spec/service.spec.json` and `parity/vectors.txt` pin both.
 */
interface ServiceKernel {
    val backend: KernelBackend

    /** The 32-bit FNV-1a id of [utf8]; bytes that are not well-formed UTF-8 throw [IllegalArgumentException]. */
    fun opId(utf8: ByteArray): UInt

    /** The id of the UTF-8 bytes of [text], each lone surrogate hashed as U+FFFD, so every string has one id. */
    fun opId(text: String): UInt = opId(text.utf8())

    /** What a call answered with [status] comes to. */
    fun classify(status: Int): CallOutcome

    /**
     * True when a call that failed as [kind] with [status] may be repeated without repeating its effect: an
     * unavailable call when [status] is not 501 and it was [notExecuted] or is [retriable], an unknown
     * outcome only when [retriable], and never a rejection or a drifted contract.
     */
    fun mayRetry(kind: FailureKind, status: Int, notExecuted: Boolean, retriable: Boolean): Boolean

    /** How an operation with [effect] appears to agents when it is offered as [exposure]. */
    fun mcpVisibility(exposure: McpExposure, effect: Effect): McpVisibility

    companion object {
        val Library: NativeLibrary =
            NativeLibrary("service", abiVersion = 1, specFingerprint = 0x636eecce7056dfedUL.toLong())

        private val stack = DualStack(Library, PureServiceKernel, ::nativeServiceKernel)

        fun select(backend: KernelBackend = KernelBackend.Auto): ServiceKernel = stack.select(backend)
    }
}

internal expect fun nativeServiceKernel(): ServiceKernel?
