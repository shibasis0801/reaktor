package dev.shibasis.reaktor.ffi.codepush

import dev.shibasis.reaktor.ffi.graph.NativeRuntimeKind
import dev.shibasis.reaktor.ffi.graph.PlaceLinkFactory
import dev.shibasis.reaktor.ffi.graph.RuntimePlace
import dev.shibasis.reaktor.ffi.graph.remoteRuntime
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.HermesBinaryRuntime
import dev.shibasis.reaktor.ffi.tier1.HermesFfiHost
import dev.shibasis.reaktor.ffi.tier1.InProcessFfiLink
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.autoWire
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.DirectCallHandle
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import kotlinx.serialization.Serializable
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

@Serializable
data class VaultPutReq(val key: Long, val value: Long)

@Serializable
data class VaultGetReq(val key: Long)

@Serializable
data class VaultValResp(val value: Long)

private object VaultPutCodec : BinaryCodec<VaultPutReq> {
    override val schemaDigest: Long = 0x5253545200002001L
    override fun encode(value: VaultPutReq): ByteArray = ByteArray(16).also {
        RffiProtocol.putI64LE(it, 0, value.key)
        RffiProtocol.putI64LE(it, 8, value.value)
    }
    override fun encodeInto(value: VaultPutReq, dst: ByteArray, offset: Int): Int {
        RffiProtocol.putI64LE(dst, offset, value.key)
        RffiProtocol.putI64LE(dst, offset + 8, value.value)
        return 16
    }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): VaultPutReq =
        VaultPutReq(RffiProtocol.getI64LE(bytes, offset), RffiProtocol.getI64LE(bytes, offset + 8))
}

private object VaultGetCodec : BinaryCodec<VaultGetReq> {
    override val schemaDigest: Long = 0x5253545200002002L
    override fun encode(value: VaultGetReq): ByteArray = ByteArray(8).also {
        RffiProtocol.putI64LE(it, 0, value.key)
    }
    override fun encodeInto(value: VaultGetReq, dst: ByteArray, offset: Int): Int {
        RffiProtocol.putI64LE(dst, offset, value.key)
        return 8
    }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): VaultGetReq =
        VaultGetReq(RffiProtocol.getI64LE(bytes, offset))
}

private object VaultValCodec : BinaryCodec<VaultValResp> {
    override val schemaDigest: Long = 0x5253545200002003L
    override fun encode(value: VaultValResp): ByteArray = ByteArray(8).also {
        RffiProtocol.putI64LE(it, 0, value.value)
    }
    override fun encodeInto(value: VaultValResp, dst: ByteArray, offset: Int): Int {
        RffiProtocol.putI64LE(dst, offset, value.value)
        return 8
    }
    override fun decode(bytes: ByteArray, offset: Int, length: Int): VaultValResp =
        VaultValResp(RffiProtocol.getI64LE(bytes, offset))
}

/**
 * Native host capability service consumed by Kotlin/JS OTA feature graphs inside Hermes V1.
 * Bound over zero-copy [HermesBinaryRuntime] -> `ReaktorFFI.callBinary` -> C++23 `rffi_call_sync_len`.
 */
open class HostVaultService : Service("reaktor.codepush.vault") {
    override val wire: Wire get() = Wire.Binary
    open val put by binaryCall(VaultPutCodec, VaultValCodec, effect = Effect.LocalEphemeral)
    open val get by binaryCall(VaultGetCodec, VaultValCodec, effect = Effect.ReadOnly)
    open val reduce by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
}

/**
 * Intentionally drifted contract used to prove admission rejects incompatible OTA bundles
 * before hot-swapping, preserving live v1 execution with zero disruption.
 */
@Serializable
data class VaultAuditReq(val key: Long, val actorTag: Int)

open class DriftedHostVaultService : Service("reaktor.codepush.vault") {
    override val wire: Wire get() = Wire.Binary
    open val put by binaryCall(VaultPutCodec, VaultValCodec, effect = Effect.LocalEphemeral)
    open val get by binaryCall(VaultGetCodec, VaultValCodec, effect = Effect.ReadOnly)
    open val audit by call<VaultAuditReq, VaultValResp>(effect = Effect.ReadOnly)
}

/**
 * Real Reaktor Graph V1 consumer node running inside Hermes V1 via Kotlin/JS.
 * Never imports JSI or native handles directly; consumes [HostVaultService] via `by consumes(...)`.
 */
class CodePushFeatureNode(
    graph: Graph,
    val bundleVersion: Int,
) : BasicNode(graph) {
    private val vault by consumes(HostVaultService())

    fun executeSync(key: Long, value: Long): String {
        val multiplier = if (bundleVersion >= 2) 10L else 1L
        val stored = vault.put.callSync(VaultPutReq(key, value * multiplier))
        val recalled = vault.get.callSync(VaultGetReq(key))

        val payload = ByteArray(32).also {
            RffiProtocol.putI64LE(it, 0, recalled.value)
            RffiProtocol.putI64LE(it, 8, bundleVersion.toLong())
            RffiProtocol.putI64LE(it, 16, 33L)
            RffiProtocol.putI64LE(it, 24, 44L)
        }
        val reqBlock = RffiProtocol.wrapStructBlock(0x5253545200002010L, payload)
        val respBlock = vault.reduce.callSync(reqBlock)
        val reducedSum = RffiProtocol.getI64LE(respBlock, 64)
        val theme = if (bundleVersion >= 2) "indigo-v2" else "emerald-v1"
        val badge = if (bundleVersion >= 2) "OTA-v2-Live" else "OTA-v1-Live"

        return """{"version":$bundleVersion,"theme":"$theme","badge":"$badge","stored":${stored.value},"recalled":${recalled.value},"reduced":$reducedSum}"""
    }

    fun recallSync(key: Long): Long = vault.get.callSync(VaultGetReq(key)).value

    fun reduceCall() = vault.reduce
}

