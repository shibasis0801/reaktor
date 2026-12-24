@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.ffi.tier3

import cnames.structs.rffi_net_client_t
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.IosFfiRuntime
import dev.shibasis.reaktor.native.rffi_net_call
import dev.shibasis.reaktor.native.rffi_net_call_pipeline
import dev.shibasis.reaktor.native.rffi_net_client_close
import dev.shibasis.reaktor.native.rffi_net_client_connect
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import kotlin.time.Duration
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.Foundation.NSLock

/**
 * Tier-3 iOS dual-stack IPv6/IPv4 multiplexed binary RFFI/1 client ([Link]) backed directly by
 * C++ `rffi_net_*` (`getaddrinfo(AF_UNSPEC)` NAT64/DNS64 compliant for Apple App Review).
 */
class IosNetRpcLink private constructor(
    private var client: CPointer<rffi_net_client_t>?,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    private val initialRespCap: Int = 65_536,
    deadline: Duration = DefaultDeadline,
) : Link(deadline), AutoCloseable {
    override val transport: String get() = "ffi-net-ios"
    override val supportsFastPath: Boolean get() = true

    private val lock = NSLock()
    private var inFlight = false
    private var closing = false

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    // One synchronous request owns the socket until its complete response has been read.
    private inline fun pinned(call: (CPointer<rffi_net_client_t>) -> Int): Int {
        val current = locked {
            if (closing) return -RffiProtocol.ERR_CLOSED
            if (inFlight) return -RffiProtocol.ERR_BACKPRESSURED
            checkNotNull(client).also { inFlight = true }
        }
        return try {
            call(current)
        } finally {
            val release = locked {
                inFlight = false
                if (closing) client.also { client = null } else null
            }
            if (release != null) rffi_net_client_close(release)
        }
    }

    private fun checked(n: Int, cap: Int, operation: String): Int {
        if (n == Int.MIN_VALUE || n > cap) throw RffiProtocol.toCallFailure(RffiProtocol.ERR_CONTRACT_DRIFT, operation)
        if (n < 0) throw RffiProtocol.toCallFailure(-n, operation)
        return n
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeNet(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeNet(operation, exchange.request)

    /** 1-RTT Cap'n Proto-style promise-pipelined multi-hop RPC chain. */
    fun callPipelineRaw(opIds: IntArray, firstRequest: ByteArray, respCap: Int = initialRespCap): ByteArray {
        require(opIds.size in 1..65536 && firstRequest.size <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(respCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val response = ByteArray(respCap)
        val n = pinned { cli ->
            opIds.usePinned { ops ->
                firstRequest.usePinned { req ->
                    response.usePinned { resp ->
                        rffi_net_call_pipeline(
                            cli, ops.addressOf(0).reinterpret(), opIds.size.toUInt(),
                            if (firstRequest.isEmpty()) null else req.addressOf(0).reinterpret(),
                            firstRequest.size.toUInt(),
                            if (respCap == 0) null else resp.addressOf(0).reinterpret(),
                            respCap.toUInt(),
                        )
                    }
                }
            }
        }
        return response.copyOf(checked(n, respCap, "rffi-pipeline-ios"))
    }

    private fun <In, Out> invokeNet(operation: Call<In, Out>, request: In): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for IosNetRpcLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for IosNetRpcLink")
        val reqBytes = reqCodec.encode(request)
        require(reqBytes.size <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val cap = initialRespCap.coerceAtLeast(reqBytes.size + 1024).coerceAtMost(RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val respBuf = ByteArray(cap)
        val opId = opIdMapper(operation).toUInt()
        val n = pinned { cli ->
            reqBytes.usePinned { req ->
                respBuf.usePinned { resp ->
                    rffi_net_call(
                        cli, opId, if (reqBytes.isEmpty()) null else req.addressOf(0).reinterpret(),
                        reqBytes.size.toUInt(), resp.addressOf(0).reinterpret(), cap.toUInt(),
                    )
                }
            }
        }
        return respCodec.decode(respBuf, 0, checked(n, cap, operation.id))
    }

    override fun close() {
        val current = locked {
            closing = true
            if (inFlight) null else client.also { client = null }
        }
        if (current != null) rffi_net_client_close(current)
    }

    companion object {
        fun connect(
            host: String,
            port: Int,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            initialRespCap: Int = 65_536,
            deadline: Duration = DefaultDeadline,
        ): IosNetRpcLink {
            require(port in 1..65535 && initialRespCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
            IosFfiRuntime.verifyAbi()
            val cli = rffi_net_client_connect(host, port.toUShort())
                ?: error("rffi_net_client_connect failed for $host:$port")
            return IosNetRpcLink(cli, opIdMapper, initialRespCap, deadline)
        }
    }
}
