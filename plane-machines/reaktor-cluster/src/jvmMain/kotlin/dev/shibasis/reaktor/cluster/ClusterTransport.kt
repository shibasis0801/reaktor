package dev.shibasis.reaktor.cluster

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

data class TransportEndpoint(
    val ssh: String,
    val kind: String,
    val priority: Int,
    val timeoutSeconds: Int = 3,
    val address: String? = null,
) {
    init {
        require(ssh.matches(SafeHostPattern)) { "Invalid transport SSH target: $ssh" }
        require(kind.isNotBlank() && kind.length <= 64) { "Invalid transport kind: $kind" }
        require(timeoutSeconds in 1..30) { "Transport timeout must be between 1 and 30 seconds" }
    }

    companion object {
        val SafeHostPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
    }
}

data class TransportSelection(
    val endpoint: TransportEndpoint,
    val primary: TransportEndpoint,
    val degraded: Boolean,
    val fallbackReason: String? = null,
    val rttMillis: Double? = null,
    val interfaceName: String? = null,
    val address: String? = null,
) {
    fun toHostTransport(): HostTransport = HostTransport(
        kind = endpoint.kind,
        sshTarget = endpoint.ssh,
        configuredTarget = primary.ssh,
        degraded = degraded,
        rttMillis = rttMillis,
        interfaceName = interfaceName,
        address = address ?: endpoint.address,
        fallbackReason = fallbackReason,
    )
}

/**
 * Resolves ordered SSH transport candidates for a remote cluster worker so Thunderbolt-primary
 * workers automatically degrade to LAN / Wi-Fi (or Tunnel) when the cable is unplugged and
 * promote back to Thunderbolt as soon as the primary link returns.
 */
object ClusterTransport {
    private const val HealthyCacheMillis = 20_000L
    private const val DegradedReprobeMillis = 15_000L
    private const val FastTcpProbeMillis = 450
    private const val LanTcpProbeMillis = 1_200

    private data class CachedSelection(
        val selection: TransportSelection,
        val observedAt: Long,
        val lastPrimaryCheckAt: Long,
    )

    internal data class SshHostMeta(
        val hostName: String?,
        val port: Int,
        val hasProxyCommand: Boolean,
    )

    private val activeCache = ConcurrentHashMap<String, CachedSelection>()
    private val json = Json { ignoreUnknownKeys = true }

    fun readConfig(state: Path): JsonObject? {
        val config = state.resolve("config.json")
        if (!Files.isRegularFile(config, NOFOLLOW_LINKS)) return null
        if (Files.size(config) > 1_048_576) return null
        return runCatching { json.parseToJsonElement(Files.readString(config)) as? JsonObject }.getOrNull()
    }

