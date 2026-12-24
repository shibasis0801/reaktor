package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UnixDomainAndPlatformParityTest {

    @Test
    fun unixDomainTransportRoundTripsWithOwnerOnlyPermissionsAndMultiAppDiscovery(): Unit = runBlocking {
        // Keep socket path well under Darwin's 104-byte sun_path limit.
        val dir = Files.createTempDirectory(Path.of("/tmp"), "rk-uds-")
        val sock1 = DevToolsUnixDiscovery.socketPath("dev.reaktor.alpha", qualifier = "desktop", directory = dir)
        val sock2 = DevToolsUnixDiscovery.simulatorSocketPath("SIM-UDID-1234", "dev.reaktor.beta", directory = dir)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent1 = DevToolsAgent("dev.reaktor.alpha", "Alpha", recordVitals = false).also { it.start() }
        val agent2 = DevToolsAgent("dev.reaktor.beta", "Beta", recordVitals = false).also { it.start() }
        val host1 = DevToolsHost(agent1, UnixDomainAgentTransport(sock1), scope).also { it.start() }
        val host2 = DevToolsHost(agent2, UnixDomainAgentTransport(sock2), scope).also { it.start() }

        try {
            withTimeout(5_000) {
                while (!Files.exists(sock1) || !Files.exists(sock2) ||
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(sock1)) != "rw-------"
                ) {
                    delay(30)
                }
            }
            // Verify 0600 owner-only permissions on POSIX
            val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(sock1))
            assertEquals("rw-------", perms, "AF_UNIX socket must be 0600 owner-only")

            // Verify multi-app & multi-simulator discovery
            val discovered = DevToolsUnixDiscovery.discoverEndpoints(dir)
            assertEquals(2, discovered.size)
            assertTrue(discovered.any { it.qualifier == "desktop" && it.applicationId == "dev.reaktor.alpha" })
            assertTrue(discovered.any { it.qualifier == "sim-SIM-UDID-1234" && it.applicationId == "dev.reaktor.beta" })

            // Live attach & describe over AF_UNIX!
            val att1 = AgentAttachment(scope, dial = { dialUnixDomain(sock1) })
            val att2 = AgentAttachment(scope, dial = { dialUnixDomain(sock2) })
            try {
                val d1 = withTimeout(5_000) { att1.attach() }
                val d2 = withTimeout(5_000) { att2.attach() }
                assertEquals("dev.reaktor.alpha", d1.applicationId)
                assertEquals("dev.reaktor.beta", d2.applicationId)
            } finally {
                att1.detach()
                att2.detach()
            }
        } finally {
            host1.stop()
            host2.stop()
            agent1.stop()
            agent2.stop()
            scope.cancel()
            Files.deleteIfExists(sock1)
            Files.deleteIfExists(sock2)
            Files.deleteIfExists(dir)
        }
    }
}
