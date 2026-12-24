package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure

/** The Kotlin reference core of [ServiceKernel], read straight from `spec/service.spec.json`. */
internal object PureServiceKernel : ServiceKernel {
    private const val OFFSET_BASIS = 2_166_136_261u
    private const val PRIME = 16_777_619u
    private const val NOT_IMPLEMENTED = 501

    private val Refusals = setOf(408, 429, 501, 503)
    private val RetriableEffects = setOf(Effect.ReadOnly, Effect.LiveRead)
    private val NeedsAPerson = setOf(
        Effect.ProductionReversibleWrite,
        Effect.CredentialWrite,
        Effect.DataMigration,
        Effect.Destructive,
        Effect.UnknownRemoteEffect,
    )

    override val backend: KernelBackend = KernelBackend.PureKotlin

    override fun opId(utf8: ByteArray): UInt {
        require(utf8.isWellFormedUtf8()) { "An operation id hashes well-formed UTF-8 only" }
        return utf8.fold(OFFSET_BASIS) { hash, byte -> hash.mixed(byte.toInt() and 0xFF) }
    }

    override fun opId(text: String): UInt {
        var hash = OFFSET_BASIS
        text.forEachUtf8Byte { hash = hash.mixed(it) }
        return hash
    }

    override fun classify(status: Int): CallOutcome = when (status) {
        in 200..299 -> CallOutcome.Success
        in Refusals -> CallOutcome.Failure
        in 400..499 -> CallOutcome.Rejection
        else -> CallOutcome.Unknown
    }

    override fun mayRetry(kind: FailureKind, status: Int, notExecuted: Boolean, retriable: Boolean): Boolean =
        when (kind) {
            FailureKind.Unavailable -> status != NOT_IMPLEMENTED && (notExecuted || retriable)
            FailureKind.OutcomeUnknown -> retriable
            FailureKind.Rejected, FailureKind.ContractDrift -> false
        }

    override fun mcpVisibility(exposure: McpExposure, effect: Effect): McpVisibility = when {
        !admits(exposure, effect) -> McpVisibility.Refused
        exposure == McpExposure.Hidden -> McpVisibility.Unlisted
        exposure == McpExposure.Confirm -> McpVisibility.Confirmed
        else -> McpVisibility.Callable
    }

    private fun admits(exposure: McpExposure, effect: Effect): Boolean = when (exposure) {
        McpExposure.Read -> effect in RetriableEffects
        McpExposure.Act -> effect !in NeedsAPerson
        McpExposure.Hidden, McpExposure.Confirm -> true
    }

    private fun UInt.mixed(byte: Int): UInt = (this xor byte.toUInt()) * PRIME
}
