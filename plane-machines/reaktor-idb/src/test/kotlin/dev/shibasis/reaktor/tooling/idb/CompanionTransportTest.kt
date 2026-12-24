package dev.shibasis.reaktor.tooling.idb

import dev.shibasis.reaktor.tooling.idb.proto.CompanionServiceGrpc
import dev.shibasis.reaktor.tooling.idb.proto.IdbProto
import io.grpc.Server
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.netty.shaded.io.netty.channel.MultiThreadIoEventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.nio.NioIoHandler
import io.grpc.netty.shaded.io.netty.channel.socket.nio.NioServerDomainSocketChannel
import io.grpc.stub.StreamObserver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.UnixDomainSocketAddress
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionTransportTest {
    @Test
    fun parsesLocalUnixEndpointForms() {
        val endpoint = UdsEndpoint(Path.of("/run/idb/grpc.sock"))
        assertEquals(endpoint, UdsEndpoint.parse("/run/idb/grpc.sock"))
        assertEquals(endpoint, UdsEndpoint.parse("unix:/run/idb/grpc.sock"))
        assertEquals(endpoint, UdsEndpoint.parse("unix:///run/idb/grpc.sock"))
        assertEquals(Path.of("/run/idb/local grpc.sock"), UdsEndpoint.parse("unix:/run/idb/local%20grpc.sock").path)
    }

    @Test
    fun rejectsRelativeTraversingRemoteAndOversizedEndpoints() {
        val invalid = listOf(
            "relative.sock", "unix:relative.sock", "unix://localhost/run/idb.sock",
            "unix:/run/idb.sock?option=1", "unix:/run/idb.sock#tag",
            "unix:/run/%2e%2e/idb.sock", "unix:/", "unix:/run/${"é".repeat(53)}.sock",
        )
        for (value in invalid) assertFailsWith<IllegalArgumentException>(value) { UdsEndpoint.parse(value) }
    }

    @Test
    fun localSocketNegotiatesGrpcAndCleansUpItsProcessAndDirectory(): Unit = runBlocking {
        val root = privateDirectory()
        val address = CompanionAddress.local(root)
        val endpoint = assertIs<UdsEndpoint>(address.endpoint)
        val process = child()
        try {
            SocketGrpcServer(endpoint).use {
                val companion = IdbCompanion.launch("fixture", 2_000, { address }) { arguments ->
                    val bind = listOf("--udid", "fixture", "--grpc-domain-sock", endpoint.path.toString())
                    assertEquals(bind + listOf("--log-level", "info"), arguments)
                    process
                }
                companion.use {
                    assertTrue(it.alive)
                    assertEquals(endpoint, it.endpoint)
                    assertEquals(0, it.port)
                    assertEquals("rwx------", mode(endpoint.path.parent))
                    assertEquals("rw-------", mode(endpoint.path))
                    it.client().use { client -> assertEquals("fixture", client.describe().udid) }
                }
                companion.close()
                assertFalse(companion.alive)
                assertFalse(process.isAlive)
                assertFalse(Files.exists(endpoint.path.parent))
                assertFailsWith<IllegalStateException> { companion.client() }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            deleteTemporaryTree(root)
        }
    }

    @Test
    fun tcpConstructorsStillSpeakToAnExistingCompanion(): Unit = runBlocking {
        val server = NettyServerBuilder.forPort(0).addService(DescribeTarget).build().start()
        try {
            IdbCompanionClient(port = server.port).use { assertEquals("fixture", it.describe().udid) }
        } finally {
            server.closeServer()
        }
    }

    @Test
    fun explicitSocketRequiresAnOwnerOnlyDirectoryAndAnUnusedPath() {
        val directory = privateDirectory()
        val path = directory.resolve("idb.sock")
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
            assertFailsWith<IllegalArgumentException> { CompanionAddress.unix(UdsEndpoint(path)) }
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
            Files.writeString(path, "existing entry")
            assertFailsWith<IllegalArgumentException> { CompanionAddress.unix(UdsEndpoint(path)) }
            assertEquals("existing entry", Files.readString(path))
        } finally {
            deleteTemporaryTree(directory)
        }
    }

    @Test
    fun explicitSocketRejectsSymlinkComponentsAndWritableAncestors() {
        val root = privateDirectory()
        try {
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            val directory = Files.createDirectory(root.resolve("private"), ownerOnly)
            val alias = Files.createSymbolicLink(root.resolve("alias"), directory)
            val endpoint = UdsEndpoint(directory.resolve("grpc.sock"))
            assertFailsWith<IllegalArgumentException> { CompanionAddress.unix(UdsEndpoint(alias.resolve("grpc.sock"))) }
            val target = Files.writeString(directory.resolve("target"), "untouched")
            Files.createSymbolicLink(endpoint.path, target)
            assertFailsWith<IllegalArgumentException> { CompanionAddress.unix(endpoint) }
            assertFailsWith<IllegalArgumentException> { IdbCompanionClient(endpoint) }
            assertEquals("untouched", Files.readString(target))
            Files.delete(endpoint.path)
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwxr-x"))
            assertFailsWith<IllegalArgumentException> { CompanionAddress.unix(endpoint) }
        } finally {
            deleteTemporaryTree(root)
        }
    }

    @Test
    fun explicitSocketReservationIsExclusiveAndReleasedOnClose() {
        val root = privateDirectory()
        val endpoint = UdsEndpoint(root.resolve("grpc.sock"))
        try {
            CompanionAddress.unix(endpoint).use {
                assertFailsWith<FileAlreadyExistsException> { CompanionAddress.unix(endpoint) }
            }
            CompanionAddress.unix(endpoint).close()
            assertEquals(0L, Files.list(root).use { it.count() })
        } finally {
            deleteTemporaryTree(root)
        }
    }

    @Test
    fun readinessTimeoutReleasesTheLocalAddress(): Unit = runBlocking {
        val root = privateDirectory()
        val address = CompanionAddress.local(root)
        val process = child()
        try {
            assertFailsWith<IllegalStateException> { IdbCompanion.launch("fixture", 200, { address }) { process } }
            assertFalse(process.isAlive)
            assertFalse(Files.exists(assertIs<UdsEndpoint>(address.endpoint).path.parent))
        } finally {
            process.destroyForcibly()
            deleteTemporaryTree(root)
        }
    }

    @Test
    fun cancellationDuringStartupClosesTheChildAndAddress(): Unit = runBlocking {
        val root = privateDirectory()
        val address = CompanionAddress.local(root)
        val launched = CompletableDeferred<Process>()
        try {
            val start = launch {
                IdbCompanion.launch("fixture", 10_000, { address }) { child().also { launched.complete(it) } }
            }
            val process = withTimeout(3_000) { launched.await() }
            start.cancelAndJoin()
            assertFalse(process.isAlive)
            assertFalse(Files.exists(assertIs<UdsEndpoint>(address.endpoint).path.parent))
        } finally {
            deleteTemporaryTree(root)
        }
    }

    @Test
    fun unsetAndBlankSocketConfigurationRetainTcp() {
        assertNull(configuredSocketDirectory(null))
        assertNull(configuredSocketDirectory(" "))
        assertEquals(Path.of("sockets"), configuredSocketDirectory("sockets"))
    }

    private fun child() = ProcessBuilder("sleep", "30").start()

    private fun privateDirectory(): Path = Files.createTempDirectory(Path.of("/tmp"), "idb-").toRealPath()

    private fun mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    private fun deleteTemporaryTree(root: Path) {
        if (Files.exists(root)) {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}

private fun Server.closeServer() {
    shutdownNow().awaitTermination(3, TimeUnit.SECONDS)
}

private class SocketGrpcServer(endpoint: UdsEndpoint) : AutoCloseable {
    private val loop = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val server = NettyServerBuilder.forAddress(UnixDomainSocketAddress.of(endpoint.path))
        .channelType(NioServerDomainSocketChannel::class.java).bossEventLoopGroup(loop).workerEventLoopGroup(loop)
        .addService(DescribeTarget).build().start()

    override fun close() {
        try {
            server.closeServer()
        } finally {
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly()
        }
    }
}

private object DescribeTarget : CompanionServiceGrpc.CompanionServiceImplBase() {
    override fun describe(
        request: IdbProto.TargetDescriptionRequest,
        response: StreamObserver<IdbProto.TargetDescriptionResponse>,
    ) {
        val description = IdbProto.TargetDescription.newBuilder().setUdid("fixture")
        response.onNext(IdbProto.TargetDescriptionResponse.newBuilder().setTargetDescription(description).build())
        response.onCompleted()
    }
}
