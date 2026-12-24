package dev.shibasis.reaktor.graph.core

const val ServiceCallPrefix: String = "call:"
private const val ServiceSystemScope: String = "system"
private const val ServiceIslandPrefix: String = "island:"

data class ServiceStitch(
    val clientId: String,
    val serverId: String,
    val contract: String,
    val transport: String,
    val wire: WireShape,
)

data class ServiceStitchResult(
    val shape: GraphShape,
    val stitches: List<ServiceStitch>,
)

fun GraphShape.stitchServices(
    callPrefix: String = ServiceCallPrefix,
    serversOnlyInIslands: Boolean = false,
): GraphShape = stitchServiceContracts(callPrefix = callPrefix, serversOnlyInIslands = serversOnlyInIslands).shape

fun GraphShape.stitchServiceContracts(
    callPrefix: String = ServiceCallPrefix,
    serversOnlyInIslands: Boolean = false,
): ServiceStitchResult {
    val scopeById = scopes.associateBy { it.id }
    val boundaryCache = HashMap<String, String>(scopes.size * 2)
    fun boundaryOf(node: NodeShape): String {
        node.attributes["islandHost"]?.takeIf { it.isNotBlank() }?.let { return "island:$it" }
        return scopeBoundary(node.scope, scopeById, boundaryCache)
    }

    val serversByContract = nodes
        .filter { node ->
            node.isServiceServer() && (
                if (serversOnlyInIslands) {
                    node.scope.startsWith(ServiceIslandPrefix)
                } else {
                    node.isHostedServiceServer()
                }
                )
        }
        .groupBy { it.serviceContractId() }
        .filterKeys { it != null }
        .mapKeys { it.key!! }

    if (serversByContract.isEmpty()) return ServiceStitchResult(this, emptyList())

    val existingKeys = wires.mapTo(HashSet(wires.size * 2)) { wire ->
        wireDedupKey(wire.consumer, wire.consumerPort, wire.provider, wire.providerPort, wire.type)
    }
    val pins = mutableMapOf<String, MutableList<PortShape>>()
    val addedWires = mutableListOf<WireShape>()
    val stitches = mutableListOf<ServiceStitch>()

    nodes.filter { it.isServiceClient() }.forEach { client ->
        val contract = client.serviceContractId() ?: return@forEach
        val clientBoundary = boundaryOf(client)
        val candidates = serversByContract[contract].orEmpty().filter { server ->
            server.scope != client.scope && boundaryOf(server) != clientBoundary
        }
        if (candidates.isEmpty()) return@forEach
        val host = client.attributes["baseUrl"]?.let(::serviceEndpointHost)
        val transport = resolveServiceTransport(client, host)
        val server = resolveServiceServer(client, host, transport, candidates) ?: return@forEach
        val port = "contract:$contract"
        val type = "$callPrefix$transport:$contract"
        if (hasConflictingPort(client, port, provides = false, expectedType = type)) return@forEach
        if (hasConflictingPort(server, port, provides = true, expectedType = type)) return@forEach
        val key = wireDedupKey(client.id, port, server.id, port, type)
        if (!existingKeys.add(key)) return@forEach
        val wire = WireShape(
            consumer = client.id,
            consumerPort = port,
            provider = server.id,
            providerPort = port,
            type = type,
            sourceId = "contract:" + listOf(client.id, server.id, contract, transport).joinToString("") { "${it.length}:$it" },
        )
        pins.getOrPut(client.id) { mutableListOf() } += PortShape(port, type, provides = false, wiring = PortWiring.Connected, connections = 1)
        pins.getOrPut(server.id) { mutableListOf() } += PortShape(port, type, provides = true, wiring = PortWiring.Connected, connections = 1)
        addedWires += wire
        stitches += ServiceStitch(client.id, server.id, contract, transport, wire)
    }

    if (addedWires.isEmpty()) return ServiceStitchResult(this, emptyList())

    val updatedNodes = nodes.map { node ->
        val extra = pins[node.id] ?: return@map node
        mergeStitchedPorts(node, extra)
    }
    return ServiceStitchResult(
        shape = copy(nodes = updatedNodes, wires = wires + addedWires),
        stitches = stitches,
    )
}

fun NodeShape.isServiceClient(): Boolean = kind == NodeKind.Service && attributes["role"] == "client"

fun NodeShape.isServiceServer(): Boolean = kind == NodeKind.Service && attributes["role"] == "server"

private fun NodeShape.isHostedServiceServer(): Boolean =
    scope.startsWith(ServiceIslandPrefix) ||
        "islandHost" in attributes ||
        "islandRuntime" in attributes ||
        ServerRouteAttributes.any { !attributes[it].isNullOrBlank() }

fun NodeShape.serviceContractId(): String? =
    attributes["contract"]?.takeIf(String::isNotBlank)
        ?: contract?.id?.takeIf(String::isNotBlank)
        ?: attributes["service"]?.takeIf(String::isNotBlank)

fun serviceEndpointHost(url: String): String? {
    val trimmed = url.trim()
    val rest = when {
        trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
        trimmed.startsWith("wss://", ignoreCase = true) -> trimmed.substring(6)
        else -> return null
    }
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority || ':' in authority) return null
    return authority.lowercase().takeIf { it.all(::isValidHostChar) }
}