@OptIn(ExperimentalJsExport::class)
@JsExport
object CodePushRuntime {
    private var activeGraph: Graph? = null
    private var activeNode: CodePushFeatureNode? = null
    private var activeLink: InProcessFfiLink? = null
    private var activeBinary: HermesBinaryRuntime? = null
    private var directReduce: DirectCallHandle<ByteArray, ByteArray>? = null
    private var benchReqBlock: ByteArray? = null
    private var benchRespBuf: ByteArray? = null
    private var benchBatchReq: ByteArray? = null
    private var benchBatchResp: ByteArray? = null

    fun contractFingerprint(mode: String): String = when (mode) {
        "v3-drift" -> DriftedHostVaultService().fingerprint
        else -> HostVaultService().fingerprint
    }

    fun boot(version: Int): String {
        close()
        Reaktor.web()
        val hermesBin = HermesBinaryRuntime()
        val link = InProcessFfiLink(
            runtime = hermesBin,
            opIdMapper = { call ->
                when (call.name) {
                    "put" -> 3
                    "get" -> 4
                    "reduce" -> 2
                    else -> call.opId.toInt()
                }
            },
        )
        val factory = PlaceLinkFactory { _, _ -> link }
        val graph = Graph(label = "ota-codepush-v$version")
        val serviceTemplate = HostVaultService()
        graph.remoteRuntime(
            place = RuntimePlace.InProcess(NativeRuntimeKind.StaticHermes, fastPath = true),
            api = serviceTemplate,
            factory = factory,
        )
        val node = graph.Node { CodePushFeatureNode(it, version) }
        graph.autoWire()

        activeGraph = graph
        activeNode = node
        activeLink = link
        activeBinary = hermesBin
        directReduce = link.directHandle(node.reduceCall())

        val payload = ByteArray(32).also {
            RffiProtocol.putI64LE(it, 0, 11L)
            RffiProtocol.putI64LE(it, 8, 22L)
            RffiProtocol.putI64LE(it, 16, 33L)
            RffiProtocol.putI64LE(it, 24, 44L)
        }
        val block = RffiProtocol.wrapStructBlock(0x1BCDEF0123456789L, payload)
        benchReqBlock = block
        benchRespBuf = ByteArray(128)
        benchBatchReq = ByteArray(64 * 96).also { dst ->
            for (i in 0 until 64) block.copyInto(dst, i * 96)
        }
        benchBatchResp = ByteArray(64 * 72)

        return """{"status":"wired","version":$version,"fingerprint":"${serviceTemplate.fingerprint}","engine":"${HermesFfiHost.engineInfo()}","hbcVersion":${HermesFfiHost.bytecodeVersion()}}"""
    }

    fun executeFeature(key: Int, value: Int): String {
        val node = activeNode ?: throw IllegalStateException("CodePush graph not booted")
        return node.executeSync(key.toLong(), value.toLong())
    }

    fun recall(key: Int): Int {
        val node = activeNode ?: throw IllegalStateException("CodePush graph not booted")
        return node.recallSync(key.toLong()).toInt()
    }

    fun benchDirectHandle(iters: Int): Double {
        val handle = directReduce ?: throw IllegalStateException("DirectCallHandle not initialized")
        val req = benchReqBlock!!
        val resp = benchRespBuf!!
        var acc = 0.0
        for (i in 0 until iters) {
            val n = handle.invokeRaw(req, 0, req.size, resp, 0)
            if (n != 72) throw IllegalStateException("Unexpected binary response len=$n")
            acc += RffiProtocol.getI32LE(resp, 64).toDouble()
        }
        return acc
    }

    fun benchBatch(batches: Int, batchSize: Int): Double {
        val bin = activeBinary ?: throw IllegalStateException("HermesBinaryRuntime not initialized")
        val req = benchBatchReq!!
        val resp = benchBatchResp!!
        var acc = 0.0
        for (i in 0 until batches) {
            val ok = bin.batchCall(2, batchSize, 96, req, 72, resp)
            if (ok != batchSize) throw IllegalStateException("Unexpected batch ok=$ok")
            acc += RffiProtocol.getI32LE(resp, (batchSize - 1) * 72 + 64).toDouble()
        }
        return acc
    }

    fun close() {
        activeGraph?.close()
        activeGraph = null
        activeNode = null
        activeLink = null
        activeBinary = null
        directReduce = null
    }
}

fun installCodePushGlobal() {
    val g: dynamic = js("globalThis")
    g.ReaktorCodePush = CodePushRuntime
}