    fun endpoints(
        config: JsonObject?,
        primaryHost: String,
        sshConfig: Path? = defaultSshConfig(),
    ): List<TransportEndpoint> {
        require(primaryHost.matches(TransportEndpoint.SafeHostPattern)) { "Invalid primary host: $primaryHost" }
        val sshMeta = sshConfig?.let(::parseSshConfig).orEmpty()
        val declared = mutableListOf<TransportEndpoint>()

        val configuredTransports = config?.get("host_transports") as? JsonArray
        if (configuredTransports != null) {
            configuredTransports.forEachIndexed { index, element ->
                val obj = element as? JsonObject ?: return@forEachIndexed
                val ssh = (obj["ssh"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return@forEachIndexed
                if (!ssh.matches(TransportEndpoint.SafeHostPattern)) return@forEachIndexed
                val meta = sshMeta[ssh]
                val kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                    ?: inferKind(ssh, meta, index == 0)
                val priority = (obj["priority"] as? JsonPrimitive)?.intOrNull ?: (index + 1)
                val timeout = ((obj["timeout_seconds"] as? JsonPrimitive)?.intOrNull ?: defaultTimeout(kind)).coerceIn(1, 30)
                declared += TransportEndpoint(ssh, kind, priority, timeout, meta?.hostName)
            }
        }

        val fallbackHosts = config?.get("fallback_hosts") as? JsonArray
        if (declared.isEmpty() && fallbackHosts != null) {
            val primaryMeta = sshMeta[primaryHost]
            declared += TransportEndpoint(
                ssh = primaryHost,
                kind = inferKind(primaryHost, primaryMeta, isPrimary = true),
                priority = 1,
                timeoutSeconds = 2,
                address = primaryMeta?.hostName,
            )
            fallbackHosts.forEachIndexed { index, element ->
                val ssh = (element as? JsonPrimitive)?.contentOrNull?.trim() ?: return@forEachIndexed
                if (!ssh.matches(TransportEndpoint.SafeHostPattern) || ssh == primaryHost) return@forEachIndexed
                val meta = sshMeta[ssh]
                val kind = inferKind(ssh, meta, isPrimary = false)
                declared += TransportEndpoint(ssh, kind, index + 2, defaultTimeout(kind), meta?.hostName)
            }
        }

        if (declared.isEmpty()) {
            val primaryMeta = sshMeta[primaryHost]
            declared += TransportEndpoint(
                ssh = primaryHost,
                kind = inferKind(primaryHost, primaryMeta, isPrimary = true),
                priority = 1,
                timeoutSeconds = 3,
                address = primaryMeta?.hostName,
            )
        } else if (declared.none { it.ssh == primaryHost }) {
            val primaryMeta = sshMeta[primaryHost]
            declared.add(
                0,
                TransportEndpoint(
                    ssh = primaryHost,
                    kind = inferKind(primaryHost, primaryMeta, isPrimary = true),
                    priority = 0,
                    timeoutSeconds = 2,
                    address = primaryMeta?.hostName,
                ),
            )
        }

        return declared
            .sortedBy { it.priority }
            .distinctBy { it.ssh }
    }

    fun orderedCandidates(
        endpoints: List<TransportEndpoint>,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<TransportEndpoint> {
        if (endpoints.size <= 1) return endpoints
        val primary = endpoints.first()
        val cached = activeCache[cacheKey(endpoints)] ?: return endpoints
        if (cached.selection.endpoint.ssh == primary.ssh) return endpoints
        // While degraded to LAN/Wi-Fi or Tunnel, re-check Thunderbolt primary periodically so
        // plugging the cable back in automatically promotes traffic back to Thunderbolt.
        if (nowMillis - cached.lastPrimaryCheckAt >= DegradedReprobeMillis) {
            return endpoints
        }
        val active = endpoints.firstOrNull { it.ssh == cached.selection.endpoint.ssh } ?: return endpoints
        return listOf(active) + endpoints.filterNot { it.ssh == active.ssh }
    }

    fun recordSuccess(
        endpoints: List<TransportEndpoint>,
        chosen: TransportEndpoint,
        nowMillis: Long = System.currentTimeMillis(),
        rttMillis: Double? = null,
        interfaceName: String? = null,
        address: String? = null,
        checkedPrimary: Boolean = true,
        primaryFailureReason: String? = null,
    ): TransportSelection {
        val primary = endpoints.firstOrNull() ?: chosen
        val degraded = chosen.ssh != primary.ssh
        val reason = if (degraded) {
            primaryFailureReason ?: "${primary.kind} (${primary.ssh}) unreachable — using ${chosen.kind} (${chosen.ssh})"
        } else null
        val selection = TransportSelection(
            endpoint = chosen,
            primary = primary,
            degraded = degraded,
            fallbackReason = reason,
            rttMillis = rttMillis,
            interfaceName = interfaceName,
            address = address ?: chosen.address,
        )
        val key = cacheKey(endpoints)
        val priorCheck = activeCache[key]?.lastPrimaryCheckAt ?: 0L
        activeCache[key] = CachedSelection(
            selection = selection,
            observedAt = nowMillis,
            lastPrimaryCheckAt = if (checkedPrimary || !degraded) nowMillis else priorCheck,
        )
        return selection
    }

    fun cachedTarget(
        state: Path,
        primaryHost: String,
        nowMillis: Long = System.currentTimeMillis(),
        sshConfig: Path? = defaultSshConfig(),
    ): TransportSelection? {
        val endpoints = endpoints(readConfig(state), primaryHost, sshConfig)
        val cached = activeCache[cacheKey(endpoints)] ?: return null
        val ttl = if (cached.selection.degraded) DegradedReprobeMillis * 2 else HealthyCacheMillis * 3
        return cached.selection.takeIf { nowMillis - cached.observedAt <= ttl }
    }

    /**
     * Resolves the best reachable SSH alias for interactive/one-shot callers (terminal, devices,
     * job control, storage, hygiene). Uses the cached active transport when fresh, and probes
     * fallback transports only when multiple transports are configured.
     */
    fun resolveActiveSsh(
        state: Path,
        primaryHost: String,
        commands: ClusterCommands = SystemClusterCommands,
        nowMillis: Long = System.currentTimeMillis(),
        sshConfig: Path? = defaultSshConfig(),
    ): TransportSelection {
        val endpoints = endpoints(readConfig(state), primaryHost, sshConfig)
        val primary = endpoints.first()
        if (endpoints.size == 1) {
            return TransportSelection(primary, primary, degraded = false, address = primary.address)
        }
        val key = cacheKey(endpoints)
        val cached = activeCache[key]
        if (cached != null) {
            val age = nowMillis - cached.observedAt
            val primaryAge = nowMillis - cached.lastPrimaryCheckAt
            if (!cached.selection.degraded && age < HealthyCacheMillis) return cached.selection
            if (cached.selection.degraded && primaryAge < DegradedReprobeMillis) return cached.selection
        }
        var primaryFailure: String? = null
        var checkedPrimary = false
        for (candidate in endpoints) {
            if (candidate.ssh == primary.ssh) checkedPrimary = true
            if (canFastRejectTcp(candidate, sshConfig)) {
                if (candidate.ssh == primary.ssh) {
                    primaryFailure = "${primary.kind} (${primary.ssh}) unreachable — using fallback"
                }
                continue
            }
            val t0 = System.nanoTime()
            val probe = commands.run(
                listOf(
                    "ssh", "-o", "BatchMode=yes",
                    "-o", "ConnectTimeout=${candidate.timeoutSeconds}",
                    "-o", "ServerAliveInterval=3",
                    "-o", "ServerAliveCountMax=1",
                    "--", candidate.ssh, "true",
                ),
                (candidate.timeoutSeconds + 3).toLong(),
            )
            if (probe.exitCode == 0) {
                val rtt = (System.nanoTime() - t0) / 1_000_000.0
                val reason = if (candidate.ssh != primary.ssh) {
                    "${primary.kind} (${primary.ssh}) unreachable — using ${candidate.kind} (${candidate.ssh})"
                } else null
                return recordSuccess(
                    endpoints = endpoints,
                    chosen = candidate,
                    nowMillis = nowMillis,
                    rttMillis = rtt,
                    checkedPrimary = checkedPrimary,
                    primaryFailureReason = reason ?: primaryFailure,
                )
            }
            if (candidate.ssh == primary.ssh) {
                primaryFailure = "${primary.kind} (${primary.ssh}) unreachable (exit ${probe.exitCode})"
            }
        }
        return cached?.selection ?: TransportSelection(primary, primary, degraded = false, address = primary.address)
    }

    /**
     * Fast non-blocking TCP pre-check for direct IP/mDNS SSH endpoints without ProxyCommand.
     * Avoids waiting 3–5 seconds when a Thunderbolt point-to-point cable is unplugged, while
     * never rejecting on NoRouteToHostException / local-network privacy errors so /usr/bin/ssh
     * still gets a chance to connect directly.
     */
    internal fun canFastRejectTcp(
        endpoint: TransportEndpoint,
        sshConfig: Path? = defaultSshConfig(),
    ): Boolean {
        val meta = sshConfig?.let(::parseSshConfig)?.get(endpoint.ssh) ?: return false
        if (meta.hasProxyCommand) return false
        val hostName = meta.hostName?.takeIf(String::isNotBlank) ?: return false
        val isDirectIp = hostName.matches(Ipv4Pattern) || hostName.endsWith(".local", ignoreCase = true)
        if (!isDirectIp) return false
        val probeMs = if (endpoint.kind.equals("Thunderbolt", ignoreCase = true)) FastTcpProbeMillis else LanTcpProbeMillis
        return try {
            val addr = resolvePreferredAddress(hostName)
            Socket().use { socket ->
                socket.connect(InetSocketAddress(addr, meta.port), probeMs)
            }
            false
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: ConnectException) {
            true
        } catch (_: Exception) {
            // Do not reject on EHOSTUNREACH / local-network privacy or DNS hiccups — let ssh try.
            false
        }
    }

    internal fun resolvePreferredAddress(hostName: String): InetAddress {
        val all = InetAddress.getAllByName(hostName)
        return all.firstOrNull { it is Inet4Address } ?: all.first()
    }

    fun clearCache() {
        activeCache.clear()
    }

    internal fun inferKind(ssh: String, meta: SshHostMeta? = null, isPrimary: Boolean = false): String {
        val lower = ssh.lowercase()
        val hostName = meta?.hostName?.lowercase().orEmpty()
        return when {
            meta?.hasProxyCommand == true || lower.endsWith("-remote") || lower.contains("tunnel") -> "Tunnel"
            lower.endsWith("-lan") || lower.endsWith("-wifi") || hostName.endsWith(".local") ||
                hostName.startsWith("192.168.") || hostName.startsWith("172.") -> "LAN / Wi-Fi"
            lower.endsWith("-tb") || lower.contains("thunderbolt") ||
                (isPrimary && hostName.startsWith("10.")) -> "Thunderbolt"
            else -> "SSH"
        }
    }

    private fun defaultTimeout(kind: String): Int = when (kind) {
        "Thunderbolt" -> 2
        "LAN / Wi-Fi", "Ethernet" -> 3
        "Tunnel" -> 6
        else -> 3
    }

    private fun cacheKey(endpoints: List<TransportEndpoint>): String =
        endpoints.joinToString("|") { "${it.ssh}:${it.kind}:${it.priority}" }

    internal fun defaultSshConfig(): Path? =
        runCatching { Path.of(System.getProperty("user.home"), ".ssh", "config") }
            .getOrNull()
            ?.takeIf { Files.isRegularFile(it) }

    private fun parseSshConfig(path: Path): Map<String, SshHostMeta> {
        if (!Files.isRegularFile(path)) return emptyMap()
        val result = LinkedHashMap<String, SshHostMeta>()
        var currentHosts = emptyList<String>()
        var hostName: String? = null
        var port = 22
        var proxy = false

        fun flush() {
            for (alias in currentHosts) {
                if ('*' !in alias && '?' !in alias && !alias.startsWith('!')) {
                    result[alias] = SshHostMeta(hostName, port, proxy)
                }
            }
        }

        runCatching {
            Files.readAllLines(path).forEach { rawLine ->
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) return@forEach
                val parts = line.split(Regex("\\s+"), limit = 2)
                if (parts.size < 2) return@forEach
                val key = parts[0].lowercase()
                val value = parts[1].trim()
                when (key) {
                    "host" -> {
                        flush()
                        currentHosts = value.split(Regex("\\s+")).filter(String::isNotBlank)
                        hostName = null
                        port = 22
                        proxy = false
                    }
                    "hostname" -> if (currentHosts.isNotEmpty()) hostName = value
                    "port" -> if (currentHosts.isNotEmpty()) port = value.toIntOrNull()?.takeIf { it in 1..65535 } ?: 22
                    "proxycommand", "proxyjump" -> if (currentHosts.isNotEmpty() && !value.equals("none", ignoreCase = true)) proxy = true
                }
            }
            flush()
        }
        return result
    }

    private val Ipv4Pattern = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
}