internal fun serviceRouteHost(route: String): String? {
    val trimmed = route.trim()
    if (trimmed.isEmpty()) return null
    val normalized = when {
        "://" in trimmed -> trimmed
        else -> "https://$trimmed"
    }
    val afterScheme = normalized.substringAfter("://")
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority) return null
    val host = authority.substringBefore(':').trimEnd('*').lowercase()
    return host.takeIf { it.isNotEmpty() && it.all(::isValidHostChar) }
}

internal fun normalizeEnvironmentHost(host: String): String {
    val lower = host.lowercase().trimEnd('.')
    val dot = lower.indexOf('.')
    if (dot <= 0) return lower
    val first = lower.substring(0, dot)
    val rest = lower.substring(dot + 1)
    if (first in EnvironmentPrefixLabels && '.' in rest) return rest
    for (suffix in EnvironmentLabelSuffixes) {
        if (first.endsWith(suffix) && first.length > suffix.length) {
            return first.removeSuffix(suffix) + "." + rest
        }
    }
    return lower
}

private fun resolveServiceTransport(client: NodeShape, host: String?): String {
    val declared = client.attributes["transport"]?.lowercase()
    return when {
        host?.endsWith(".object") == true || declared == "durable-object" || declared == "object" -> "object"
        host?.endsWith(".internal") == true || host?.endsWith(".binding") == true ||
            declared == "binding" || declared == "worker-port" -> "binding"
        declared == "cloudflare-vpc" || declared == "vpc" -> "vpc"
        declared == "queue" -> "queue"
        declared == "socket" || declared == "ws" || declared == "wss" -> "socket"
        else -> "https"
    }
}

private fun resolveServiceServer(
    client: NodeShape,
    host: String?,
    transport: String,
    candidates: List<NodeShape>,
): NodeShape? = when (transport) {
    "object" -> {
        val owner = client.attributes["islandHost"]
        when {
            owner != null && (host == null || host.endsWith(".object")) ->
                candidates.filter { it.attributes["islandHost"]?.startsWith("$owner/") == true }.singleOrNull()
            host == null || host.endsWith(".object") -> candidates.singleOrNull()
            else -> matchServerByHost(host, candidates)
        }
    }
    "binding", "vpc", "queue" -> {
        if (host != null && !host.endsWith(".internal") && !host.endsWith(".binding")) {
            matchServerByHost(host, candidates) ?: candidates.singleOrNull()
        } else {
            candidates.singleOrNull()
        }
    }
    else -> {
        if (host != null) matchServerByHost(host, candidates)
        else candidates.singleOrNull()
    }
}

private fun matchServerByHost(host: String, candidates: List<NodeShape>): NodeShape? {
    val normalizedHost = host.lowercase()
    val exact = candidates.filter { server -> normalizedHost in serverDeclaredHosts(server) }
    if (exact.size == 1) return exact.single()
    if (exact.size > 1) return null
    val envHost = normalizeEnvironmentHost(normalizedHost)
    val envMatches = candidates.filter { server ->
        serverDeclaredHosts(server).any { declared -> normalizeEnvironmentHost(declared) == envHost }
    }
    return envMatches.singleOrNull()
}

private fun serverDeclaredHosts(server: NodeShape): Set<String> {
    val hosts = LinkedHashSet<String>()
    server.attributes["islandHost"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let(hosts::add)
    for (attr in ServerRouteAttributes) {
        server.attributes[attr]?.lineSequence()?.forEach { route ->
            serviceRouteHost(route)?.let(hosts::add)
        }
    }
    return hosts
}

private fun scopeBoundary(
    scopeId: String,
    scopeById: Map<String, ScopeShape>,
    cache: MutableMap<String, String>,
): String {
    cache[scopeId]?.let { return it }
    val trail = ArrayList<String>(4)
    var current = scopeId
    while (true) {
        cache[current]?.let { resolved ->
            trail.forEach { cache[it] = resolved }
            return resolved
        }
        if (current in trail) break
        trail.add(current)
        val parent = scopeById[current]?.parent ?: break
        if (parent == ServiceSystemScope) break
        current = parent
    }
    trail.forEach { cache[it] = current }
    return current
}

private fun hasConflictingPort(node: NodeShape, portKey: String, provides: Boolean, expectedType: String): Boolean =
    node.ports.any { it.key == portKey && it.provides == provides && it.type != expectedType }

private fun mergeStitchedPorts(node: NodeShape, extra: List<PortShape>): NodeShape {
    val connected = extra.groupBy { it.key to it.provides }.map { (_, ports) -> ports.first().copy(connections = ports.size) }
    val updatedExisting = node.ports.map { original ->
        connected.firstOrNull { it.key == original.key && it.provides == original.provides }?.let { added ->
            original.copy(wiring = PortWiring.Connected, connections = original.connections + added.connections)
        } ?: original
    }
    val appended = connected.filter { added -> node.ports.none { it.key == added.key && it.provides == added.provides } }
    return node.copy(ports = updatedExisting + appended)
}

private fun wireDedupKey(consumer: String, consumerPort: String, provider: String, providerPort: String, type: String): String =
    "$consumer|$consumerPort|$provider|$providerPort|$type"

private fun isValidHostChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '-' || ch == '_'

private val ServerRouteAttributes = listOf("sourceRoutes", "catalogRoutes", "allRoutes", "parentSourceRoutes")
private val EnvironmentPrefixLabels = setOf("dev", "staging", "stage", "preview", "prod")
private val EnvironmentLabelSuffixes = listOf("-dev", "-staging", "-stage", "-preview", "-prod")
