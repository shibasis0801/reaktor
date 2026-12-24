package dev.shibasis.reaktor.tooling.idb

import io.grpc.ManagedChannel
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.netty.channel.EventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.MultiThreadIoEventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.nio.NioIoHandler
import io.grpc.netty.shaded.io.netty.channel.socket.nio.NioDomainSocketChannel
import io.grpc.netty.shaded.io.netty.util.concurrent.DefaultThreadFactory
import java.net.UnixDomainSocketAddress
import java.util.concurrent.TimeUnit

internal class UnixGrpcChannel private constructor(
    val channel: ManagedChannel,
    private val eventLoop: EventLoopGroup,
) : AutoCloseable {
    override fun close() {
        eventLoop.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly()
    }

    companion object {
        fun open(endpoint: UdsEndpoint, maxInboundBytes: Int): UnixGrpcChannel {
            endpoint.requirePrivateSocket()
            val address = UnixDomainSocketAddress.of(endpoint.path)
            val eventLoop = MultiThreadIoEventLoopGroup(
                1,
                DefaultThreadFactory("idb-uds", true),
                NioIoHandler.newFactory(),
            )
            return runCatching {
                val channel = NettyChannelBuilder.forAddress(address)
                    .channelType(NioDomainSocketChannel::class.java, UnixDomainSocketAddress::class.java)
                    .eventLoopGroup(eventLoop)
                    .overrideAuthority("localhost")
                    .usePlaintext()
                    .maxInboundMessageSize(maxInboundBytes)
                    .build()
                UnixGrpcChannel(channel, eventLoop)
            }.onFailure {
                eventLoop.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly()
            }.getOrThrow()
        }
    }
}
