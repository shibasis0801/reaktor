package dev.shibasis.reaktor.ffi.prototype

import dev.shibasis.reaktor.ffi.interop.InteropRuntime
import dev.shibasis.reaktor.ffi.interop.kernel.HostDispatch
import dev.shibasis.reaktor.ffi.interop.kernel.InteropKernel
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.NativeFfiRuntime
import dev.shibasis.reaktor.state.MachineInstance
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Immutable payload for booting or hot-swapping an updatable Hermes prototype flow bundle. */
data class FlowBundle(
    val id: String,
    val revision: Long,
    val bytes: ByteArray,
    val sourceName: String = "$id.js",
    val expectedFingerprint: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is FlowBundle && id == other.id && revision == other.revision &&
            sourceName == other.sourceName && expectedFingerprint == other.expectedFingerprint &&
            bytes.contentEquals(other.bytes))

    override fun hashCode(): Int =
        listOf(id, revision, sourceName, expectedFingerprint, bytes.contentHashCode()).hashCode()
}

/** Result of attempting to boot or atomically hot-swap a [FlowBundle]. */
sealed interface SwapOutcome {
    data class Activated(val bundleId: String, val revision: Long, val generation: Long, val fingerprint: String?) :
        SwapOutcome

    data class DriftRejected(val expected: String, val actual: String) : SwapOutcome

    data class Failed(val reason: String) : SwapOutcome
}

/** Active bundle metadata published after each successful boot or atomic swap. */
data class ActiveFlowRevision(
    val bundleId: String,
    val revision: Long,
    val generation: Long,
    val fingerprint: String?,
)

/**
 * Updatable flow runtime pairing a persistent native `rffi_runtime` handle with atomically
 * hot-swappable Hermes VM instances (`InteropRuntime`).
 *
 * Designed for rapid prototyping today (instant iOS/Android logic + UI flow updates) while
 * sharing the exact contract-fingerprint admission gate and persistent RFFI substrate needed
 * for production subgraph Code Push later.
 */
class HotSwapFlowRuntime(
    private val runtimeFactory: (HostDispatch) -> InteropKernel,
    private val sharedRffiHandle: Long = 0L,
    private val moduleName: String = DEFAULT_MODULE,
) : NativeFfiRuntime, AutoCloseable {
    private val lifecycle = MachineInstance(HotSwapLifecycle)
    private var activeVm: InteropRuntime? = null
    private var activeInfo: ActiveFlowRevision? = null
    private var generation: Long = 0L

    val phase: HotSwapPhase get() = lifecycle.state
    val current: ActiveFlowRevision? get() = activeInfo

    fun install(bundle: FlowBundle): SwapOutcome {
        val isInitial = activeVm == null
        lifecycle.fire(if (isInitial) HotSwapLifecycle.beginBoot else HotSwapLifecycle.beginSwap)
        return stageAndCommit(bundle, isInitial)
    }

    /** Dispatches a verified Rev 4 `RKSTRUCT` binary payload into the active Hermes flow VM. */
    @OptIn(ExperimentalEncodingApi::class)
    fun invokeStruct(operation: String, structBytes: ByteArray): ByteArray {
        val vm = activeVm ?: error("HotSwapFlowRuntime has no active flow bundle (phase=$phase)")
        val encoded = Base64.encode(structBytes)
        val responseB64 = vm.kernel.callTypeScript(moduleName, operation, encoded)
        return if (responseB64.isEmpty()) RffiProtocol.EMPTY_BYTES else Base64.decode(responseB64)
    }

    /** Renders the active flow's current binary UI blueprint (compatible with `PrototypeSession.mountBinary`). */
    fun renderFlow(inputBytes: ByteArray = RffiProtocol.EMPTY_BYTES): ByteArray =
        invokeStruct(OP_RENDER, inputBytes)

    /** Dispatches a binary UI event into the active flow VM (plugs directly into `PrototypeLogicChannel`). */
    fun dispatchFlow(eventBytes: ByteArray): ByteArray =
        invokeStruct(OP_DISPATCH, eventBytes)

    override fun callSyncLen(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int {
        if (activeVm == null) return -RffiProtocol.ERR_UNAVAILABLE
        val slice = if (reqLen == 0) RffiProtocol.EMPTY_BYTES else reqBytes.copyOfRange(reqOff, reqOff + reqLen)
        val out = runCatching { invokeStruct("op_$opId", slice) }
            .getOrElse { return -RffiProtocol.ERR_REJECTED }
        if (out.size > respCap) return -RffiProtocol.ERR_CONTRACT_DRIFT
        if (out.isNotEmpty()) out.copyInto(respDst, respOff)
        return out.size
    }

    override fun close() {
        val currentVm = activeVm
        activeVm = null
        activeInfo = null
        if (lifecycle.state != HotSwapPhase.Closed) {
            lifecycle.tryFire(HotSwapLifecycle.close)
        }
        currentVm?.close()
    }

    private fun stageAndCommit(bundle: FlowBundle, isInitial: Boolean): SwapOutcome {
        var staged: InteropRuntime? = null
        return try {
            staged = bootStaged(bundle)
            val actualFp = probeFingerprint(staged, bundle.expectedFingerprint)
            if (bundle.expectedFingerprint != null && actualFp != bundle.expectedFingerprint) {
                staged.close()
                finishFailure(isInitial)
                SwapOutcome.DriftRejected(bundle.expectedFingerprint, actualFp.orEmpty())
            } else {
                commitSwap(staged, bundle, actualFp, isInitial)
            }
        } catch (failure: Throwable) {
            runCatching { staged?.close() }
            finishFailure(isInitial)
            SwapOutcome.Failed(failure.message ?: failure::class.simpleName ?: "Hot-swap failed")
        }
    }

    private fun bootStaged(bundle: FlowBundle): InteropRuntime {
        val vm = InteropRuntime.using(factory = runtimeFactory)
        if (sharedRffiHandle != 0L) {
            vm.attachRffiRuntime(sharedRffiHandle)
        }
        if (vm.isHermesBytecode(bundle.bytes)) {
            vm.loadBytecode(bundle.bytes, bundle.sourceName)
        } else {
            vm.loadTypeScript(bundle.bytes.decodeToString(), bundle.sourceName)
        }
        return vm
    }

    private fun probeFingerprint(vm: InteropRuntime, expected: String?): String? =
        if (expected == null) null else vm.kernel.callTypeScript(moduleName, OP_FINGERPRINT, "").trim()

    private fun commitSwap(
        staged: InteropRuntime,
        bundle: FlowBundle,
        fingerprint: String?,
        isInitial: Boolean,
    ): SwapOutcome.Activated {
        val previous = activeVm
        val nextGen = ++generation
        activeVm = staged
        activeInfo = ActiveFlowRevision(bundle.id, bundle.revision, nextGen, fingerprint)
        lifecycle.fire(if (isInitial) HotSwapLifecycle.bootReady else HotSwapLifecycle.swapCommitted)
        if (previous != null) {
            runCatching { previous.close() }
        }
        return SwapOutcome.Activated(bundle.id, bundle.revision, nextGen, fingerprint)
    }

    private fun finishFailure(isInitial: Boolean) {
        lifecycle.fire(if (isInitial) HotSwapLifecycle.bootFailed else HotSwapLifecycle.swapRejected)
    }

    companion object {
        const val DEFAULT_MODULE = "prototype"
        const val OP_FINGERPRINT = "fingerprint"
        const val OP_RENDER = "render"
        const val OP_DISPATCH = "dispatch"
    }
}
